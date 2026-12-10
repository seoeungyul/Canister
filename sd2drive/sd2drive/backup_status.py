"""백업 상태: 카드 파일 ↔ Drive 대조 (명세 §7.3).

scope 는 항상 'all' — system 을 뺀 카드의 모든 파일. 업로드 설정과 무관하다.
파일마다 후보 Drive 경로 = 현재 패턴 경로 ∪ 업로드 이력 경로. 후보 중 하나라도
같은 크기 + 같은 md5 면 백업됨.
"""

from __future__ import annotations

import asyncio
import hashlib
import logging
import time
from dataclasses import dataclass
from typing import Callable

from . import media
from .db import DB
from .planner import PlanContext, drive_dir, matches_any, plan_card
from .profiles import Profiles
from .rclone import Rclone

log = logging.getLogger(__name__)

SAMPLE_MAX = 20


def md5_file(path: str, should_stop: Callable[[], bool] | None = None) -> str | None:
    h = hashlib.md5()
    with open(path, "rb") as f:
        while True:
            if should_stop and should_stop():
                return None
            chunk = f.read(1 << 20)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


@dataclass
class CardEntry:
    src_rel: str
    kind: str
    size: int
    mtime: float
    candidates: list[str]


async def compute(*, root: str, device_id: str, lineage: list[str], card_label: str | None,
                  settings: dict, profiles: Profiles, db: DB, rclone: Rclone,
                  progress: Callable[[dict], None] | None = None,
                  should_stop: Callable[[], bool] | None = None,
                  with_files: bool = False) -> dict:
    loop = asyncio.get_running_loop()
    started = time.time()

    def report(phase: str, **kw) -> None:
        if progress:
            progress({"device_id": device_id, "phase": phase, **kw})

    # 1) 카드 전체 계획 (scope=all)
    report("scanning")

    # 업로드 때 적용하는 EXIF 보정: 계획 날짜(폴더)에 반영하고, 보정해 올린 사본도 백업으로 친다
    edits = db.exif_edits(lineage)

    def edit_get(r, s, m):
        row = edits.get(r)
        return row["edit"] or None if db.exif_edit_valid(row, s, m) else None

    def new_ctx() -> PlanContext:
        return PlanContext(
            root=root, device_id=device_id, card_label=card_label, settings=settings, profiles=profiles,
            meta_cache_get=lambda r, s, m: db.meta_get(device_id, r, s, m),
            meta_cache_put=lambda r, s, m, dt, cam: db.meta_put(device_id, r, s, m, dt, cam),
            should_stop=should_stop, edit_get=edit_get)

    def scan() -> tuple[list[CardEntry], set[str]]:
        # 업로드 설정(종류·확장자·기타 파일 등)으로 올릴 파일. 백업 상태는 카드 전체를 보지만,
        # 설정에서 뺀 파일은 업로드 미리보기에 나오지 않으므로 따로 알려 줘야 한다.
        uploadable = {p.src_rel for p in plan_card(new_ctx(), scope="upload")}
        out = []
        for p in plan_card(new_ctx(), scope="all"):
            cands = [f"{drive_dir(p.kind, p.dest_dir, settings)}/{p.dest_name}"]
            for d in db.upload_dests(lineage, p.src_rel, p.size, p.mtime):
                if d not in cands:
                    cands.append(d)
            out.append(CardEntry(p.src_rel, p.kind, p.size, p.mtime, cands))
        return out, uploadable

    entries, uploadable = await loop.run_in_executor(None, scan)
    if should_stop and should_stop():
        raise asyncio.CancelledError()
    # 사용자가 "백업 필요 없음"으로 정한 파일 (카메라 앱 로그 등): 대조하지 않고 따로 센다
    ignore = settings.get("backup_ignore_globs") or []
    ignored = [e for e in entries if matches_any(ignore, e.src_rel)]
    if ignored:
        entries = [e for e in entries if not matches_any(ignore, e.src_rel)]

    # 2) 후보 폴더를 Drive 에서 조회
    # 경로는 모두 Drive 최상위 기준 (업로드 이력도 같은 기준으로 기록된다)
    remote = settings["drive_remote"]
    folders = sorted({c.rpartition("/")[0] for e in entries for c in e.candidates})
    listing: dict[str, dict[str, tuple[int, str | None]]] = {}
    for i, folder in enumerate(folders):
        if should_stop and should_stop():
            raise asyncio.CancelledError()
        items = await rclone.lsjson(rclone.remote_path(remote, folder), hashes=True)
        listing[folder] = {it["Name"]: (int(it.get("Size", -1)), it.get("md5")) for it in items}
        report("drive", folders_done=i + 1, folders_total=len(folders))

    # 3) 대조
    backed, missing = [], []
    missing_by_type: dict[str, dict] = {}
    hashed = 0
    for i, e in enumerate(entries):
        if should_stop and should_stop():
            raise asyncio.CancelledError()
        row = edits.get(e.src_rel)
        row = row if db.exif_edit_valid(row, e.size, e.mtime) else None
        edited = {m for m in [row["result_md5"], *row["history"]] if m} if row else set()
        drive_md5s = []
        for c in e.candidates:
            d, _, n = c.rpartition("/")
            hit = listing.get(d, {}).get(n)
            if hit and hit[1] and (hit[0] == e.size or hit[1].lower() in edited):
                drive_md5s.append(hit[1].lower())
        ok = bool(edited & set(drive_md5s))
        if drive_md5s and not ok:
            md5 = db.md5_get(lineage, e.src_rel, e.size, e.mtime)
            if md5 is None:
                path = media.card_path(root, e.src_rel)
                md5 = await loop.run_in_executor(None, md5_file, path, should_stop)
                if md5 is None:
                    raise asyncio.CancelledError()
                db.md5_put(device_id, e.src_rel, e.size, e.mtime, md5)
                hashed += 1
            ok = md5.lower() in drive_md5s
        if ok:
            backed.append(e)
        else:
            missing.append(e)
            t = missing_by_type.setdefault(e.kind, {"count": 0, "bytes": 0})
            t["count"] += 1
            t["bytes"] += e.size
        if i % 50 == 0:
            report("comparing", files_done=i + 1, files_total=len(entries))

    excluded = [e for e in missing if e.src_rel not in uploadable]
    last = db.latest_job(lineage, ("done", "partial", "failed", "cancelled", "interrupted", "error"))
    result = {
        "scope": "all",
        "device_id": device_id,
        "total": len(entries),
        "total_bytes": sum(e.size for e in entries),
        "backed_up": len(backed),
        "missing": len(missing),
        "missing_bytes": sum(e.size for e in missing),
        "missing_by_type": missing_by_type,
        "missing_sample": [e.src_rel for e in missing[:SAMPLE_MAX]],
        # 없는 파일 중 업로드 설정에서 빠져 미리보기·업로드에 나오지 않는 것
        "missing_excluded": len(excluded),
        "missing_excluded_bytes": sum(e.size for e in excluded),
        "missing_excluded_sample": [e.src_rel for e in excluded[:SAMPLE_MAX]],
        "ignored": len(ignored),
        "ignored_bytes": sum(e.size for e in ignored),
        "ignored_sample": [e.src_rel for e in ignored[:SAMPLE_MAX]],
        "checked_at": time.time(),
        "duration_sec": round(time.time() - started, 1),
        "hashed_files": hashed,
        "last_job": ({"id": last["id"], "status": last["status"], "finished_at": last["finished_at"]}
                     if last else None),
        "stale": False,
    }
    db.backup_status_put(device_id, result)
    report("done", result=result)
    if with_files:
        result = dict(result)
        result["_backed_files"] = [(e.src_rel, e.kind, e.size, e.mtime) for e in backed]
        result["_missing_files"] = [(e.src_rel, e.kind, e.size, e.mtime) for e in missing]
    return result
