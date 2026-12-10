"""업로드: 이름 충돌 처리 → staging → rclone copy → (검증) → 기록 (명세 §6.5).

카드에는 절대 쓰지 않는다. job_files 의 dest_dir 는 Drive 최상위 기준 경로이고,
staging 트리도 그대로 Drive 최상위를 흉내 낸다 (rclone copy staging → remote:).

원본은 심볼릭 링크로, RAW 확인용 JPG(preview)는 배치 단위로 생성해서 올린다
(수천 장이어도 Pi 디스크를 거의 쓰지 않도록).
"""

from __future__ import annotations

import asyncio
import logging
import os
import shutil
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable

import contextlib

from . import exifedit, media, planner, preview
from .backup_status import md5_file
from .db import DB
from .rclone import LogEvent, Rclone, RcloneError, classify_error

log = logging.getLogger(__name__)

DONE_STATES = ("done", "exists", "skipped")
PREVIEW = planner.PREVIEW
PREVIEW_BATCH = 200


@dataclass
class RunResult:
    code: int
    error_text: str = ""
    error_code: str | None = None       # offline | drive_auth | drive_quota | ...
    failed_files: int = 0


@dataclass
class Progress:
    job_id: str
    files_total: int = 0
    files_done: int = 0
    bytes_total: int = 0
    bytes_done: int = 0
    speed_bps: float = 0.0
    eta_sec: int | None = None
    by_type: dict = field(default_factory=dict)
    current_file: str | None = None
    phase: str = "uploading"

    def to_api(self) -> dict:
        return {"job_id": self.job_id, "phase": self.phase,
                "files_total": self.files_total, "files_done": self.files_done,
                "bytes_total": self.bytes_total, "bytes_done": self.bytes_done,
                "speed_bps": round(self.speed_bps), "eta_sec": self.eta_sec,
                "by_type": self.by_type, "current_file": self.current_file}


def type_bucket(kind: str) -> str:
    if kind in ("photo", "other", PREVIEW):
        return kind
    return "video"


def _rel(f: dict) -> str:
    return f"{f['dest_dir']}/{f['dest_name']}" if f["dest_dir"] else f["dest_name"]


class Uploader:
    def __init__(self, db: DB, rclone: Rclone, staging_root: Path):
        self.db = db
        self.rclone = rclone
        self.staging_root = Path(staging_root)
        # 이번 작업의 EXIF 보정: 경로 → db.exif_edits 행 (지운 보정 포함), 그리고 계보 (JobManager 가 채운다)
        self.edit_rows: dict[str, dict] = {}
        self.edit_lineage: list[str] = []

    def load_edits(self, lineage: list[str]) -> None:
        self.edit_lineage = lineage
        self.edit_rows = self.db.exif_edits(lineage)

    def edit_row(self, f: dict) -> dict | None:
        r = self.edit_rows.get(f["src_rel"])
        return r if f["kind"] != PREVIEW and DB.exif_edit_valid(r, f["size"], f["mtime"]) else None

    def active_edit(self, f: dict) -> dict | None:
        r = self.edit_row(f)
        return r["edit"] if r and r["edit"] else None

    # --- 1. 이름 충돌 ----------------------------------------------------------
    async def resolve_conflicts(self, job_id: str, root: str, device_id: str, lineage: list[str],
                                settings: dict, should_stop: Callable[[], bool] | None = None,
                                on_folder: Callable[[int, int], None] | None = None) -> dict:
        policy = settings["conflict_policy"]
        remote = settings["drive_remote"]
        self.load_edits(lineage)
        loop = asyncio.get_running_loop()
        stats = {"exists": 0, "renamed": 0, "skipped": 0}
        dirs = self.db.job_file_dirs(job_id)
        # 미리보기 이름은 짝 원본의 최종 이름을 따르므로, 미리보기만 있는 폴더는 나중에
        has_main = {r[0] for r in self.db.query(
            "SELECT DISTINCT dest_dir FROM job_files WHERE job_id=? AND kind != ?", (job_id, PREVIEW))}
        dirs = [d for d in dirs if d in has_main] + [d for d in dirs if d not in has_main]
        final_names: dict[int, str] = {}
        avchd_prefix = f"{settings['drive_root']}/{planner.AVCHD_DIR}/"

        for i, d in enumerate(dirs):
            if should_stop and should_stop():
                raise asyncio.CancelledError()
            items = await self.rclone.lsjson(self.rclone.remote_path(remote, d), hashes=True)
            drive = {it["Name"]: (int(it.get("Size", -1)), (it.get("md5") or "").lower()) for it in items}
            assigned: set[str] = set()
            structural = d.startswith(avchd_prefix)

            async def card_md5(f: dict) -> str | None:
                md5 = self.db.md5_get(lineage, f["src_rel"], f["size"], f["mtime"])
                if md5 is None:
                    md5 = await loop.run_in_executor(
                        None, md5_file, media.card_path(root, f["src_rel"]), should_stop)
                    if md5 is None:
                        raise asyncio.CancelledError()
                    self.db.md5_put(device_id, f["src_rel"], f["size"], f["mtime"], md5)
                return md5

            async def identical(f: dict, name: str) -> bool:
                if f["kind"] == PREVIEW:
                    return True         # 확인용 사본: 이름이 있으면 이미 올라간 것으로 본다
                size, md5 = drive[name]
                row = self.edit_row(f)
                if row and row["edit"]:
                    # 보정해서 올릴 파일: 같은 보정 결과가 이미 있을 때만 같다
                    return bool(md5) and md5 == (row["result_md5"] or "")
                if size != f["size"] or not md5:
                    return False
                return (await card_md5(f)) == md5

            async def replaceable(f: dict, name: str) -> bool:
                """보정이 걸린(또는 걸렸던) 파일: Drive 의 같은 이름 파일이 이 카드 파일의 원본이나 예전 보정 결과면 덮어쓴다."""
                row = self.edit_row(f)
                if not row:
                    return False
                md5 = drive[name][1]
                if not md5:
                    return False
                known = set(row["history"])
                if row["edit"]:
                    known.add(await card_md5(f))
                return md5 in known

            for f in self.db.job_files_in_dir(job_id, d):
                if f["status"] != "pending":
                    assigned.add(f["dest_name"])
                    final_names[f["id"]] = f["dest_name"]
                    continue
                desired = f["dest_name"]
                partner = final_names.get(f["partner_id"]) if f["partner_id"] else None
                if partner:
                    if f["kind"] == "sidecar":
                        desired = planner.sidecar_name_for_video(partner)
                    elif f["kind"] == PREVIEW:
                        desired = preview.preview_name(partner)

                status, name = "pending", desired
                if structural:
                    # AVCHD 구조는 이름을 바꾸면 깨진다: 같으면 건너뛰고, 다르면 덮어쓴다
                    if desired in drive and await identical(f, desired):
                        status = "exists"
                else:
                    n = 0
                    while True:
                        cand = desired if n == 0 else planner.numbered_name(desired, n)
                        n += 1
                        if cand in assigned:
                            continue                    # 계획 안에서 겹침 → 항상 다음 번호
                        if cand not in drive:
                            name = cand
                            break
                        if await identical(f, cand):
                            status, name = "exists", cand
                            break
                        if await replaceable(f, cand):
                            name = cand                 # 보정 전(또는 예전 보정) 사본 → 교체
                            break
                        if policy == "rename":
                            continue
                        if policy == "skip":
                            status, name = "skipped", cand
                            break
                        name = cand                     # overwrite
                        break

                assigned.add(name)
                final_names[f["id"]] = name
                if name != f["dest_name"]:
                    stats["renamed"] += 1
                if status == "exists":
                    stats["exists"] += 1
                elif status == "skipped":
                    stats["skipped"] += 1
                if name != f["dest_name"] or status != "pending":
                    self.db.set_file(f["id"], dest_name=name, status=status,
                                     error=("Drive에 같은 이름의 다른 파일이 있어 건너뜀" if status == "skipped" else None))
            if on_folder:
                on_folder(i + 1, len(dirs))
        return stats

    # --- 2. staging ------------------------------------------------------------
    def build_staging(self, job_id: str, root: str, statuses: tuple[str, ...],
                      previews: bool = False, limit: int | None = None) -> tuple[Path, list[int]]:
        """previews=False: 원본(심볼릭 링크), True: 확인용 JPG 를 limit 개까지 생성.
        staging 에 넣은 파일 id 목록을 돌려준다."""
        stage = self.staging_root / job_id
        self.cleanup(job_id)
        stage.mkdir(parents=True, exist_ok=True)
        ids: list[int] = []
        for f in list(self.db.iter_job_files(job_id, statuses)):
            if (f["kind"] == PREVIEW) != previews:
                continue
            link = stage.joinpath(*_rel(f).split("/"))
            link.parent.mkdir(parents=True, exist_ok=True)
            if link.is_symlink() or link.exists():
                link.unlink()
            src = media.card_path(root, f["src_rel"])
            edit = None if previews else self.active_edit(f)
            if edit:
                # 업로드 때 적용하는 EXIF 보정: 카드 파일 대신 고친 사본을 올린다
                try:
                    exifedit.apply_copy(src, str(link), edit)
                except Exception as e:      # exiftool 실패 등: 이 파일만 실패로
                    with contextlib.suppress(OSError):
                        link.unlink()
                    self.db.set_file(f["id"], status="failed", error=f"EXIF 보정 실패: {e}"[:500])
                    continue
                md5 = md5_file(str(link))
                if md5:
                    self.db.exif_edit_result(self.edit_lineage, f["src_rel"], md5, link.stat().st_size)
                ids.append(f["id"])
                if limit and len(ids) >= limit:
                    break
                continue
            if previews:
                data = preview.extract(src)
                if not data:
                    self.db.set_file(f["id"], status="skipped", error="RAW 안에 미리보기 JPEG가 없습니다")
                    continue
                link.write_bytes(data)
                self.db.set_file(f["id"], size=len(data))
            else:
                os.symlink(src, link)
            ids.append(f["id"])
            if limit and len(ids) >= limit:
                break
        return stage, ids

    def cleanup(self, job_id: str) -> None:
        stage = self.staging_root / job_id
        if stage.exists() or stage.is_symlink():
            shutil.rmtree(stage, ignore_errors=True)

    # --- 3. rclone copy --------------------------------------------------------
    def make_progress(self, job_id: str) -> Progress:
        p = Progress(job_id)
        for kind, by_status in self.db.job_counts(job_id).items():
            b = type_bucket(kind)
            t = p.by_type.setdefault(b, {"done": 0, "total": 0, "bytes_done": 0, "bytes_total": 0})
            for status, (n, size) in by_status.items():
                p.files_total += n
                p.bytes_total += size
                t["total"] += n
                t["bytes_total"] += size
                if status in DONE_STATES:
                    p.files_done += n
                    p.bytes_done += size
                    t["done"] += n
                    t["bytes_done"] += size
        return p

    async def run_all(self, job_id: str, root: str, settings: dict,
                      on_progress: Callable[[Progress], None]) -> RunResult:
        """원본 전부 → 확인용 JPG 배치들. 첫 실패에서 멈춘다."""
        res = await self.run_copy(job_id, root, settings, on_progress, previews=False)
        if res.code != 0:
            return res
        while self.db.one("SELECT 1 FROM job_files WHERE job_id=? AND kind=? AND status='pending' LIMIT 1",
                          (job_id, PREVIEW)):
            res = await self.run_copy(job_id, root, settings, on_progress, previews=True,
                                      limit=PREVIEW_BATCH)
            if res.code != 0:
                return res
        return res

    async def run_copy(self, job_id: str, root: str, settings: dict,
                       on_progress: Callable[[Progress], None], previews: bool = False,
                       limit: int | None = None) -> RunResult:
        stage, ids = await asyncio.get_running_loop().run_in_executor(
            None, lambda: self.build_staging(job_id, root, ("pending",), previews, limit))
        if not ids:
            self.cleanup(job_id)
            return RunResult(0)
        prog = self.make_progress(job_id)
        if previews:
            prog.phase = "previews"
        base_bytes = prog.bytes_done
        file_errors = 0
        last_emit = 0.0

        extra = ["--transfers", str(settings["rclone_transfers"])]
        if settings.get("rclone_bwlimit"):
            extra += ["--bwlimit", settings["rclone_bwlimit"]]
        if settings["conflict_policy"] == "skip":
            extra.append("--ignore-existing")

        def on_event(ev: LogEvent) -> None:
            nonlocal file_errors, last_emit
            if ev.kind == "stats" and ev.stats:
                s = ev.stats
                prog.bytes_done = min(prog.bytes_total, base_bytes + s.bytes_done)
                prog.speed_bps = s.speed_bps
                prog.eta_sec = s.eta_sec
                prog.current_file = s.current[0] if s.current else prog.current_file
            elif ev.kind == "copied" and ev.obj:
                f = self.db.file_by_dest(job_id, ev.obj)
                if f and f["status"] == "pending":
                    self.db.set_file(f["id"], status="done", error=None)
                    prog.files_done += 1
                    t = prog.by_type.get(type_bucket(f["kind"]))
                    if t:
                        t["done"] += 1
                        t["bytes_done"] += f["size"]
            elif ev.kind == "error" and ev.obj:
                f = self.db.file_by_dest(job_id, ev.obj)
                if f and f["status"] == "pending":
                    self.db.set_file(f["id"], status="failed", error=ev.msg[:500])
                    file_errors += 1
            now = time.monotonic()
            if now - last_emit >= 1.0:
                last_emit = now
                on_progress(prog)

        dst = self.rclone.remote_path(settings["drive_remote"])
        try:
            code, err_text = await self.rclone.copy(str(stage), dst, extra, on_event)
        except RcloneError as e:
            return RunResult(-1, e.detail or e.message, e.code)
        finally:
            if previews:
                self.cleanup(job_id)        # 생성한 JPG 는 배치마다 지운다
        on_progress(prog)

        if code == 0:
            # 성공: 이번 staging 에 있던 pending 은 rclone 이 '이미 같음'으로 건너뛴 파일
            with self.db.transaction() as c:
                c.executemany("UPDATE job_files SET status='done' WHERE id=? AND status='pending'",
                              [(i,) for i in ids])
            return RunResult(0)
        return RunResult(code, err_text, classify_error(err_text), file_errors)

    # --- 4. 검증 ---------------------------------------------------------------
    async def verify(self, job_id: str, root: str, settings: dict) -> int:
        stage, ids = await asyncio.get_running_loop().run_in_executor(
            None, self.build_staging, job_id, root, ("done",))
        if not ids:
            self.cleanup(job_id)
            return 0
        bad = []

        def on_line(mark: str, path: str) -> None:
            if mark in "-*!":
                bad.append((mark, path))

        try:
            await self.rclone.check_one_way(str(stage), self.rclone.remote_path(settings["drive_remote"]),
                                            on_line)
        finally:
            self.cleanup(job_id)
        reasons = {"-": "검증 실패: Drive에 없음", "*": "검증 실패: 내용이 다름", "!": "검증 실패: 확인 오류"}
        for mark, path in bad:
            f = self.db.file_by_dest(job_id, path)
            if f:
                self.db.set_file(f["id"], status="failed", error=reasons[mark])
        return len(bad)

    # --- 5. 기록 ---------------------------------------------------------------
    async def record(self, job_id: str, device_id: str, settings: dict) -> None:
        """업로드 이력 + Drive md5 를 캐시에 넣는다 (백업 상태 계산 때 카드 해시를 줄이기 위해).
        확인용 JPG 는 카드 파일이 아니므로 기록하지 않는다."""
        remote = settings["drive_remote"]
        by_dir: dict[str, list[dict]] = {}
        for f in self.db.iter_job_files(job_id, ("done", "exists")):
            if f["kind"] == PREVIEW:
                continue
            self.db.record_upload(device_id, f["src_rel"], f["size"], f["mtime"], _rel(f), job_id)
            if f["status"] == "done":
                by_dir.setdefault(f["dest_dir"], []).append(f)
        for d, files in by_dir.items():
            try:
                items = await self.rclone.lsjson(self.rclone.remote_path(remote, d), hashes=True)
            except RcloneError as e:
                log.warning("업로드 기록용 Drive 조회 실패 (%s): %s", d, e.message)
                continue
            drive = {it["Name"]: (int(it.get("Size", -1)), it.get("md5")) for it in items}
            for f in files:
                hit = drive.get(f["dest_name"])
                if self.active_edit(f):
                    continue            # 보정한 사본: Drive md5 는 카드 파일 md5 가 아니다
                if hit and hit[0] == f["size"] and hit[1]:
                    # rclone 이 업로드 때 md5 를 비교했으므로 Drive 값 = 카드 파일 md5
                    self.db.md5_put(device_id, f["src_rel"], f["size"], f["mtime"], hit[1])
