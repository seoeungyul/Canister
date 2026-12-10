"""SQLite: 작업 / 파일 / 캐시 / 이력 (명세 §5).

연결 하나를 RLock 으로 보호해서 이벤트 루프와 executor 스레드에서 같이 쓴다.
파일 목록은 메모리에 통째로 올리지 않고 여기에 저장한 뒤 페이지/커서로 읽는다.
"""

from __future__ import annotations

import json
import sqlite3
import threading
import time
from pathlib import Path
from typing import Any, Iterable, Iterator

SCHEMA = """
PRAGMA journal_mode=WAL;
PRAGMA synchronous=NORMAL;

CREATE TABLE IF NOT EXISTS jobs (
    id TEXT PRIMARY KEY,
    device_id TEXT NOT NULL,
    card_label TEXT,
    status TEXT NOT NULL,            -- planned | queued | running | done | partial | failed | cancelled | interrupted | error
    created_at REAL NOT NULL,
    started_at REAL,
    finished_at REAL,
    overrides TEXT,                  -- JSON
    settings TEXT,                   -- JSON (작업에 실제로 쓴 설정)
    summary TEXT,                    -- JSON (계획 요약)
    drive_checked INTEGER DEFAULT 0,
    retry_of TEXT,
    error_code TEXT,
    error_message TEXT,
    attempts INTEGER DEFAULT 0
);
CREATE INDEX IF NOT EXISTS jobs_device ON jobs(device_id, created_at);
CREATE INDEX IF NOT EXISTS jobs_status ON jobs(status);

CREATE TABLE IF NOT EXISTS job_files (
    id INTEGER PRIMARY KEY,
    job_id TEXT NOT NULL,
    src_rel TEXT NOT NULL,
    kind TEXT NOT NULL,              -- photo | video | sidecar | other | avchd_meta | preview
    size INTEGER NOT NULL,
    mtime REAL NOT NULL,
    dest_dir TEXT NOT NULL,
    dest_name TEXT NOT NULL,
    partner_id INTEGER,              -- 사이드카 → 짝 영상의 id
    status TEXT NOT NULL DEFAULT 'pending',   -- pending | done | exists | failed
    error TEXT
);
CREATE INDEX IF NOT EXISTS job_files_job ON job_files(job_id, status);
CREATE INDEX IF NOT EXISTS job_files_dir ON job_files(job_id, dest_dir);

CREATE TABLE IF NOT EXISTS meta_cache (
    device_id TEXT NOT NULL, src_rel TEXT NOT NULL, size INTEGER, mtime REAL,
    dt TEXT, camera TEXT,
    PRIMARY KEY (device_id, src_rel)
);

CREATE TABLE IF NOT EXISTS md5_cache (
    device_id TEXT NOT NULL, src_rel TEXT NOT NULL, size INTEGER, mtime REAL, md5 TEXT,
    PRIMARY KEY (device_id, src_rel)
);

CREATE TABLE IF NOT EXISTS uploads (
    device_id TEXT NOT NULL, src_rel TEXT NOT NULL, size INTEGER, mtime REAL,
    dest_rel TEXT NOT NULL, job_id TEXT, uploaded_at REAL,
    PRIMARY KEY (device_id, src_rel, dest_rel)
);

CREATE TABLE IF NOT EXISTS device_lineage (
    old_id TEXT NOT NULL, new_id TEXT NOT NULL, at REAL,
    PRIMARY KEY (old_id, new_id)
);

CREATE TABLE IF NOT EXISTS devices_seen (
    device_id TEXT PRIMARY KEY, label TEXT, fs TEXT, size INTEGER,
    first_seen REAL, last_seen REAL
);

CREATE TABLE IF NOT EXISTS backup_status (
    device_id TEXT PRIMARY KEY, result TEXT, checked_at REAL
);

CREATE TABLE IF NOT EXISTS sonydb_backups (
    id TEXT PRIMARY KEY, device_id TEXT NOT NULL, label TEXT, created_at REAL,
    path TEXT, size INTEGER, groups TEXT, reason TEXT, drive_path TEXT
);
CREATE INDEX IF NOT EXISTS sonydb_backups_dev ON sonydb_backups(device_id, created_at);

-- 업로드 때 적용할 EXIF 보정 (exifedit.py). edit 가 '{}' 면 보정을 지운 것 (history 는 교체 판단용으로 남긴다)
CREATE TABLE IF NOT EXISTS exif_edits (
    device_id TEXT NOT NULL, src_rel TEXT NOT NULL, size INTEGER, mtime REAL,
    edit TEXT NOT NULL, result_md5 TEXT, result_size INTEGER, history TEXT, updated_at REAL,
    PRIMARY KEY (device_id, src_rel)
);
"""

JOB_JSON_FIELDS = ("overrides", "settings", "summary")


class DB:
    def __init__(self, path: Path | str):
        self.path = str(path)
        if self.path != ":memory:":
            Path(self.path).parent.mkdir(parents=True, exist_ok=True)
        self.conn = sqlite3.connect(self.path, check_same_thread=False, isolation_level=None)
        self.conn.row_factory = sqlite3.Row
        self.lock = threading.RLock()
        with self.lock:
            self.conn.executescript(SCHEMA)

    def close(self) -> None:
        with self.lock:
            self.conn.close()

    # --- 기본 ------------------------------------------------------------
    def execute(self, sql: str, params: Iterable = ()) -> sqlite3.Cursor:
        with self.lock:
            return self.conn.execute(sql, tuple(params))

    def query(self, sql: str, params: Iterable = ()) -> list[sqlite3.Row]:
        with self.lock:
            return self.conn.execute(sql, tuple(params)).fetchall()

    def one(self, sql: str, params: Iterable = ()) -> sqlite3.Row | None:
        with self.lock:
            return self.conn.execute(sql, tuple(params)).fetchone()

    def transaction(self):
        db = self

        class _Tx:
            def __enter__(self):
                db.lock.acquire()
                db.conn.execute("BEGIN")
                return db.conn

            def __exit__(self, et, ev, tb):
                try:
                    db.conn.execute("ROLLBACK" if et else "COMMIT")
                finally:
                    db.lock.release()
                return False
        return _Tx()

    # --- 작업 ------------------------------------------------------------
    @staticmethod
    def _job_row(row: sqlite3.Row | None) -> dict | None:
        if row is None:
            return None
        d = dict(row)
        for k in JOB_JSON_FIELDS:
            d[k] = json.loads(d[k]) if d.get(k) else None
        return d

    def create_job(self, job_id: str, device_id: str, card_label: str | None, status: str,
                   overrides: dict | None, settings: dict, retry_of: str | None = None) -> None:
        self.execute(
            "INSERT INTO jobs(id, device_id, card_label, status, created_at, overrides, settings, retry_of)"
            " VALUES (?,?,?,?,?,?,?,?)",
            (job_id, device_id, card_label, status, time.time(),
             json.dumps(overrides or {}, ensure_ascii=False),
             json.dumps(settings, ensure_ascii=False), retry_of))

    def update_job(self, job_id: str, **fields: Any) -> None:
        if not fields:
            return
        cols, vals = [], []
        for k, v in fields.items():
            if k in JOB_JSON_FIELDS and v is not None:
                v = json.dumps(v, ensure_ascii=False)
            cols.append(f"{k}=?")
            vals.append(v)
        vals.append(job_id)
        self.execute(f"UPDATE jobs SET {', '.join(cols)} WHERE id=?", vals)

    def get_job(self, job_id: str) -> dict | None:
        return self._job_row(self.one("SELECT * FROM jobs WHERE id=?", (job_id,)))

    def list_jobs(self, limit: int = 50, offset: int = 0, status: str | None = None,
                  device_ids: list[str] | None = None) -> tuple[list[dict], int]:
        where, params = ["status != 'planned'"], []
        if status:
            where.append("status=?")
            params.append(status)
        if device_ids:
            where.append(f"device_id IN ({','.join('?' * len(device_ids))})")
            params.extend(device_ids)
        w = " AND ".join(where)
        total = self.one(f"SELECT COUNT(*) FROM jobs WHERE {w}", params)[0]
        rows = self.query(f"SELECT * FROM jobs WHERE {w} ORDER BY created_at DESC LIMIT ? OFFSET ?",
                          params + [limit, offset])
        return [self._job_row(r) for r in rows], total

    def latest_job(self, device_ids: list[str], statuses: tuple[str, ...] | None = None) -> dict | None:
        q = f"SELECT * FROM jobs WHERE device_id IN ({','.join('?' * len(device_ids))})"
        params: list = list(device_ids)
        if statuses:
            q += f" AND status IN ({','.join('?' * len(statuses))})"
            params += list(statuses)
        return self._job_row(self.one(q + " ORDER BY created_at DESC LIMIT 1", params))

    def mark_running_interrupted(self) -> int:
        cur = self.execute(
            "UPDATE jobs SET status='interrupted', error_code='interrupted',"
            " error_message='서비스가 재시작되어 작업이 중단되었습니다', finished_at=?"
            " WHERE status IN ('running','queued')", (time.time(),))
        self.execute("DELETE FROM job_files WHERE job_id IN (SELECT id FROM jobs WHERE status='planned')")
        self.execute("DELETE FROM jobs WHERE status='planned'")
        return cur.rowcount

    def delete_job(self, job_id: str) -> None:
        with self.transaction() as c:
            c.execute("DELETE FROM job_files WHERE job_id=?", (job_id,))
            c.execute("DELETE FROM jobs WHERE id=?", (job_id,))

    # --- 작업 파일 --------------------------------------------------------
    def insert_job_file(self, job_id: str, src_rel: str, kind: str, size: int, mtime: float,
                        dest_dir: str, dest_name: str, partner_id: int | None = None,
                        status: str = "pending") -> int:
        cur = self.execute(
            "INSERT INTO job_files(job_id, src_rel, kind, size, mtime, dest_dir, dest_name, partner_id, status)"
            " VALUES (?,?,?,?,?,?,?,?,?)",
            (job_id, src_rel, kind, size, mtime, dest_dir, dest_name, partner_id, status))
        return cur.lastrowid

    def clear_job_files(self, job_id: str) -> None:
        self.execute("DELETE FROM job_files WHERE job_id=?", (job_id,))

    def copy_job_files(self, from_job: str, to_job: str, statuses: tuple[str, ...]) -> int:
        q = (f"INSERT INTO job_files(job_id, src_rel, kind, size, mtime, dest_dir, dest_name, partner_id, status)"
             f" SELECT ?, src_rel, kind, size, mtime, dest_dir, dest_name, NULL, 'pending' FROM job_files"
             f" WHERE job_id=? AND status IN ({','.join('?' * len(statuses))}) ORDER BY id")
        return self.execute(q, (to_job, from_job, *statuses)).rowcount

    def job_file_dirs(self, job_id: str) -> list[str]:
        return [r[0] for r in self.query(
            "SELECT DISTINCT dest_dir FROM job_files WHERE job_id=? ORDER BY dest_dir", (job_id,))]

    def job_files_in_dir(self, job_id: str, dest_dir: str) -> list[dict]:
        return [dict(r) for r in self.query(
            "SELECT * FROM job_files WHERE job_id=? AND dest_dir=? ORDER BY (kind='sidecar'), id",
            (job_id, dest_dir))]

    def iter_job_files(self, job_id: str, statuses: tuple[str, ...] | None = None,
                       batch: int = 500) -> Iterator[dict]:
        last = 0
        while True:
            q = "SELECT * FROM job_files WHERE job_id=? AND id>?"
            params: list = [job_id, last]
            if statuses:
                q += f" AND status IN ({','.join('?' * len(statuses))})"
                params += list(statuses)
            rows = self.query(q + " ORDER BY id LIMIT ?", params + [batch])
            if not rows:
                return
            for r in rows:
                yield dict(r)
            last = rows[-1]["id"]

    def set_file(self, file_id: int, **fields: Any) -> None:
        cols = ", ".join(f"{k}=?" for k in fields)
        self.execute(f"UPDATE job_files SET {cols} WHERE id=?", (*fields.values(), file_id))

    def set_files_status(self, job_id: str, from_status: str, to_status: str) -> None:
        self.execute("UPDATE job_files SET status=? WHERE job_id=? AND status=?",
                     (to_status, job_id, from_status))

    def file_by_dest(self, job_id: str, dest_rel: str) -> dict | None:
        d, _, n = dest_rel.rpartition("/")
        r = self.one("SELECT * FROM job_files WHERE job_id=? AND dest_dir=? AND dest_name=?",
                     (job_id, d, n))
        return dict(r) if r else None

    def job_counts(self, job_id: str) -> dict:
        """{kind: {status: (count, bytes)}}"""
        out: dict = {}
        for r in self.query("SELECT kind, status, COUNT(*), COALESCE(SUM(size),0) FROM job_files"
                            " WHERE job_id=? GROUP BY kind, status", (job_id,)):
            out.setdefault(r[0], {})[r[1]] = (r[2], r[3])
        return out

    def job_folder_summary(self, job_id: str, limit: int = 500) -> list[dict]:
        rows = self.query(
            "SELECT dest_dir, kind, COUNT(*), SUM(size) FROM job_files WHERE job_id=?"
            " GROUP BY dest_dir, kind ORDER BY dest_dir", (job_id,))
        folders: dict[str, dict] = {}
        for d, kind, n, b in rows:
            f = folders.setdefault(d, {"path": d, "counts": {}, "bytes": 0})
            f["counts"][kind] = n
            f["bytes"] += b or 0
        return list(folders.values())[:limit]

    def job_files_page(self, job_id: str, status: str | None, kind: str | None,
                       limit: int, offset: int) -> tuple[list[dict], int]:
        where, params = ["job_id=?"], [job_id]
        if status:
            where.append("status=?")
            params.append(status)
        if kind:
            if kind == "video":
                where.append("kind IN ('video','sidecar','avchd_meta')")
            else:
                where.append("kind=?")
                params.append(kind)
        w = " AND ".join(where)
        total = self.one(f"SELECT COUNT(*) FROM job_files WHERE {w}", params)[0]
        rows = self.query(f"SELECT * FROM job_files WHERE {w} ORDER BY id LIMIT ? OFFSET ?",
                          params + [limit, offset])
        return [dict(r) for r in rows], total

    # --- 캐시 -------------------------------------------------------------
    def meta_get(self, device_id: str, src_rel: str, size: int, mtime: float) -> tuple[str | None, str | None] | None:
        r = self.one("SELECT dt, camera, size, mtime FROM meta_cache WHERE device_id=? AND src_rel=?",
                     (device_id, src_rel))
        if r and r["size"] == size and abs(r["mtime"] - mtime) < 1e-3:
            return r["dt"], r["camera"]
        return None

    def meta_put(self, device_id: str, src_rel: str, size: int, mtime: float,
                 dt: str | None, camera: str | None) -> None:
        self.execute("INSERT OR REPLACE INTO meta_cache VALUES (?,?,?,?,?,?)",
                     (device_id, src_rel, size, mtime, dt, camera))

    def md5_get(self, device_ids: list[str], src_rel: str, size: int, mtime: float) -> str | None:
        q = (f"SELECT md5, size, mtime FROM md5_cache WHERE src_rel=? AND device_id IN"
             f" ({','.join('?' * len(device_ids))})")
        for r in self.query(q, (src_rel, *device_ids)):
            if r["size"] == size and abs(r["mtime"] - mtime) < 1e-3 and r["md5"]:
                return r["md5"]
        return None

    def md5_put(self, device_id: str, src_rel: str, size: int, mtime: float, md5: str) -> None:
        self.execute("INSERT OR REPLACE INTO md5_cache VALUES (?,?,?,?,?)",
                     (device_id, src_rel, size, mtime, md5.lower()))

    def record_upload(self, device_id: str, src_rel: str, size: int, mtime: float,
                      dest_rel: str, job_id: str) -> None:
        self.execute("INSERT OR REPLACE INTO uploads VALUES (?,?,?,?,?,?,?)",
                     (device_id, src_rel, size, mtime, dest_rel, job_id, time.time()))

    def delete_upload(self, device_ids: list[str], src_rel: str, dest_rel: str) -> None:
        self.execute(f"DELETE FROM uploads WHERE src_rel=? AND dest_rel=? AND device_id IN"
                     f" ({','.join('?' * len(device_ids))})", (src_rel, dest_rel, *device_ids))

    # --- EXIF 보정 (업로드 때 적용) ----------------------------------------
    def _edit_row(self, r) -> dict:
        return {"device_id": r["device_id"], "src_rel": r["src_rel"], "size": r["size"], "mtime": r["mtime"],
                "edit": json.loads(r["edit"] or "{}"), "result_md5": r["result_md5"],
                "result_size": r["result_size"], "history": json.loads(r["history"] or "[]"),
                "updated_at": r["updated_at"]}

    def exif_edits(self, device_ids: list[str]) -> dict[str, dict]:
        """경로 → 보정 행 (지운 보정 포함). 크기·시각 검사는 호출한 쪽에서 (exif_edit_valid)."""
        q = f"SELECT * FROM exif_edits WHERE device_id IN ({','.join('?' * len(device_ids))})"
        out: dict[str, dict] = {}
        for r in self.query(q, tuple(device_ids)):
            row = self._edit_row(r)
            if row["src_rel"] not in out or (row["updated_at"] or 0) > (out[row["src_rel"]]["updated_at"] or 0):
                out[row["src_rel"]] = row
        return out

    @staticmethod
    def exif_edit_valid(row: dict | None, size: int, mtime: float) -> bool:
        return bool(row) and row["size"] == size and abs(row["mtime"] - mtime) < 1e-3

    def exif_edit_put(self, device_ids: list[str], src_rel: str, size: int, mtime: float, edit: dict) -> None:
        """보정을 저장(빈 dict 면 지움). 전에 올린 보정 결과의 md5 는 history 로 옮긴다."""
        old = self.exif_edits(device_ids).get(src_rel)
        history = list(old["history"]) if old else []
        if old and old["result_md5"] and old["result_md5"] not in history:
            history.append(old["result_md5"])
        with self.transaction() as c:
            c.execute(f"DELETE FROM exif_edits WHERE src_rel=? AND device_id IN"
                      f" ({','.join('?' * len(device_ids))})", (src_rel, *device_ids))
            c.execute("INSERT INTO exif_edits VALUES (?,?,?,?,?,?,?,?,?)",
                      (device_ids[0], src_rel, size, mtime, json.dumps(edit, ensure_ascii=False), None, None,
                       json.dumps(history[-20:]), time.time()))

    def exif_edit_result(self, device_ids: list[str], src_rel: str, md5: str, size: int) -> None:
        self.execute(f"UPDATE exif_edits SET result_md5=?, result_size=? WHERE src_rel=? AND device_id IN"
                     f" ({','.join('?' * len(device_ids))})", (md5.lower(), size, src_rel, *device_ids))

    def upload_dests(self, device_ids: list[str], src_rel: str, size: int, mtime: float) -> list[str]:
        q = (f"SELECT dest_rel, size, mtime FROM uploads WHERE src_rel=? AND device_id IN"
             f" ({','.join('?' * len(device_ids))})")
        return [r["dest_rel"] for r in self.query(q, (src_rel, *device_ids))
                if r["size"] == size and abs(r["mtime"] - mtime) < 1e-3]

    # --- 카드 계보 ---------------------------------------------------------
    def add_lineage(self, old_id: str, new_id: str) -> None:
        if old_id and new_id and old_id != new_id:
            self.execute("INSERT OR IGNORE INTO device_lineage VALUES (?,?,?)",
                         (old_id, new_id, time.time()))

    def lineage(self, device_id: str) -> list[str]:
        """포맷 전후로 이어진 모든 id (자기 자신 포함, 자기 자신이 먼저)."""
        seen, todo = [device_id], [device_id]
        while todo:
            cur = todo.pop()
            for r in self.query("SELECT old_id, new_id FROM device_lineage WHERE old_id=? OR new_id=?",
                                (cur, cur)):
                for x in (r[0], r[1]):
                    if x not in seen:
                        seen.append(x)
                        todo.append(x)
        return seen

    def device_seen(self, device_id: str, label: str | None, fs: str | None, size: int | None) -> None:
        now = time.time()
        self.execute(
            "INSERT INTO devices_seen VALUES (?,?,?,?,?,?) ON CONFLICT(device_id) DO UPDATE SET"
            " label=excluded.label, fs=excluded.fs, size=excluded.size, last_seen=excluded.last_seen",
            (device_id, label, fs, size, now, now))

    # --- 백업 상태 캐시 -----------------------------------------------------
    def backup_status_get(self, device_id: str) -> dict | None:
        r = self.one("SELECT result FROM backup_status WHERE device_id=?", (device_id,))
        return json.loads(r[0]) if r else None

    def backup_status_put(self, device_id: str, result: dict) -> None:
        self.execute("INSERT OR REPLACE INTO backup_status VALUES (?,?,?)",
                     (device_id, json.dumps(result, ensure_ascii=False), time.time()))

    # --- 소니 DB 백업 -------------------------------------------------------
    def sonydb_add(self, rec: dict) -> None:
        self.execute("INSERT INTO sonydb_backups VALUES (?,?,?,?,?,?,?,?,?)",
                     (rec["id"], rec["device_id"], rec.get("label"), rec["created_at"], rec["path"],
                      rec.get("size"), json.dumps(rec.get("groups", {}), ensure_ascii=False),
                      rec.get("reason"), rec.get("drive_path")))

    def sonydb_update(self, backup_id: str, **fields: Any) -> None:
        cols = ", ".join(f"{k}=?" for k in fields)
        self.execute(f"UPDATE sonydb_backups SET {cols} WHERE id=?", (*fields.values(), backup_id))

    @staticmethod
    def _sdb_row(r) -> dict:
        d = dict(r)
        d["groups"] = json.loads(d["groups"]) if d.get("groups") else {}
        return d

    def sonydb_list(self, device_ids: list[str] | None = None) -> list[dict]:
        if device_ids:
            rows = self.query(
                f"SELECT * FROM sonydb_backups WHERE device_id IN ({','.join('?' * len(device_ids))})"
                " ORDER BY created_at DESC", device_ids)
        else:
            rows = self.query("SELECT * FROM sonydb_backups ORDER BY created_at DESC")
        return [self._sdb_row(r) for r in rows]

    def sonydb_get(self, backup_id: str) -> dict | None:
        r = self.one("SELECT * FROM sonydb_backups WHERE id=?", (backup_id,))
        return self._sdb_row(r) if r else None

    def sonydb_delete(self, backup_id: str) -> None:
        self.execute("DELETE FROM sonydb_backups WHERE id=?", (backup_id,))
