"""JobManager: 상태 머신, 순차 작업 큐, 카드 도구 오케스트레이션 (명세 §5, §6.8, §7).

카드 I/O 를 하는 작업(계획, 업로드, 백업 상태, 카드 도구)은 모두 op_lock 하나로 직렬화한다.
업로드는 큐에서 하나씩, 카드 도구는 API 에서 바로 실행하되 잠겨 있으면 409 device_busy.
"""

from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import os
import shutil
import time
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Any

from . import backup_status, cardtools, config, gallery, media, paths, planner, safety, sonydb
from .confirm import ConfirmError, ConfirmStore
from .db import DB
from .devices import DeviceInfo
from .errors import ApiError, bad_request, device_busy, device_not_found
from .events import EventBus
from .led import Led
from .mounter import Mounter, MountError
from .planner import PlanContext, drive_dir, plan_card
from .profiles import Profiles
from .rclone import ERROR_MESSAGES, Rclone, RcloneError
from .uploader import Uploader, type_bucket

log = logging.getLogger(__name__)

FINISHED = ("done", "partial", "failed", "cancelled", "interrupted", "error")
DESTRUCTIVE = ("format", "delete_originals", "sonydb_delete", "sonydb_restore", "delete_media")
TOOL_STATE = {"format": "formatting", "delete_originals": "deleting_originals", "delete_media": "deleting_originals",
              "sonydb_backup": "sonydb_backup", "sonydb_delete": "sonydb_delete",
              "sonydb_restore": "sonydb_restore"}


@dataclass
class Card:
    info: DeviceInfo
    generation: int
    inserted_at: float = field(default_factory=time.time)
    mountpoint: str | None = None
    mounted: bool = False
    ejected: bool = False
    mount_error: str | None = None
    sony_db_present: bool | None = None
    cameras: list[str] = field(default_factory=list)
    removed: bool = False

    @property
    def id(self) -> str:
        return self.info.device_id


class Cancelled(Exception):
    pass


class JobManager:
    def __init__(self, *, settings: config.Settings, db: DB, bus: EventBus, rclone: Rclone,
                 mounter: Mounter, probe: safety.SystemProbe, profiles: Profiles,
                 led: Led | None, staging_root: Path, sonydb_dir: Path):
        self.settings = settings
        self.db = db
        self.bus = bus
        self.rclone = rclone
        self.mounter = mounter
        self.probe = probe
        self.profiles = profiles
        self.led = led
        self.sonydb_dir = Path(sonydb_dir)
        self.uploader = Uploader(db, rclone, staging_root)
        self.confirm = ConfirmStore()

        self.cards: dict[str, Card] = {}
        self.state = "idle"
        self.current: dict | None = None
        self.progress: dict | None = None
        self.drive_issue: dict | None = None
        self.last_error: dict | None = None

        self.op_lock = asyncio.Lock()
        self.queue: asyncio.Queue = asyncio.Queue()
        self._gen = 0
        self._cancel_job: str | None = None
        self._cancel_event = asyncio.Event()
        self._worker: asyncio.Task | None = None
        self._bg: set[asyncio.Task] = set()
        self.suppressed_disks: set[str] = set()
        self.detector = None    # __main__ 에서 연결 (포맷 뒤 rescan 용)
        self._planning: dict[str, asyncio.Future] = {}     # 카드별 진행 중인 계획 (끝나면 결과가 채워짐)

    # ------------------------------------------------------------------ 기본
    def start(self) -> None:
        n = self.db.mark_running_interrupted()
        if n:
            log.warning("재시작 전 진행 중이던 작업 %d개를 interrupted 로 표시", n)
        self._worker = asyncio.get_running_loop().create_task(self._work_loop())

    async def stop(self) -> None:
        self.rclone.terminate()
        for t in [self._worker, *self._bg]:
            if t:
                t.cancel()
        for t in [self._worker, *self._bg]:
            if t:
                with contextlib.suppress(asyncio.CancelledError, Exception):
                    await t
        if self.led:
            self.led.close()

    def _spawn(self, coro) -> asyncio.Task:
        t = asyncio.get_running_loop().create_task(coro)
        self._bg.add(t)
        t.add_done_callback(self._bg.discard)
        return t

    def _set_state(self, state: str, current: dict | None = None, keep_current: bool = False) -> None:
        self.state = state
        if not keep_current:
            self.current = current
        if self.led:
            if state in ("uploading", "verifying", "finishing", "planning", "mounting"):
                self.led.set("uploading")
            elif state in TOOL_STATE.values():
                self.led.set("card_tool")
            elif state == "done":
                self.led.set("done")
            elif state == "error":
                self.led.set("error")
            else:
                self.led.set("idle")
        self.bus.emit("state", self.status_brief())

    def _idle_state(self) -> str:
        """작업이 없을 때의 상태."""
        if any(self._planned_job(c.id) for c in self.cards.values() if not c.removed):
            return "awaiting_start"
        return "detected" if self.cards else "idle"

    def _emit_error(self, code: str, message: str, **extra) -> None:
        self.last_error = {"code": code, "message": message, "at": time.time(), **extra}
        self.bus.emit("error", self.last_error)

    def _drive_error(self, e: RcloneError) -> None:
        if e.code in ("drive_auth", "drive_quota", "drive_not_configured"):
            self.drive_issue = {"code": e.code, "message": e.message, "at": time.time()}

    def _drive_ok(self) -> None:
        self.drive_issue = None

    # ------------------------------------------------------------------ 디바이스 이벤트
    def on_device_event(self, kind: str, payload: Any) -> None:
        if kind == "added":
            self._on_added(payload)
        elif kind == "removed":
            self._on_removed(payload)

    def _on_added(self, info: DeviceInfo) -> None:
        if info.disk in self.suppressed_disks:
            return
        existing = self.cards.get(info.device_id)
        if existing and not existing.removed and existing.info.devnode == info.devnode:
            return      # 같은 카드의 중복 이벤트
        self._gen += 1
        card = Card(info=info, generation=self._gen)
        self.cards[info.device_id] = card
        self.db.device_seen(info.device_id, info.label, info.fs, info.size)
        log.info("카드 감지: %s (%s, %s, %s)", info.label, info.device_id, info.fs, info.devnode)
        self.bus.emit("device_added", self.device_api(card))
        if self.state == "idle":
            self._set_state("detected")
        self.queue.put_nowait(("insert", info.device_id, card.generation))

    def _on_removed(self, devnode: str) -> None:
        for card in [c for c in self.cards.values() if devnode in (c.info.devnode, c.info.disk)]:
            if card.info.disk in self.suppressed_disks:
                continue
            card.removed = True
            del self.cards[card.id]
            self.confirm.invalidate_device(card.id)
            log.info("카드 제거: %s (%s)", card.info.label, card.id)
            if self.current and self.current.get("device_id") == card.id:
                log.error("작업 중에 카드가 제거되었습니다")
                self.rclone.terminate()
                self._cancel_event.set()
            if card.mounted and card.info.fake_root is None:
                self._spawn(self.mounter.umount(card.info, lazy=True))
            # 계획만 된 작업은 정리
            planned = self._planned_job(card.id)
            if planned:
                self.db.delete_job(planned["id"])
            self.bus.emit("device_removed", {"id": card.id, "devnode": card.info.devnode})
        if not self.current:
            self._set_state(self._idle_state())

    # ------------------------------------------------------------------ 큐
    async def _work_loop(self) -> None:
        while True:
            kind, ref, extra = await self.queue.get()
            try:
                async with self.op_lock:
                    if kind == "insert":
                        await self._handle_insert(ref, extra)
                    elif kind == "run":
                        await self._run_job(ref)
            except asyncio.CancelledError:
                raise
            except Exception:
                log.exception("작업 처리 중 예기치 않은 오류 (%s %s)", kind, ref)
                self._set_state("error")
            finally:
                self.current = None
                self.progress = None
                if self.state not in ("done", "error", "cancelled"):
                    self._set_state(self._idle_state())

    async def _handle_insert(self, device_id: str, generation: int) -> None:
        card = self.cards.get(device_id)
        if not card or card.generation != generation:
            return
        try:
            await self._ensure_mounted(card)
        except ApiError:
            return
        lineage = self.db.lineage(card.id)
        last = self.db.latest_job(lineage)
        if last and last["status"] == "interrupted" and self.settings["auto_resume"]:
            log.info("중단된 작업 %s 를 이어서 업로드합니다", last["id"])
            self.db.update_job(last["id"], status="queued", error_code=None, error_message=None)
            await self._run_job(last["id"])
            return
        job_id = self._new_job_id()
        self.db.create_job(job_id, card.id, card.info.label, "planned", {}, self.settings.snapshot())
        ok = await self._plan(card, job_id)
        if not ok:
            return
        job = self.db.get_job(job_id)
        if job["summary"]["upload_files"] == 0:
            self._set_state(self._idle_state())
            return
        if self.settings["auto_start"]:
            self.db.update_job(job_id, status="queued")
            await self._run_job(job_id)
        else:
            self._set_state("awaiting_start", {"device_id": card.id, "job_id": job_id})

    def _new_job_id(self) -> str:
        base = "j_" + datetime.now().strftime("%Y%m%d_%H%M%S")
        jid, n = base, 1
        while self.db.get_job(jid):
            jid = f"{base}_{n}"
            n += 1
        return jid

    def _planned_job(self, device_id: str) -> dict | None:
        r = self.db.one("SELECT id FROM jobs WHERE device_id=? AND status='planned'"
                        " ORDER BY created_at DESC LIMIT 1", (device_id,))
        return self.db.get_job(r[0]) if r else None

    # ------------------------------------------------------------------ 마운트
    async def _ensure_mounted(self, card: Card) -> str:
        if card.mounted and card.mountpoint:
            return card.mountpoint
        self._set_state("mounting", {"device_id": card.id})
        try:
            mp = await self.mounter.mount(card.info)
        except MountError as e:
            card.mount_error = e.message
            log.error("마운트 실패 %s: %s\n%s", card.info.devnode, e.message, e.detail)
            self._emit_error("mount_failed", e.message, device_id=card.id, detail=e.detail[-500:])
            self._set_state("error", {"device_id": card.id})
            raise ApiError(500, "mount_failed", e.message)
        card.mountpoint, card.mounted, card.ejected, card.mount_error = mp, True, False, None
        card.sony_db_present = await asyncio.get_running_loop().run_in_executor(
            None, self._quick_sony_present, mp)
        self.bus.emit("device_updated", self.device_api(card))
        return mp

    def _quick_sony_present(self, root: str) -> bool:
        for g in ("still_db", "video_db"):
            for top in self.profiles.group_roots(g):
                if top and os.path.isdir(os.path.join(root, *top.split("/"))):
                    return True
        return False

    # ------------------------------------------------------------------ 계획
    async def _plan(self, card: Card, job_id: str) -> bool:
        """job_files 를 채우고 요약을 저장한다. 실패하면 False.
        진행 중에는 self._planning 에 등록해서, 같은 카드의 계획 요청이 409 대신 기다릴 수 있게 한다."""
        fut = asyncio.get_running_loop().create_future()
        self._planning[card.id] = fut
        ok = False
        try:
            ok = await self._plan_inner(card, job_id)
            return ok
        finally:
            if self._planning.get(card.id) is fut:
                del self._planning[card.id]
            if not fut.done():
                fut.set_result(ok)

    async def _plan_inner(self, card: Card, job_id: str) -> bool:
        job = self.db.get_job(job_id)
        settings = job["settings"]
        self._set_state("planning", {"device_id": card.id, "job_id": job_id})
        self.db.clear_job_files(job_id)
        loop = asyncio.get_running_loop()
        device_id = card.id
        ctx = PlanContext(
            root=card.mountpoint, device_id=device_id, card_label=card.info.label,
            settings=settings, profiles=self.profiles,
            meta_cache_get=lambda r, s, m: self.db.meta_get(device_id, r, s, m),
            meta_cache_put=lambda r, s, m, dt, cam: self.db.meta_put(device_id, r, s, m, dt, cam),
            should_stop=lambda: card.removed, edit_get=self._edit_getter(card))

        def do_plan() -> int:
            n = 0
            last: dict[str, int] = {}       # 짝(사이드카·미리보기)은 원본 바로 뒤에 나온다
            with self.db.transaction():
                for p in plan_card(ctx, "upload"):
                    partner = last.get(p.partner_of) if p.partner_of else None
                    fid = self.db.insert_job_file(job_id, p.src_rel, p.kind, p.size, p.mtime,
                                                  drive_dir(p.kind, p.dest_dir, settings), p.dest_name,
                                                  partner)
                    if not p.partner_of:
                        last = {p.src_rel: fid}
                    n += 1
            return n

        try:
            await loop.run_in_executor(None, do_plan)
        except Exception as e:
            log.exception("계획 실패")
            self._emit_error("plan_failed", f"계획을 세우지 못했습니다: {e}", device_id=card.id)
            self.db.update_job(job_id, status="error", error_code="plan_failed", error_message=str(e),
                               finished_at=time.time())
            self._set_state("error")
            return False
        if card.removed:
            return False

        drive_checked = 0
        stats = {"exists": 0, "renamed": 0, "skipped": 0}
        try:
            stats = await self.uploader.resolve_conflicts(
                job_id, card.mountpoint, card.id, self.db.lineage(card.id), settings,
                should_stop=lambda: card.removed)
            drive_checked = 1
            self._drive_ok()
        except RcloneError as e:
            self._drive_error(e)
            log.warning("계획 중 Drive 대조 생략 (%s): 업로드 시작 때 다시 확인합니다", e.message)
        except asyncio.CancelledError:
            if card.removed:
                return False
            raise

        cams = sorted(set(ctx.camera_by_model.values()))
        card.cameras = cams
        summary = self._summary(job_id, ctx.excluded, stats, drive_checked, cams)
        self.db.update_job(job_id, summary=summary, drive_checked=drive_checked)
        self.bus.emit("plan_ready", {"device_id": card.id, "job_id": job_id, "summary": summary})
        return True

    def _summary(self, job_id: str, excluded: dict, stats: dict, drive_checked: int,
                 cameras: list[str]) -> dict:
        counts = self.db.job_counts(job_id)
        by_type: dict[str, dict] = {}
        total_n = total_b = up_n = up_b = 0
        for kind, by_status in counts.items():
            b = by_type.setdefault(type_bucket(kind), {"count": 0, "bytes": 0, "upload_count": 0,
                                                       "upload_bytes": 0, "exists": 0})
            for status, (n, size) in by_status.items():
                b["count"] += n
                b["bytes"] += size
                total_n += n
                total_b += size
                if status == "pending":
                    b["upload_count"] += n
                    b["upload_bytes"] += size
                    up_n += n
                    up_b += size
                elif status == "exists":
                    b["exists"] += n
        return {"files": total_n, "bytes": total_b, "upload_files": up_n, "upload_bytes": up_b,
                "exists": stats.get("exists", 0), "renamed": stats.get("renamed", 0),
                "skipped_conflict": stats.get("skipped", 0), "excluded": excluded,
                "by_type": by_type, "folders": self.db.job_folder_summary(job_id),
                "cameras": cameras, "drive_checked": bool(drive_checked)}

    async def replan(self, device_id: str, overrides: dict | None) -> dict:
        """POST /devices/{id}/plan"""
        card = self._card(device_id)
        ov = config.validate_patch(overrides or {}, config.OVERRIDABLE)
        # 같은 카드를 이미 계획 중이면 (앱이 화면을 나갔다 다시 들어온 경우 등) 409 대신 끝날 때까지 기다린다
        pending = self._planning.get(card.id)
        if pending is not None:
            await asyncio.shield(pending)
            planned = self._planned_job(card.id)
            if planned and planned.get("summary") and (planned["overrides"] or {}) == ov:
                return self.plan_api(planned)
            # 계획 뒤에 이어지는 짧은 작업(백업 상태 확인 등)이 잠금을 잡고 있을 수 있다: 잠깐 기다린다
            try:
                await asyncio.wait_for(self.op_lock.acquire(), 30)
            except asyncio.TimeoutError:
                raise device_busy()
        elif self.op_lock.locked():
            raise device_busy()
        else:
            await self.op_lock.acquire()
        try:
            try:
                await self._ensure_mounted(card)
                old = self._planned_job(card.id)
                if old:
                    self.db.delete_job(old["id"])
                job_id = self._new_job_id()
                self.db.create_job(job_id, card.id, card.info.label, "planned", ov,
                                   self.settings.snapshot(ov))
                ok = await self._plan(card, job_id)
            finally:
                self.current = None
                if self.state not in ("error",):
                    self._set_state(self._idle_state())
        finally:
            self.op_lock.release()
        if not ok:
            raise ApiError(500, "plan_failed", "계획을 세우지 못했습니다.")
        return self.plan_api(self.db.get_job(job_id))

    def get_plan(self, device_id: str) -> dict:
        card = self._card(device_id)
        job = self._planned_job(card.id) or self.db.latest_job(self.db.lineage(card.id))
        if not job or not job.get("summary"):
            raise ApiError(404, "no_plan", "아직 계획이 없습니다.")
        return self.plan_api(job)

    def plan_api(self, job: dict) -> dict:
        return {"device_id": job["device_id"], "job_id": job["id"], "status": job["status"],
                "overrides": job["overrides"], "summary": job["summary"],
                "created_at": job["created_at"]}

    # ------------------------------------------------------------------ 업로드 작업
    def start_job(self, device_id: str, overrides: dict | None) -> dict:
        """POST /jobs"""
        card = self._card(device_id)
        ov = config.validate_patch(overrides or {}, config.OVERRIDABLE)
        active = self.db.one("SELECT id FROM jobs WHERE device_id=? AND status IN ('queued','running')",
                             (card.id,))
        if active:
            raise ApiError(409, "device_busy", "이 카드는 이미 업로드 중이거나 대기 중입니다.",
                           job_id=active[0])
        planned = self._planned_job(card.id)
        if planned and (planned["overrides"] or {}) == ov:
            job_id = planned["id"]
            self.db.update_job(job_id, status="queued")
        else:
            if planned:
                self.db.delete_job(planned["id"])
            job_id = self._new_job_id()
            self.db.create_job(job_id, card.id, card.info.label, "queued", ov, self.settings.snapshot(ov))
        self.queue.put_nowait(("run", job_id, None))
        self.bus.emit("job_queued", {"job_id": job_id, "device_id": card.id})
        return self.job_api(self.db.get_job(job_id))

    def retry_job(self, job_id: str) -> dict:
        old = self.db.get_job(job_id)
        if not old:
            raise ApiError(404, "job_not_found", "작업을 찾을 수 없습니다.")
        if old["status"] not in FINISHED:
            raise ApiError(409, "job_active", "아직 끝나지 않은 작업입니다.")
        lineage = self.db.lineage(old["device_id"])
        card = next((c for c in self.cards.values() if c.id in lineage and not c.removed), None)
        if not card:
            raise ApiError(409, "device_not_present", "이 작업의 카드가 꽂혀 있지 않습니다.")
        new_id = self._new_job_id()
        self.db.create_job(new_id, card.id, card.info.label, "queued", old["overrides"],
                           old["settings"], retry_of=job_id)
        n = self.db.copy_job_files(job_id, new_id, ("failed", "pending"))
        if n == 0:
            self.db.delete_job(new_id)
            raise ApiError(409, "nothing_to_retry", "다시 올릴 실패 파일이 없습니다.")
        self.db.update_job(new_id, drive_checked=1)
        self.queue.put_nowait(("run", new_id, None))
        return self.job_api(self.db.get_job(new_id))

    def cancel_job(self, job_id: str) -> dict:
        job = self.db.get_job(job_id)
        if not job:
            raise ApiError(404, "job_not_found", "작업을 찾을 수 없습니다.")
        if job["status"] in ("planned", "queued"):
            self.db.update_job(job_id, status="cancelled", finished_at=time.time())
        elif job["status"] == "running":
            self._cancel_job = job_id
            self._cancel_event.set()
            self.rclone.terminate()
        else:
            raise ApiError(409, "job_finished", "이미 끝난 작업입니다.")
        return self.job_api(self.db.get_job(job_id))

    async def _run_job(self, job_id: str) -> None:
        job = self.db.get_job(job_id)
        if not job or job["status"] not in ("queued",):
            return
        card = self.cards.get(job["device_id"])
        if not card or card.removed:
            self.db.update_job(job_id, status="error", error_code="device_removed",
                               error_message="카드가 없습니다.", finished_at=time.time())
            return
        self._cancel_event.clear()
        self._cancel_job = None
        settings = job["settings"]
        try:
            await self._ensure_mounted(card)
        except ApiError as e:
            self.db.update_job(job_id, status="error", error_code=e.code, error_message=e.message,
                               finished_at=time.time())
            return

        self.db.update_job(job_id, status="running", started_at=job["started_at"] or time.time(),
                           attempts=(job["attempts"] or 0) + 1)
        cur = {"device_id": card.id, "job_id": job_id}

        # 아직 파일이 없으면(POST /jobs 로 새로 만든 작업) 계획부터
        if self.db.one("SELECT COUNT(*) FROM job_files WHERE job_id=?", (job_id,))[0] == 0:
            if not await self._plan(card, job_id):
                self.db.update_job(job_id, status="error", finished_at=time.time())
                return
            job = self.db.get_job(job_id)

        self.uploader.load_edits(self.db.lineage(card.id))
        status, ecode, emsg = await self._upload_loop(card, job, cur)

        # 기록 + 정리
        if status not in ("cancelled",) and not card.removed:
            self._set_state("finishing", cur)
            with contextlib.suppress(RcloneError):
                await self.uploader.record(job_id, card.id, settings)
            with contextlib.suppress(RcloneError):
                await self._remove_replaced(card, job_id, settings)
        else:
            # 카드가 빠졌어도 이미 올라간 파일 기록은 남긴다 (Drive 조회 없이)
            for f in self.db.iter_job_files(job_id, ("done", "exists")):
                dest = f"{f['dest_dir']}/{f['dest_name']}" if f["dest_dir"] else f["dest_name"]
                self.db.record_upload(card.id, f["src_rel"], f["size"], f["mtime"], dest, job_id)
        self.uploader.cleanup(job_id)

        counts = self.uploader.make_progress(job_id)
        failed = self.db.one("SELECT COUNT(*) FROM job_files WHERE job_id=? AND status='failed'",
                             (job_id,))[0]
        if status == "ok":
            if failed:
                status = "partial" if counts.files_done > 0 else "failed"
                ecode = ecode or "file_errors"
                emsg = emsg or f"{failed}개 파일을 올리지 못했습니다."
            else:
                status = "done"
        self.db.update_job(job_id, status=status, finished_at=time.time(), error_code=ecode,
                           error_message=emsg)
        self._mark_backup_stale(card.id)
        final = self.job_api(self.db.get_job(job_id))
        self.bus.emit("job_finished", final)
        log.info("작업 %s 종료: %s (%s/%s 파일)", job_id, status, counts.files_done, counts.files_total)

        if status == "done" and self.settings["sony_db_cleanup_orphans"] and card.sony_db_present \
                and not card.removed:
            await self._cleanup_sony_orphans(card, cur)
        if status in ("done", "partial") and settings.get("auto_eject", self.settings["auto_eject"]) \
                and not card.removed:
            await self._eject(card)
        if status in ("done",):
            self._set_state("done", cur)
        elif status == "cancelled":
            self._set_state("cancelled", cur)
        else:
            if ecode:
                self._emit_error(ecode, emsg or "", job_id=job_id, device_id=card.id)
            self._set_state("error", cur)

    async def _cleanup_sony_orphans(self, card: Card, cur: dict) -> dict | None:
        """업로드 뒤 (옵션): 소니 DB 의 '?' 항목 정리. 먼저 읽기만 해서 정리할 게 있을 때만 백업·쓰기."""
        loop = asyncio.get_running_loop()
        try:
            from . import sonyidb
            st = await loop.run_in_executor(None, sonyidb.status, card.mountpoint)
            if not st["orphans"]:
                return None
            self._set_state("finishing", cur)
            await self._sony_backup(card, "before_orphan_cleanup")
            async with self.mounter.rw(card.info) as root:
                res = await loop.run_in_executor(None, sonydb.cleanup_orphans, root)
        except Exception as e:
            log.warning("소니 DB '?' 항목 정리 실패: %s", e)
            return None
        if res["reason"]:
            log.warning("소니 DB '?' 항목은 그대로 둠: %s", res["reason"])
        else:
            log.info("소니 DB '?' 항목 %d개 정리 (한쪽만 없는 RAW+JPEG %d개는 그대로)", res["updated"], res["partial"])
        self.bus.emit("sony_db_cleaned", {"device_id": card.id, **res})
        return res

    async def _upload_loop(self, card: Card, job: dict, cur: dict) -> tuple[str, str | None, str | None]:
        """('ok'|'cancelled'|'error', error_code, message)"""
        job_id, settings = job["id"], job["settings"]
        retries = 0

        def on_progress(p) -> None:
            self.progress = p.to_api()
            self.bus.emit("progress", self.progress)

        while True:
            if card.removed:
                return "error", "device_removed", "업로드 중에 카드가 제거되었습니다."
            if self._cancel_job == job_id:
                return "cancelled", None, None
            self._set_state("uploading", cur)
            try:
                if not self.db.get_job(job_id)["drive_checked"]:
                    await self.uploader.resolve_conflicts(
                        job_id, card.mountpoint, card.id, self.db.lineage(card.id), settings,
                        should_stop=lambda: card.removed or self._cancel_job == job_id)
                    self.db.update_job(job_id, drive_checked=1)
                result = await self.uploader.run_all(job_id, card.mountpoint, settings, on_progress)
            except RcloneError as e:
                from .uploader import RunResult
                result = RunResult(-1, e.detail or e.message, e.code)
            except asyncio.CancelledError:
                if card.removed or self._cancel_job == job_id:
                    result = None
                else:
                    raise
            if card.removed:
                return "error", "device_removed", "업로드 중에 카드가 제거되었습니다."
            if self._cancel_job == job_id:
                return "cancelled", None, None
            if result is None:
                continue

            if result.code == 0:
                self._drive_ok()
                break
            code = result.error_code or "rclone_error"
            if code in ("drive_auth", "drive_quota", "drive_not_configured"):
                self.drive_issue = {"code": code, "message": ERROR_MESSAGES[code], "at": time.time()}
                self._fail_pending(job_id, ERROR_MESSAGES[code])
                return "error", code, ERROR_MESSAGES[code]
            if code == "offline":
                if settings["offline_policy"] == "retry" and retries < settings["retry_max"]:
                    retries += 1
                    wait = settings["retry_interval_sec"]
                    log.warning("네트워크 끊김: %d초 뒤 재시도 (%d/%d)", wait, retries, settings["retry_max"])
                    self.db.set_files_status(job_id, "failed", "pending")
                    self.progress = {**(self.progress or {"job_id": job_id}), "phase": "waiting_network",
                                     "retry_in_sec": wait, "retry": retries}
                    self.bus.emit("progress", self.progress)
                    self._emit_error("offline", f"네트워크가 끊겼습니다. {wait}초 뒤 다시 시도합니다.",
                                     job_id=job_id, retry=retries, will_retry=True)
                    try:
                        await asyncio.wait_for(self._cancel_event.wait(), wait)
                    except asyncio.TimeoutError:
                        pass
                    continue
                self._fail_pending(job_id, ERROR_MESSAGES["offline"])
                return "error", "offline", ERROR_MESSAGES["offline"]
            if result.failed_files:
                break       # 일부 파일만 실패: partial 로 처리
            self._fail_pending(job_id, (result.error_text or "rclone 오류")[-300:])
            return "error", "rclone_error", (result.error_text or ERROR_MESSAGES["rclone_error"])[-300:]

        # 남은 pending 은 실패로 (rclone 이 오류로 끝났지만 일부만 실패한 경우)
        self._fail_pending(job_id, "업로드되지 않았습니다.")
        if settings["verify_after_upload"] and not card.removed:
            self._set_state("verifying", cur)
            try:
                bad = await self.uploader.verify(job_id, card.mountpoint, settings)
                if bad:
                    log.error("검증 실패 %d개", bad)
            except RcloneError as e:
                log.error("검증 실행 실패: %s", e.message)
        return "ok", None, None

    def _fail_pending(self, job_id: str, msg: str) -> None:
        self.db.execute("UPDATE job_files SET status='failed', error=? WHERE job_id=? AND status='pending'",
                        (msg, job_id))

    # ------------------------------------------------------------------ 꺼내기
    async def _eject(self, card: Card) -> None:
        if not card.mounted:
            return
        await self.mounter.umount(card.info)
        card.mounted, card.ejected, card.mountpoint = False, True, None
        self.bus.emit("device_updated", self.device_api(card))

    async def eject(self, device_id: str) -> dict:
        card = self._card(device_id)
        if self.op_lock.locked():
            raise device_busy()
        async with self.op_lock:
            await self._eject(card)
        return self.device_api(card)

    # ------------------------------------------------------------------ 백업 상태
    def _mark_backup_stale(self, device_id: str) -> None:
        bs = self.db.backup_status_get(device_id)
        if bs and not bs.get("stale"):
            bs["stale"] = True
            self.db.backup_status_put(device_id, bs)

    def backup_settings_changed(self) -> None:
        """백업 판정에 쓰는 설정이 바뀌었다: 꽂힌 카드의 결과를 오래된 것으로 표시한다 (다시 확인 필요)."""
        for card in self.cards.values():
            if card.removed:
                continue
            self._mark_backup_stale(card.id)
            self.bus.emit("device_updated", self.device_api(card))

    def get_backup_status(self, device_id: str) -> dict:
        card = self._card(device_id)
        bs = self.db.backup_status_get(card.id)
        if not bs:
            return {"device_id": card.id, "scope": "all", "computed": False, "stale": True}
        if bs.get("checked_at", 0) < card.inserted_at:
            bs["stale"] = True      # 카드를 다시 꽂았다 (카메라에서 바뀌었을 수 있음)
        bs["computed"] = True
        return bs

    async def _compute_backup(self, card: Card, with_files: bool = False) -> dict:
        def progress(d: dict) -> None:
            if d.get("phase") != "done":
                self.bus.emit("backup_status", {**d, "running": True})
        try:
            res = await backup_status.compute(
                root=card.mountpoint, device_id=card.id, lineage=self.db.lineage(card.id),
                card_label=card.info.label, settings=self.settings.snapshot(), profiles=self.profiles,
                db=self.db, rclone=self.rclone, progress=progress,
                should_stop=lambda: card.removed, with_files=with_files)
            self._drive_ok()
        except RcloneError as e:
            self._drive_error(e)
            self.bus.emit("backup_status", {"device_id": card.id, "running": False, "error": e.code,
                                            "message": e.message})
            raise ApiError(503, e.code, e.message)
        public = {k: v for k, v in res.items() if not k.startswith("_")}
        self.bus.emit("backup_status", {"device_id": card.id, "running": False, "result": public})
        self.bus.emit("device_updated", self.device_api(card))
        return res

    def refresh_backup_status(self, device_id: str) -> dict:
        card = self._card(device_id)
        if self.op_lock.locked():
            raise device_busy()

        async def task():
            async with self.op_lock:
                try:
                    await self._ensure_mounted(card)
                    self._set_state("checking_backup", {"device_id": card.id})
                    await self._compute_backup(card)
                except ApiError as e:
                    log.error("백업 상태 계산 실패: %s", e.message)
                except Exception:
                    log.exception("백업 상태 계산 실패")
                finally:
                    self.current = None
                    self._set_state(self._idle_state())
        self._spawn(task())
        return {"started": True, "device_id": card.id}

    # ------------------------------------------------------------------ 카드 도구: prepare/confirm
    def _fingerprint(self, card: Card) -> tuple:
        i = card.info
        return (i.device_id, i.devnode, i.disk, i.size, i.label, card.generation)

    def _guard(self, card: Card, busy: bool) -> None:
        ctx = safety.GuardContext(mounted_ids={c.id for c in self.cards.values() if c.mounted},
                                  busy=busy)
        try:
            safety.check_target(card.info, ctx, self.probe)
        except safety.UnsafeTarget as e:
            raise ApiError(403, "unsafe_target",
                           f"이 장치에는 이 작업을 할 수 없습니다: {safety.describe(e.reasons)}",
                           reasons=e.reasons)

    async def prepare(self, action: str, device_id: str, body: dict) -> dict:
        if action not in DESTRUCTIVE:
            raise bad_request("알 수 없는 작업입니다.")
        card = self._card(device_id)
        if self.op_lock.locked():
            raise device_busy()
        async with self.op_lock:
            try:
                await self._ensure_mounted(card)
                self._guard(card, busy=False)
                self._set_state("preparing", {"device_id": card.id, "action": action})
                return await self._prepare_inner(action, card, body or {})
            finally:
                self.current = None
                self._set_state(self._idle_state())

    async def _prepare_inner(self, action: str, card: Card, body: dict) -> dict:
        lineage = self.db.lineage(card.id)
        last = self.db.latest_job(lineage, FINISHED)
        sdb_list = self.db.sonydb_list(lineage)
        resp: dict[str, Any] = {
            "action": action,
            "device": {"id": card.id, "label": card.info.label, "fs": card.info.fs,
                       "size": card.info.size, "devnode": card.info.devnode},
            "last_job": ({"id": last["id"], "status": last["status"], "finished_at": last["finished_at"],
                          "started_at": last["started_at"]} if last else None),
            "sony_db": {"present": bool(card.sony_db_present),
                        "last_backup_at": sdb_list[0]["created_at"] if sdb_list else None,
                        "auto_backup": True},
            "notes": [],
        }
        payload: dict[str, Any] = {}
        allowed, blocked = True, None

        if action in ("format", "delete_originals"):
            bs = await self._compute_backup(card, with_files=(action == "delete_originals"))
            resp["backup_status"] = {k: v for k, v in bs.items() if not k.startswith("_")}
        else:
            resp["backup_status"] = self.get_backup_status(card.id)

        if action == "format":
            fs = body.get("fs") or "auto"
            if fs not in ("auto", "exfat", "vfat", "fat32"):
                raise bad_request("fs 는 auto / exfat / fat32 중 하나여야 합니다.")
            fs = {"fat32": "vfat"}.get(fs, fs)
            if fs == "auto":
                fs = cardtools.auto_fs(card.info.disk_size or card.info.size)
            label = cardtools.normalize_label(body.get("label") or card.info.label, fs)
            payload = {"fs": fs, "label": label}
            resp["format"] = {"fs": fs, "label": label}
            missing = resp["backup_status"]["missing"]
            if missing and self.settings["format_requires_backup"]:
                allowed, blocked = False, "unbacked_files"
            elif missing:
                resp["notes"].append(f"Drive에 없는 파일 {missing}개가 함께 지워집니다.")
            ign = resp["backup_status"].get("ignored") or 0
            if ign:
                resp["notes"].append(f"백업 확인에서 무시하도록 정한 파일 {ign}개도 함께 지워집니다.")
            resp["notes"].append(cardtools.NOTE_FORMAT)
            if card.sony_db_present:
                resp["notes"].append("포맷 전에 소니 DB를 자동으로 백업합니다.")

        elif action == "delete_media":
            # 갤러리에서 고른 파일 지우기: 백업 여부와 상관없이 지운다 (안 올린 파일은 알린다)
            rels = body.get("files")
            if not isinstance(rels, list) or not rels or not all(isinstance(r, str) for r in rels):
                raise bad_request("files 는 경로 목록이어야 합니다.")
            lineage_ids = self.db.lineage(card.id)
            files, not_uploaded = [], 0
            for rel in dict.fromkeys(rels):
                try:
                    path = gallery.safe_path(card.mountpoint, rel)
                except gallery.GalleryError as e:
                    raise self._gallery_error(e)
                kind = media.classify(rel, self.profiles)
                if kind == media.SYSTEM:
                    raise bad_request(f"카메라 시스템 파일은 지울 수 없습니다: {rel}")
                st = os.stat(path)
                files.append((rel, kind, st.st_size, st.st_mtime))
                if not self.db.upload_dests(lineage_ids, rel, st.st_size, st.st_mtime):
                    not_uploaded += 1
            payload = {"files": files}
            resp["backup_status"] = None        # 카드 전체 백업 현황은 여기서 헷갈리게 한다 (안 올린 파일은 아래에서 따로)
            resp["delete_count"] = len(files)
            resp["delete_bytes"] = sum(f[2] for f in files)
            resp["delete_not_uploaded"] = not_uploaded
            if not_uploaded:
                resp["notes"].append(f"이 중 {not_uploaded}개는 이 Pi로 Drive에 올린 기록이 없어요. 지우면 되돌릴 수 없습니다.")
            await self._sony_delete_notes(card, resp, files)

        elif action == "delete_originals":
            mt = body.get("media_types", ["photo", "video"])
            norm, err = config.validate_value("media_types", mt)
            if err:
                raise bad_request(f"media_types: {err}")
            files = [f for f in bs["_backed_files"] if type_bucket(f[1]) in norm and f[1] != "other"]
            payload = {"files": files, "media_types": norm}
            resp["delete_count"] = len(files)
            resp["delete_bytes"] = sum(f[2] for f in files)
            resp["media_types"] = norm
            missing = bs["missing"]
            if not files:
                allowed, blocked = False, "nothing_to_delete"
            if missing:
                resp["notes"].append(f"Drive 백업이 확인되지 않은 {missing}개는 지우지 않고 남깁니다.")
            await self._sony_delete_notes(card, resp, files)

        elif action == "sonydb_delete":
            inc_video = body.get("include_video_db")
            if inc_video is None:
                inc_video = self.settings["delete_video_db"]
            if not isinstance(inc_video, bool):
                raise bad_request("include_video_db 는 true/false 여야 합니다.")
            det = await asyncio.get_running_loop().run_in_executor(
                None, sonydb.detect, card.mountpoint, self.profiles)
            groups = [g for g, spec in self.profiles.groups.items()
                      if spec.get("delete") == "default" or (spec.get("delete") == "option" and inc_video)]
            groups = [g for g in groups if det["groups"].get(g, {}).get("present")]
            payload = {"groups": groups}
            resp["sony_db"]["groups"] = {k: {kk: vv for kk, vv in v.items() if kk != "files"}
                                         for k, v in det["groups"].items()}
            resp["delete_groups"] = groups
            if not groups:
                allowed, blocked = False, "nothing_to_delete"
            resp["notes"] += [sonydb.NOTE_DELETE, sonydb.NOTE_REPAIR]
            if inc_video:
                resp["notes"].append("영상 관리 파일도 지웁니다. 영상 파일 자체는 지우지 않습니다.")

        elif action == "sonydb_restore":
            bid = body.get("backup_id")
            rec = self.db.sonydb_get(bid) if isinstance(bid, str) else None
            if not rec:
                raise ApiError(404, "backup_not_found", "백업을 찾을 수 없습니다.")
            if not os.path.exists(rec["path"]):
                raise ApiError(410, "backup_missing", "백업 파일이 Pi에 없습니다.")
            same = rec["device_id"] in lineage
            payload = {"backup_id": bid}
            resp["backup"] = self._sdb_api(rec)
            resp["same_card"] = same
            if not same:
                resp["notes"].append("다른 카드에서 만든 백업입니다. 이 카드의 사진과 맞지 않을 수 있습니다.")
            resp["notes"].append("되돌리기 전에 현재 상태를 자동으로 백업합니다.")
            resp["notes"].append(sonydb.NOTE_REPAIR)

        pending = self.confirm.issue(action, card.id, self._fingerprint(card), payload)
        resp.update({"confirm_token": pending.token, "expires_in": self.confirm.ttl,
                     "allowed": allowed, "blocked_reason": blocked})
        if not allowed:
            # 허용되지 않으면 토큰은 쓸 수 없게 바로 버린다
            self.confirm.invalidate_device(card.id)
        return resp

    async def confirm_action(self, action: str, device_id: str, token: Any) -> dict:
        card = self._card(device_id)
        if self.op_lock.locked():
            raise device_busy()
        try:
            pending = self.confirm.consume(token, action, card.id, self._fingerprint(card))
        except ConfirmError as e:
            status = 410 if e.code == "token_expired" else 409
            raise ApiError(status, e.code, e.message)
        await self.op_lock.acquire()
        try:
            await self._ensure_mounted(card)
            self._guard(card, busy=False)
        except Exception:
            self.op_lock.release()
            raise
        self._set_state(TOOL_STATE[action], {"device_id": card.id, "action": action})
        self._spawn(self._run_tool(action, card, pending.payload))
        return {"started": True, "action": action, "device_id": card.id}

    async def sonydb_backup_now(self, device_id: str) -> dict:
        card = self._card(device_id)
        if self.op_lock.locked():
            raise device_busy()
        async with self.op_lock:
            try:
                await self._ensure_mounted(card)
                self._set_state("sonydb_backup", {"device_id": card.id, "action": "sonydb_backup"})
                rec = await self._sony_backup(card, "manual")
                return self._sdb_api(rec)
            finally:
                self.current = None
                self._set_state(self._idle_state())

    async def _run_tool(self, action: str, card: Card, payload: dict) -> None:
        """op_lock 을 이미 잡은 상태로 호출된다."""
        result: dict = {}
        ok, err = True, None
        try:
            if action == "format":
                result = await self._do_format(card, payload)
            elif action == "delete_originals":
                result = await self._do_delete_originals(card, payload)
            elif action == "delete_media":
                result = await self._do_delete_originals(card, payload, act="delete_media")
                planned = self._planned_job(card.id)       # 세워 둔 업로드 계획은 지운 파일을 담고 있다
                if planned:
                    self.db.delete_job(planned["id"])
            elif action == "sonydb_delete":
                result = await self._do_sonydb_delete(card, payload)
            elif action == "sonydb_restore":
                result = await self._do_sonydb_restore(card, payload)
        except ApiError as e:
            ok, err = False, {"code": e.code, "message": e.message}
        except Exception as e:
            log.exception("카드 도구 %s 실패", action)
            ok, err = False, {"code": "tool_failed", "message": f"작업에 실패했습니다: {e}"}
        finally:
            self.op_lock.release()
            self.current = None
        self.bus.emit("card_tool_finished", {"action": action, "device_id": card.id, "ok": ok,
                                             "result": result, "error": err})
        if ok:
            self._set_state("idle" if not self.cards else self._idle_state())
        else:
            self._emit_error(err["code"], err["message"], device_id=card.id, action=action)
            self._set_state("error")

    def _tool_progress(self, action: str, card: Card, phase: str, message: str, **kw) -> None:
        self.bus.emit("card_tool_progress", {"action": action, "device_id": card.id, "phase": phase,
                                             "message": message, **kw})

    async def _sony_backup(self, card: Card, reason: str) -> dict:
        loop = asyncio.get_running_loop()
        rec = await loop.run_in_executor(None, sonydb.make_backup, card.mountpoint, self.profiles,
                                         self.sonydb_dir, card.id, card.info.label, reason)
        self.db.sonydb_add(rec)
        log.info("소니 DB 백업: %s (%s)", rec["path"], reason)
        if self.settings["sonydb_backup_to_drive"]:
            s = self.settings
            from .planner import _safe_label
            # drive_path 는 Drive 최상위 기준 전체 경로
            base = s["sonydb_backup_drive_dir"] or f"{s['drive_root']}/_sonydb_backup"
            rel = f"{base}/{_safe_label(card.info.label)}_{card.id}/{Path(rec['path']).name}"
            try:
                await self.rclone.copyto(rec["path"], self.rclone.remote_path(s["drive_remote"], rel))
                self.db.sonydb_update(rec["id"], drive_path=rel)
                rec["drive_path"] = rel
            except RcloneError as e:
                self._drive_error(e)
                log.warning("소니 DB 백업을 Drive에 올리지 못했습니다 (Pi에는 보관됨): %s", e.message)
        self._prune_sony_backups(card.id)
        return rec

    def _prune_sony_backups(self, device_id: str) -> None:
        keep = self.settings["sonydb_backup_keep"]
        for rec in self.db.sonydb_list([device_id])[keep:]:
            with contextlib.suppress(OSError):
                os.remove(rec["path"])
            self.db.sonydb_delete(rec["id"])

    async def _do_format(self, card: Card, p: dict) -> dict:
        act = "format"
        old_id = card.id
        if card.sony_db_present:
            self._tool_progress(act, card, "sonydb_backup", "소니 DB 백업 중")
            await self._sony_backup(card, "before_format")
        self._tool_progress(act, card, "unmount", "언마운트 중")
        self.suppressed_disks.add(card.info.disk)
        try:
            await self.mounter.umount(card.info)
            card.mounted = False
            self._tool_progress(act, card, "formatting", f"{p['fs']} 로 포맷 중")
            try:
                new_id = await cardtools.format_card(card.info, p["fs"], p["label"])
            except cardtools.FormatError as e:
                log.error("포맷 실패: %s\n%s", e.message, e.detail)
                raise ApiError(500, "format_failed", e.message)
        finally:
            self.suppressed_disks.discard(card.info.disk)
        if new_id:
            self.db.add_lineage(old_id, new_id)
        # 이전 카드는 사라진 것으로 처리하고, 새 파일시스템을 다시 감지한다
        card.removed = True
        self.cards.pop(old_id, None)
        self.bus.emit("device_removed", {"id": old_id, "devnode": card.info.devnode, "reason": "formatted"})
        if self.detector is not None:
            self.detector.rescan()
        return {"old_device_id": old_id, "new_device_id": new_id or None, "fs": p["fs"],
                "label": p["label"], "notes": [cardtools.NOTE_FORMAT]}

    async def _sony_delete_notes(self, card: Card, resp: dict, files: list) -> None:
        mode = self.settings["sony_db_after_delete"]
        if mode == "update" and card.sony_db_present and files:
            todo, reason = await asyncio.get_running_loop().run_in_executor(
                None, sonydb.plan_update, card.mountpoint, [f[0] for f in files])
            if reason:
                resp["notes"].append(f"소니 DB는 고칠 수 없어서 그대로 둡니다 ({reason}).")
                resp["notes"].append(sonydb.NOTE_REPAIR)
            elif todo:
                resp["notes"].append(f"소니 DB를 백업하고, 지울 파일의 항목 {len(todo)}개를 DB에서 뺍니다 "
                                     "(이미 없는 파일의 항목도 함께). 카메라 재생 화면에 '?'로 남지 않아요.")
        elif mode == "delete":
            resp["notes"].append("삭제 후 소니 DB를 백업하고 지워서 카메라가 새로 만들게 합니다.")
        else:
            resp["notes"].append(sonydb.NOTE_REPAIR)

    async def _do_delete_originals(self, card: Card, p: dict, act: str = "delete_originals") -> dict:
        loop = asyncio.get_running_loop()
        files = [tuple(f) for f in p["files"]]
        self._tool_progress(act, card, "deleting", f"{len(files)}개 파일 삭제 중", total=len(files))
        sony = None
        idb = None
        mode = self.settings["sony_db_after_delete"]
        async with self.mounter.rw(card.info) as root:
            if mode == "update" and card.sony_db_present:
                # DB 와 카드가 어긋나지 않게: 실제로 지울 파일만 DB 에서 빼고, 그 파일만 지운다
                files = await loop.run_in_executor(None, cardtools.unchanged, root, files)
                self._tool_progress(act, card, "sonydb", "소니 DB 백업 후 고치는 중")
                await self._sony_backup(card, "before_delete_originals")
                idb = await loop.run_in_executor(None, sonydb.update_for_delete, root, [f[0] for f in files])
                if idb["reason"]:
                    log.warning("소니 DB는 그대로 둠: %s", idb["reason"])
                self._tool_progress(act, card, "deleting", f"{len(files)}개 파일 삭제 중", total=len(files))
            res = await loop.run_in_executor(None, cardtools.delete_originals, root, files)
            if mode == "delete" and card.sony_db_present:
                self._tool_progress(act, card, "sonydb", "소니 DB 백업 후 정리 중")
                await self._sony_backup(card, "after_delete_originals")
                groups = [g for g, spec in self.profiles.groups.items()
                          if spec.get("delete") == "default"
                          or (spec.get("delete") == "option" and self.settings["delete_video_db"])]
                sony = await loop.run_in_executor(None, sonydb.delete_groups, root, self.profiles, groups)
        self._mark_backup_stale(card.id)
        card.sony_db_present = await loop.run_in_executor(None, self._quick_sony_present, card.mountpoint)
        if sony:
            notes = [sonydb.NOTE_DELETE]
        elif idb and idb["updated"] and not res["failed_count"]:
            notes = [sonydb.NOTE_UPDATED]
        elif idb and idb["reason"]:
            notes = [f"소니 DB는 고칠 수 없어서 그대로 뒀어요 ({idb['reason']}).", sonydb.NOTE_REPAIR]
        else:
            notes = [sonydb.NOTE_REPAIR]
        log.info("원본 삭제: %d개, %d 바이트", res["deleted"], res["freed_bytes"])
        return {**res, "sony_db": ({"deleted": len(sony["deleted"])} if sony else None),
                "sony_db_updated": idb["updated"] if idb else 0, "notes": notes}

    async def _do_sonydb_delete(self, card: Card, p: dict) -> dict:
        act = "sonydb_delete"
        loop = asyncio.get_running_loop()
        self._tool_progress(act, card, "backup", "삭제 전 백업 중")
        rec = await self._sony_backup(card, "before_delete")
        self._tool_progress(act, card, "deleting", "소니 DB 삭제 중")
        async with self.mounter.rw(card.info) as root:
            res = await loop.run_in_executor(None, sonydb.delete_groups, root, self.profiles, p["groups"])
        card.sony_db_present = await loop.run_in_executor(None, self._quick_sony_present, card.mountpoint)
        return {"deleted": len(res["deleted"]), "skipped": res["skipped"][:50], "backup_id": rec["id"],
                "groups": p["groups"], "notes": [sonydb.NOTE_DELETE, sonydb.NOTE_REPAIR]}

    async def _do_sonydb_restore(self, card: Card, p: dict) -> dict:
        act = "sonydb_restore"
        loop = asyncio.get_running_loop()
        target = self.db.sonydb_get(p["backup_id"])
        if not target or not os.path.exists(target["path"]):
            raise ApiError(410, "backup_missing", "백업 파일이 Pi에 없습니다.")
        self._tool_progress(act, card, "backup", "현재 상태 백업 중")
        rec = await self._sony_backup(card, "before_restore")
        self._tool_progress(act, card, "restoring", "되돌리는 중")
        async with self.mounter.rw(card.info) as root:
            res = await loop.run_in_executor(None, sonydb.restore, root, self.profiles, target["path"],
                                             self.profiles.restore_groups)
        card.sony_db_present = await loop.run_in_executor(None, self._quick_sony_present, card.mountpoint)
        return {"written": len(res["written"]), "groups": res["groups"], "backup_before_restore": rec["id"],
                "notes": [sonydb.NOTE_REPAIR]}

    # ------------------------------------------------------------------ EXIF 보정 (업로드 때 적용)
    def _edit_getter(self, card: Card):
        rows = self.db.exif_edits(self.db.lineage(card.id))

        def get(rel, size, mtime):
            r = rows.get(rel)
            return (r["edit"] or None) if self.db.exif_edit_valid(r, size, mtime) else None
        return get

    async def exif_edits_list(self, device_id: str) -> dict:
        card = self._card(device_id)
        root = await self._mounted_root(card)
        rows = self.db.exif_edits(self.db.lineage(card.id))
        items = []
        for rel, r in sorted(rows.items()):
            if not r["edit"]:
                continue
            try:
                st = os.stat(gallery.safe_path(root, rel))
            except (gallery.GalleryError, OSError):
                continue
            if self.db.exif_edit_valid(r, st.st_size, st.st_mtime):
                items.append({"path": rel, "edit": r["edit"], "uploaded": bool(r["result_md5"])})
        return {"device_id": card.id, "items": items}

    async def exif_edits_set(self, device_id: str, body: dict) -> dict:
        """POST /devices/{id}/exif-edits {files, exif} — exif 가 비면 보정을 지운다. 사진만."""
        from . import exifedit
        card = self._card(device_id)
        files = body.get("files")
        if not isinstance(files, list) or not files or not all(isinstance(f, str) for f in files):
            raise bad_request("files 는 경로 목록이어야 합니다.")
        try:
            edit = exifedit.normalize(body.get("exif"))
        except gallery.GalleryError as e:
            raise self._gallery_error(e)
        if edit and not gallery.exiftool_binary():
            raise self._gallery_error(gallery.GalleryError("exiftool_missing", "Pi에 exiftool이 없습니다."))
        if self.db.one("SELECT 1 FROM jobs WHERE device_id=? AND status IN ('queued','running')", (card.id,)):
            raise ApiError(409, "device_busy", "업로드 중에는 보정을 바꿀 수 없습니다.")
        root = await self._mounted_root(card)
        lineage = self.db.lineage(card.id)
        targets = []
        for rel in dict.fromkeys(files):
            try:
                path = gallery.safe_path(root, rel)
            except gallery.GalleryError as e:
                raise self._gallery_error(e)
            if media.classify(rel, self.profiles) != media.PHOTO:
                raise bad_request(f"사진만 보정할 수 있습니다: {rel}")
            st = os.stat(path)
            targets.append((rel, st.st_size, st.st_mtime))
        for rel, size, mtime in targets:
            self.db.exif_edit_put([card.id, *[x for x in lineage if x != card.id]], rel, size, mtime, edit)
        # 계획(폴더 날짜)과 백업 상태가 바뀌므로: 세워 둔 계획은 버리고(시작할 때 새로) 백업 상태는 다시 확인 필요로
        planned = self._planned_job(card.id)
        if planned and not self.op_lock.locked():
            self.db.delete_job(planned["id"])
            self._set_state(self._idle_state())
        self._mark_backup_stale(card.id)
        self.bus.emit("exif_edits_changed", {"device_id": card.id, "files": len(targets)})
        return {"device_id": card.id, "files": len(targets), "edit": edit}

    async def _remove_replaced(self, card: Card, job_id: str, settings: dict) -> None:
        """보정해서 다른 폴더(고친 날짜)로 올린 파일: 예전 폴더에 남은 보정 전 사본을 지운다.
        Drive 파일이 이 카드 파일의 원본이나 예전 보정 결과와 같을 때만 (다른 파일은 건드리지 않음)."""
        lineage = self.db.lineage(card.id)
        rows = self.db.exif_edits(lineage)
        if not rows:
            return
        remote = settings["drive_remote"]
        listings: dict[str, dict] = {}
        for f in self.db.iter_job_files(job_id, ("done", "exists")):
            r = rows.get(f["src_rel"])
            if f["kind"] == planner.PREVIEW or not self.db.exif_edit_valid(r, f["size"], f["mtime"]):
                continue
            new = f"{f['dest_dir']}/{f['dest_name']}" if f["dest_dir"] else f["dest_name"]
            known = set(r["history"]) | {m for m in [self.db.md5_get(lineage, f["src_rel"], f["size"], f["mtime"])] if m}
            if not r["edit"] and r["result_md5"]:
                known.add(r["result_md5"])
            for old in self.db.upload_dests(lineage, f["src_rel"], f["size"], f["mtime"]):
                if old == new:
                    continue
                d, _, n = old.rpartition("/")
                if d not in listings:
                    items = await self.rclone.lsjson(self.rclone.remote_path(remote, d), hashes=True)
                    listings[d] = {it["Name"]: (it.get("md5") or "").lower() for it in items}
                md5 = listings[d].get(n)
                if md5 and md5 in known:
                    await self.rclone.deletefile(self.rclone.remote_path(remote, old))
                    log.info("보정 전 사본 정리: %s → %s", old, new)
                if md5 is None or md5 in known:
                    self.db.delete_upload(lineage, f["src_rel"], old)

    # ------------------------------------------------------------------ 갤러리 / 셀렉
    _thumb_sem: asyncio.Semaphore | None = None

    async def _mounted_root(self, card: Card) -> str:
        """읽기용 마운트 경로. 마운트가 안 돼 있으면 잠금을 잡고 마운트한다 (다른 작업 중이면 409)."""
        if card.mounted and card.mountpoint:
            return card.mountpoint
        if self.op_lock.locked():
            raise device_busy()
        async with self.op_lock:
            return await self._ensure_mounted(card)

    @staticmethod
    def _gallery_error(e: gallery.GalleryError) -> ApiError:
        status = {"bad_path": 400, "bad_edit": 400, "not_found": 404, "exiftool_missing": 501}.get(e.code, 500)
        return ApiError(status, e.code, e.message)

    async def gallery_list(self, device_id: str) -> dict:
        card = self._card(device_id)
        root = await self._mounted_root(card)
        loop = asyncio.get_running_loop()
        items = await loop.run_in_executor(None, gallery.list_media, root, self.profiles)
        # 촬영 시각 (계획 때 읽어 둔 EXIF, 보정 반영). 날짜별 묶음에 쓴다. 아직 모르면 없음 → 앱은 파일 시각으로
        from .exifedit import adjust_datetime
        edit_get = self._edit_getter(card)
        for it in items:
            if it["kind"] != media.PHOTO:
                continue
            m = self.db.meta_get(card.id, it["path"], it["size"], it["mtime"])
            dt = datetime.fromisoformat(m[0]) if m and m[0] else None
            e = edit_get(it["path"], it["size"], it["mtime"])
            dt = adjust_datetime(dt, e) if e else dt
            if dt:
                it["taken"] = dt.replace(tzinfo=None).isoformat(timespec="seconds")
        return {"device_id": card.id, "total": len(items), "items": items}

    async def gallery_thumb(self, device_id: str, rel: str, size: int, gone=None) -> bytes | None:
        card = self._card(device_id)
        root = await self._mounted_root(card)
        if self._thumb_sem is None:
            self._thumb_sem = asyncio.Semaphore(3)     # Pi 3B+ (4코어): 업로드용으로 하나는 남긴다
        loop = asyncio.get_running_loop()
        async with self._thumb_sem:
            if gone and gone():
                return None
            try:
                return await loop.run_in_executor(None, gallery.thumb, paths.var_dir() / "thumbs",
                                                  card.id, root, rel, size)
            except gallery.GalleryError as e:
                raise self._gallery_error(e)

    async def gallery_file(self, device_id: str, rel: str) -> str:
        """원본 파일 경로 (스트리밍용). 카드는 읽기만 한다."""
        card = self._card(device_id)
        root = await self._mounted_root(card)
        try:
            return gallery.safe_path(root, rel)
        except gallery.GalleryError as e:
            raise self._gallery_error(e)

    async def gallery_exif(self, device_id: str, rel: str) -> dict:
        card = self._card(device_id)
        root = await self._mounted_root(card)
        try:
            return await gallery.read_exif(gallery.safe_path(root, rel))
        except gallery.GalleryError as e:
            raise self._gallery_error(e)

    def select_dir(self, s: dict, folder: str | None) -> str:
        base = (s.get("select_drive_dir") or f"{s['drive_root']}/Select").strip("/")
        if folder:
            folder = folder.strip().strip("/")
            if (len(folder) > 120 or any(c in folder for c in '\\:*?"<>|\r\n\x00')
                    or any(p in ("", ".", "..") for p in folder.split("/"))):
                raise bad_request("폴더 이름이 올바르지 않습니다.")
            base = f"{base}/{folder}"
        return base

    async def select_export(self, device_id: str, body: dict) -> dict:
        """선택한 파일을 셀렉 폴더로. Drive 에 이미 있으면 Drive 안에서 복사, 없거나 EXIF 를 고치면 카드에서 올린다."""
        card = self._card(device_id)
        files = body.get("files")
        if not isinstance(files, list) or not files or not all(isinstance(f, str) for f in files):
            raise bad_request("files 는 경로 목록이어야 합니다.")
        if len(files) > 2000:
            raise bad_request("한 번에 2000개까지 보낼 수 있습니다.")
        files = list(dict.fromkeys(files))
        try:
            edit = gallery.edit_args(body.get("exif"))
        except gallery.GalleryError as e:
            raise self._gallery_error(e)
        if edit and not gallery.exiftool_binary():
            raise self._gallery_error(gallery.GalleryError("exiftool_missing", "Pi에 exiftool이 없습니다."))
        s = self.settings.snapshot()
        folder = body.get("folder") if s.get("select_ask_folder") else None
        if folder is not None and not isinstance(folder, str):
            raise bad_request("folder 는 문자열이어야 합니다.")
        dest_dir = self.select_dir(s, folder)
        if self.op_lock.locked():
            raise device_busy()
        await self.op_lock.acquire()
        try:
            root = await self._ensure_mounted(card)
            for f in files:
                gallery.safe_path(root, f)
        except gallery.GalleryError as e:
            self.op_lock.release()
            raise self._gallery_error(e)
        except Exception:
            self.op_lock.release()
            raise
        self._set_state("exporting", {"device_id": card.id})
        self._spawn(self._run_select(card, root, files, edit, dest_dir, s))
        return {"started": True, "device_id": card.id, "dest": dest_dir, "files": len(files)}

    async def _run_select(self, card: Card, root: str, files: list[str], edit: list[str],
                          dest_dir: str, s: dict) -> None:
        """op_lock 을 잡은 상태로 호출된다."""
        remote = s["drive_remote"]
        lineage = self.db.lineage(card.id)
        loop = asyncio.get_running_loop()
        tmp_dir = paths.var_dir() / "select-tmp"
        counts = {"copied": 0, "uploaded": 0, "exists": 0, "failed": 0}
        errors: list[dict] = []
        ok = True
        try:
            try:
                existing = {it["Name"]: (int(it.get("Size", -1)), it.get("md5"))
                            for it in await self.rclone.lsjson(self.rclone.remote_path(remote, dest_dir))}
                self._drive_ok()
            except RcloneError as e:
                self._drive_error(e)
                raise
            taken = set(existing)
            for i, rel in enumerate(files):
                if card.removed:
                    raise asyncio.CancelledError()
                name = rel.rsplit("/", 1)[-1]
                self.bus.emit("select_progress", {"device_id": card.id, "done": i, "total": len(files),
                                                  "current": name})
                path = media_path = gallery.safe_path(root, rel)
                st = os.stat(media_path)
                try:
                    # 같은 이름이 이미 있으면: 수정 없는 같은 파일이면 건너뛰고, 아니면 _1, _2 …
                    target = name
                    if name in existing and not edit:
                        size, md5 = existing[name]
                        if size == st.st_size and md5:
                            card_md5 = self.db.md5_get(lineage, rel, st.st_size, st.st_mtime)
                            if card_md5 is None:
                                card_md5 = await loop.run_in_executor(None, backup_status.md5_file, media_path, None)
                                self.db.md5_put(card.id, rel, st.st_size, st.st_mtime, card_md5)
                            if card_md5 and card_md5.lower() == md5.lower():
                                counts["exists"] += 1
                                continue
                    n = 0
                    while target in taken:
                        n += 1
                        target = planner.numbered_name(name, n)
                    taken.add(target)
                    dst = self.rclone.remote_path(remote, dest_dir, target)

                    if edit:
                        tmp_dir.mkdir(parents=True, exist_ok=True)
                        tmp = tmp_dir / f"{card.id}-{i}-{name}"
                        await loop.run_in_executor(None, shutil.copy2, media_path, tmp)
                        try:
                            await gallery.apply_edit(str(tmp), edit)
                            await self.rclone.copyto(str(tmp), dst)
                        finally:
                            with contextlib.suppress(OSError):
                                tmp.unlink()
                        counts["uploaded"] += 1
                        continue

                    # Drive 에 이미 올라간 원본이 있으면 Drive 안에서 복사 (Pi 업로드 대역을 쓰지 않음)
                    copied = False
                    for src in self.db.upload_dests(lineage, rel, st.st_size, st.st_mtime):
                        try:
                            await self.rclone.copyto(self.rclone.remote_path(remote, src), dst)
                            copied = True
                            break
                        except RcloneError as e:
                            log.info("Drive 안 복사 실패, 다른 경로/카드에서 올림: %s", e.message)
                    if copied:
                        counts["copied"] += 1
                    else:
                        await self.rclone.copyto(path, dst)
                        counts["uploaded"] += 1
                except (RcloneError, gallery.GalleryError, OSError) as e:
                    counts["failed"] += 1
                    msg = getattr(e, "message", None) or str(e)
                    errors.append({"path": rel, "message": msg})
                    log.warning("셀렉 실패 %s: %s", rel, msg)
        except asyncio.CancelledError:
            ok = False
            errors.append({"path": "", "message": "카드가 빠져서 멈췄습니다."})
        except RcloneError as e:
            ok = False
            errors.append({"path": "", "message": e.message})
        except Exception as e:
            ok = False
            log.exception("셀렉 내보내기 실패")
            errors.append({"path": "", "message": f"실패했습니다: {e}"})
        finally:
            self.op_lock.release()
            self.current = None
            self._set_state("idle" if not self.cards else self._idle_state())
        self.bus.emit("select_finished", {"device_id": card.id, "ok": ok and counts["failed"] == 0,
                                          "dest": dest_dir, "total": len(files), **counts,
                                          "errors": errors[:20]})
        gallery.prune_thumbs(paths.var_dir() / "thumbs")

    # ------------------------------------------------------------------ 조회 API 용
    def _card(self, device_id: str) -> Card:
        card = self.cards.get(device_id)
        if not card or card.removed:
            raise device_not_found()
        return card

    def device_api(self, card: Card) -> dict:
        d = card.info.to_api()
        usage = None
        if card.mounted and card.mountpoint:
            with contextlib.suppress(OSError):
                u = shutil.disk_usage(card.mountpoint)
                usage = {"total": u.total, "used": u.used, "free": u.free}
        bs = self.db.backup_status_get(card.id)
        planned = self._planned_job(card.id)
        last = self.db.latest_job(self.db.lineage(card.id), FINISHED)
        d.update({
            "mounted": card.mounted, "ejected": card.ejected, "mount_error": card.mount_error,
            "usage": usage, "cameras": card.cameras, "sony_db_present": card.sony_db_present,
            # 홈·대시보드가 쓰는 요약. 예전 결과에 없는 키는 아예 빼서 앱의 기본값을 쓰게 한다
            "backup_status": ({k: bs[k] for k in ("total", "total_bytes", "backed_up", "missing", "missing_bytes",
                                                  "missing_by_type", "missing_excluded", "missing_excluded_bytes",
                                                  "ignored", "checked_at", "stale") if k in bs} if bs else None),
            "planned_job_id": planned["id"] if planned else None,
            # 계획대로라면 올릴 파일 수. 0 이면 "시작 대기"가 아니라 백업이 끝난 것으로 보여 준다
            "planned_upload_files": ((planned.get("summary") or {}).get("upload_files")
                                     if planned and (planned.get("summary") or {}).get("drive_checked") else None),
            "last_job": ({"id": last["id"], "status": last["status"], "finished_at": last["finished_at"]}
                         if last else None),
            "inserted_at": card.inserted_at,
        })
        if bs and bs.get("checked_at", 0) < card.inserted_at and d["backup_status"]:
            d["backup_status"]["stale"] = True
        return d

    def list_devices(self) -> list[dict]:
        return [self.device_api(c) for c in self.cards.values() if not c.removed]

    def status_brief(self) -> dict:
        return {"state": self.state, "current": self.current}

    def status(self) -> dict:
        return {"state": self.state, "current": self.current, "progress": self.progress,
                "devices": self.list_devices(), "drive_issue": self.drive_issue,
                "last_error": self.last_error, "queue": self.queue.qsize()}

    def job_api(self, job: dict) -> dict:
        p = self.uploader.make_progress(job["id"])
        counts: dict[str, int] = {}
        for kind, by_status in self.db.job_counts(job["id"]).items():
            for status, (n, _) in by_status.items():
                counts[status] = counts.get(status, 0) + n
        dur = None
        if job.get("started_at"):
            dur = round((job.get("finished_at") or time.time()) - job["started_at"], 1)
        return {
            "id": job["id"], "device_id": job["device_id"], "card_label": job["card_label"],
            "status": job["status"], "created_at": job["created_at"], "started_at": job["started_at"],
            "finished_at": job["finished_at"], "duration_sec": dur, "overrides": job["overrides"],
            "retry_of": job["retry_of"], "error": ({"code": job["error_code"], "message": job["error_message"]}
                                                  if job["error_code"] else None),
            "files_total": p.files_total, "files_done": p.files_done, "bytes_total": p.bytes_total,
            "bytes_done": p.bytes_done, "counts": counts, "by_type": p.by_type,
            "summary": job["summary"], "attempts": job["attempts"],
        }

    def _sdb_api(self, rec: dict) -> dict:
        return {"id": rec["id"], "device_id": rec["device_id"], "label": rec["label"],
                "created_at": rec["created_at"], "size": rec["size"], "groups": rec["groups"],
                "reason": rec["reason"], "drive_path": rec["drive_path"],
                "available": os.path.exists(rec["path"])}

    def sonydb_info(self, device_id: str) -> dict:
        card = self._card(device_id)
        det = sonydb.detect(card.mountpoint, self.profiles) if card.mounted else None
        return {"device_id": card.id, "mounted": card.mounted, "detection": det,
                "backups": [self._sdb_api(r) for r in self.db.sonydb_list(self.db.lineage(card.id))],
                "notes": [sonydb.NOTE_REPAIR]}

    def sonydb_backups(self, device_id: str | None) -> dict:
        if device_id:
            lineage = self.db.lineage(device_id)
            mine = [self._sdb_api(r) for r in self.db.sonydb_list(lineage)]
            others = [self._sdb_api(r) for r in self.db.sonydb_list() if r["device_id"] not in lineage]
            return {"device_id": device_id, "lineage": lineage, "backups": mine, "other_cards": others}
        return {"backups": [self._sdb_api(r) for r in self.db.sonydb_list()]}
