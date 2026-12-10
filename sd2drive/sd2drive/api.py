"""aiohttp HTTP API + SSE (명세 §9). 문서: docs/API.md — 엔드포인트를 바꾸면 반드시 같이 고칠 것."""

from __future__ import annotations

import asyncio
import configparser
import hmac
import json
import logging
import os
import socket
import tempfile
from typing import Any

from aiohttp import web

from . import NAME, __version__, config, paths, system
from .errors import ApiError, bad_request
from .events import EventBus, RingLogHandler
from .jobs import JobManager
from .rclone import Rclone, RcloneError

log = logging.getLogger(__name__)

PREFIX = "/api/v1"
SSE_HEARTBEAT_SEC = 15


def _json(data: Any, status: int = 200) -> web.Response:
    return web.json_response(data, status=status,
                             dumps=lambda d: json.dumps(d, ensure_ascii=False, default=str))


async def _body(request: web.Request, required: bool = False) -> dict:
    if not request.can_read_body:
        if required:
            raise bad_request("JSON 본문이 필요합니다.")
        return {}
    try:
        data = await request.json()
    except (ValueError, UnicodeDecodeError):
        raise bad_request("JSON 형식이 올바르지 않습니다.")
    if data is None:
        return {}
    if not isinstance(data, dict):
        raise bad_request("JSON 객체여야 합니다.")
    return data


def _int_q(request: web.Request, name: str, default: int, lo: int, hi: int) -> int:
    raw = request.query.get(name)
    if raw is None or raw == "":
        return default
    try:
        v = int(raw)
    except ValueError:
        raise bad_request(f"{name} 는 정수여야 합니다.")
    return max(lo, min(hi, v))


@web.middleware
async def error_middleware(request: web.Request, handler):
    try:
        return await handler(request)
    except ApiError as e:
        return _json(e.to_json(), e.status)
    except config.SettingsError as e:
        return _json({"error": {"code": "invalid_settings", "message": "설정 값이 올바르지 않습니다.",
                                "fields": e.errors}}, 400)
    except web.HTTPException as e:
        if e.status >= 400:
            msg = {404: "없는 경로입니다.", 405: "허용되지 않는 메서드입니다."}.get(e.status, e.reason)
            return _json({"error": {"code": f"http_{e.status}", "message": msg}}, e.status)
        raise
    except asyncio.CancelledError:
        raise
    except Exception:
        log.exception("API 처리 중 오류: %s %s", request.method, request.path)
        return _json({"error": {"code": "internal", "message": "서버 내부 오류가 발생했습니다."}}, 500)


def auth_middleware(tokens: config.TokenSource):
    @web.middleware
    async def mw(request: web.Request, handler):
        if request.path in (f"{PREFIX}/health", "/health") or not request.path.startswith(PREFIX):
            return await handler(request)
        expected = tokens.get()
        header = request.headers.get("Authorization", "")
        given = header[7:].strip() if header.lower().startswith("bearer ") else ""
        if not expected or not given or not hmac.compare_digest(given.encode(), expected.encode()):
            return _json({"error": {"code": "unauthorized", "message": "토큰이 올바르지 않습니다. 다시 페어링하세요."}}, 401)
        return await handler(request)
    return mw


# 바뀌면 이미 계산한 백업 상태가 맞지 않게 되는 설정
BACKUP_KEYS = {"backup_ignore_globs", "drive_root", "drive_remote", "epc_pattern", "epc_unknown_dir", "raw_preview_drive_dir"}

class Api:
    def __init__(self, manager: JobManager, settings: config.Settings, bus: EventBus,
                 rclone: Rclone, logs: RingLogHandler, tokens: config.TokenSource):
        self.m = manager
        self.settings = settings
        self.bus = bus
        self.rclone = rclone
        self.logs = logs
        self.tokens = tokens
        self.rclone_version: str | None = None

    def app(self) -> web.Application:
        app = web.Application(middlewares=[error_middleware, auth_middleware(self.tokens)],
                              client_max_size=1 << 20)
        r = app.router
        P = PREFIX
        r.add_get(f"{P}/health", self.health)
        r.add_get(f"{P}/status", self.status)
        r.add_get(f"{P}/events", self.events)

        r.add_get(f"{P}/devices", self.devices)
        r.add_post(f"{P}/devices/{{id}}/plan", self.plan_post)
        r.add_get(f"{P}/devices/{{id}}/plan", self.plan_get)
        r.add_get(f"{P}/devices/{{id}}/backup-status", self.bs_get)
        r.add_post(f"{P}/devices/{{id}}/backup-status/refresh", self.bs_refresh)
        r.add_post(f"{P}/devices/{{id}}/eject", self.eject)
        r.add_get(f"{P}/devices/{{id}}/media", self.media_list)
        r.add_get(f"{P}/devices/{{id}}/media/thumb", self.media_thumb)
        r.add_get(f"{P}/devices/{{id}}/media/exif", self.media_exif)
        r.add_get(f"{P}/devices/{{id}}/exif-edits", self.exif_edits_get)
        r.add_post(f"{P}/devices/{{id}}/exif-edits", self.exif_edits_post)
        r.add_post(f"{P}/devices/{{id}}/media/delete/prepare", self.prep("delete_media"))
        r.add_post(f"{P}/devices/{{id}}/media/delete", self.conf("delete_media"))
        r.add_get(f"{P}/devices/{{id}}/media/file", self.media_file)
        r.add_post(f"{P}/devices/{{id}}/select-export", self.select_export)

        r.add_post(f"{P}/jobs", self.jobs_post)
        r.add_get(f"{P}/jobs", self.jobs_list)
        r.add_get(f"{P}/jobs/{{id}}", self.job_get)
        r.add_get(f"{P}/jobs/{{id}}/files", self.job_files)
        r.add_post(f"{P}/jobs/{{id}}/cancel", self.job_cancel)
        r.add_post(f"{P}/jobs/{{id}}/retry", self.job_retry)

        r.add_get(f"{P}/devices/{{id}}/sony-db", self.sdb_get)
        r.add_post(f"{P}/devices/{{id}}/sony-db/backup", self.sdb_backup)
        r.add_post(f"{P}/devices/{{id}}/sony-db/delete/prepare", self.prep("sonydb_delete"))
        r.add_post(f"{P}/devices/{{id}}/sony-db/delete", self.conf("sonydb_delete"))
        r.add_post(f"{P}/devices/{{id}}/sony-db/restore/prepare", self.prep("sonydb_restore"))
        r.add_post(f"{P}/devices/{{id}}/sony-db/restore", self.conf("sonydb_restore"))
        r.add_get(f"{P}/sony-db/backups", self.sdb_backups)

        r.add_post(f"{P}/devices/{{id}}/format/prepare", self.prep("format"))
        r.add_post(f"{P}/devices/{{id}}/format", self.conf("format"))
        r.add_post(f"{P}/devices/{{id}}/delete-originals/prepare", self.prep("delete_originals"))
        r.add_post(f"{P}/devices/{{id}}/delete-originals", self.conf("delete_originals"))

        r.add_get(f"{P}/settings", self.settings_get)
        r.add_patch(f"{P}/settings", self.settings_patch)
        r.add_post(f"{P}/settings/reset", self.settings_reset)

        r.add_get(f"{P}/drive", self.drive_get)
        r.add_put(f"{P}/drive/token", self.drive_token)
        r.add_post(f"{P}/drive/test", self.drive_test)

        r.add_get(f"{P}/system", self.system_get)
        r.add_get(f"{P}/logs", self.logs_get)
        r.add_post(f"{P}/system/ack-error", self.ack_error)
        r.add_post(f"{P}/system/restart-service", self.sys_cmd(["systemctl", "restart", "sd2drive"]))
        r.add_post(f"{P}/system/reboot", self.sys_cmd(["systemctl", "reboot"]))
        r.add_post(f"{P}/system/shutdown", self.sys_cmd(["systemctl", "poweroff"]))
        return app

    # --- 상태 -------------------------------------------------------------
    async def health(self, request):
        return _json({"name": NAME, "version": __version__, "hostname": socket.gethostname()})

    async def status(self, request):
        return _json(self.m.status())

    async def events(self, request: web.Request):
        resp = web.StreamResponse(headers={
            "Content-Type": "text/event-stream; charset=utf-8", "Cache-Control": "no-cache",
            "X-Accel-Buffering": "no", "Connection": "keep-alive"})
        await resp.prepare(request)
        q = self.bus.subscribe()
        try:
            await resp.write(b"retry: 3000\n\n")
            # 접속 직후 현재 상태 한 번
            await self._sse(resp, 0, "state", self.m.status_brief())
            if self.m.progress:
                await self._sse(resp, 0, "progress", self.m.progress)
            while True:
                try:
                    eid, name, data = await asyncio.wait_for(q.get(), SSE_HEARTBEAT_SEC)
                except asyncio.TimeoutError:
                    await resp.write(b": ping\n\n")
                    continue
                await self._sse(resp, eid, name, data)
        except (ConnectionResetError, asyncio.CancelledError):
            pass
        finally:
            self.bus.unsubscribe(q)
        return resp

    @staticmethod
    async def _sse(resp, eid: int, name: str, data: Any) -> None:
        payload = json.dumps(data, ensure_ascii=False, default=str)
        msg = f"id: {eid}\nevent: {name}\ndata: {payload}\n\n" if eid else f"event: {name}\ndata: {payload}\n\n"
        await resp.write(msg.encode("utf-8"))

    # --- 디바이스 ----------------------------------------------------------
    async def devices(self, request):
        return _json({"devices": self.m.list_devices()})

    async def plan_post(self, request):
        body = await _body(request)
        return _json(await self.m.replan(request.match_info["id"], body.get("overrides")))

    async def plan_get(self, request):
        return _json(self.m.get_plan(request.match_info["id"]))

    async def bs_get(self, request):
        return _json(self.m.get_backup_status(request.match_info["id"]))

    async def bs_refresh(self, request):
        return _json(self.m.refresh_backup_status(request.match_info["id"]), 202)

    async def exif_edits_get(self, request: web.Request) -> web.Response:
        return _json(await self.m.exif_edits_list(request.match_info["id"]))

    async def exif_edits_post(self, request: web.Request) -> web.Response:
        return _json(await self.m.exif_edits_set(request.match_info["id"], await _body(request)))

    async def media_list(self, request: web.Request) -> web.Response:
        return _json(await self.m.gallery_list(request.match_info["id"]))

    async def media_thumb(self, request: web.Request) -> web.Response:
        rel = request.query.get("path", "")
        size = _int_q(request, "size", 240, 64, 4096)
        def gone() -> bool:      # 앱이 스크롤하며 취소한 요청은 만들지 않는다 (aiohttp 는 핸들러를 취소하지 않음)
            t = request.transport
            return t is None or t.is_closing()
        data = await self.m.gallery_thumb(request.match_info["id"], rel, size, gone)
        if data is None:
            return _json({"error": {"code": "no_thumb", "message": "썸네일을 만들 수 없는 파일입니다."}}, 404)
        return web.Response(body=data, content_type="image/jpeg",
                            headers={"Cache-Control": "private, max-age=86400"})

    async def media_file(self, request: web.Request) -> web.StreamResponse:
        """원본 그대로. Range 요청을 받으므로 영상은 앞뒤로 넘기며 볼 수 있다."""
        path = await self.m.gallery_file(request.match_info["id"], request.query.get("path", ""))
        ctype = {".mp4": "video/mp4", ".mov": "video/quicktime", ".mts": "video/mp2t", ".m2ts": "video/mp2t",
                 ".jpg": "image/jpeg", ".jpeg": "image/jpeg"}.get(os.path.splitext(path)[1].lower(),
                                                                     "application/octet-stream")
        return web.FileResponse(path, chunk_size=256 * 1024,
                                headers={"Content-Type": ctype, "Cache-Control": "private, max-age=3600"})

    async def media_exif(self, request: web.Request) -> web.Response:
        return _json(await self.m.gallery_exif(request.match_info["id"], request.query.get("path", "")))

    async def select_export(self, request: web.Request) -> web.Response:
        body = await _body(request, required=True)
        return _json(await self.m.select_export(request.match_info["id"], body), 202)

    async def eject(self, request):
        return _json(await self.m.eject(request.match_info["id"]))

    # --- 작업 --------------------------------------------------------------
    async def jobs_post(self, request):
        body = await _body(request, required=True)
        dev = body.get("device_id")
        if not isinstance(dev, str):
            raise bad_request("device_id 가 필요합니다.")
        return _json(self.m.start_job(dev, body.get("overrides")), 202)

    async def jobs_list(self, request):
        limit = _int_q(request, "limit", 50, 1, 500)
        offset = _int_q(request, "offset", 0, 0, 10 ** 9)
        status = request.query.get("status") or None
        dev = request.query.get("device_id")
        jobs, total = self.m.db.list_jobs(limit, offset, status, self.m.db.lineage(dev) if dev else None)
        return _json({"jobs": [self.m.job_api(j) for j in jobs], "total": total,
                      "limit": limit, "offset": offset})

    def _job(self, request) -> dict:
        job = self.m.db.get_job(request.match_info["id"])
        if not job:
            raise ApiError(404, "job_not_found", "작업을 찾을 수 없습니다.")
        return job

    async def job_get(self, request):
        return _json(self.m.job_api(self._job(request)))

    async def job_files(self, request):
        job = self._job(request)
        status = request.query.get("status") or None
        kind = request.query.get("type") or None
        if kind and kind not in ("photo", "video", "other", "sidecar", "preview"):
            raise bad_request("type 은 photo / video / other 중 하나여야 합니다.")
        limit = _int_q(request, "limit", 100, 1, 1000)
        offset = _int_q(request, "offset", 0, 0, 10 ** 9)
        rows, total = self.m.db.job_files_page(job["id"], status, kind, limit, offset)
        files = [{"id": r["id"], "src": r["src_rel"], "kind": r["kind"], "size": r["size"],
                  "mtime": r["mtime"],
                  "dest": f"{r['dest_dir']}/{r['dest_name']}" if r["dest_dir"] else r["dest_name"],
                  "status": r["status"], "error": r["error"]} for r in rows]
        return _json({"job_id": job["id"], "files": files, "total": total, "limit": limit, "offset": offset})

    async def job_cancel(self, request):
        return _json(self.m.cancel_job(request.match_info["id"]))

    async def job_retry(self, request):
        return _json(self.m.retry_job(request.match_info["id"]), 202)

    # --- 소니 DB / 파괴적 작업 ----------------------------------------------
    async def sdb_get(self, request):
        loop = asyncio.get_running_loop()
        return _json(await loop.run_in_executor(None, self.m.sonydb_info, request.match_info["id"]))

    async def sdb_backup(self, request):
        return _json(await self.m.sonydb_backup_now(request.match_info["id"]), 201)

    async def sdb_backups(self, request):
        return _json(self.m.sonydb_backups(request.query.get("device_id") or None))

    def prep(self, action: str):
        async def handler(request):
            body = await _body(request)
            return _json(await self.m.prepare(action, request.match_info["id"], body))
        return handler

    def conf(self, action: str):
        async def handler(request):
            body = await _body(request, required=True)
            return _json(await self.m.confirm_action(action, request.match_info["id"],
                                                     body.get("confirm_token")), 202)
        return handler

    # --- 설정 --------------------------------------------------------------
    async def settings_get(self, request):
        return _json(self.settings.to_api())

    async def settings_patch(self, request):
        body = await _body(request, required=True)
        changes = self.settings.patch(body)
        if changes.keys() & BACKUP_KEYS:
            self.m.backup_settings_changed()
        if "led_enabled" in changes and self.m.led:
            self.m.led.enabled = changes["led_enabled"]
            self.m.led.set("idle")
        self.bus.emit("settings_changed", {"changed": list(changes)})
        return _json(self.settings.to_api())

    async def settings_reset(self, request):
        self.settings.reset()
        self.bus.emit("settings_changed", {"changed": "all"})
        return _json(self.settings.to_api())

    # --- Drive -------------------------------------------------------------
    def _remote_config(self) -> configparser.ConfigParser:
        cp = configparser.ConfigParser(interpolation=None)
        p = paths.rclone_conf()
        if p.exists():
            cp.read(p, encoding="utf-8")
        return cp

    async def drive_get(self, request):
        remote = self.settings["drive_remote"]
        cp = self._remote_config()
        out: dict[str, Any] = {"remote": remote, "root": self.settings["drive_root"],
                               "configured": cp.has_section(remote),
                               "custom_client_id": bool(cp.has_section(remote) and cp.get(remote, "client_id", fallback="")),
                               "rclone": self.rclone_version}
        if not out["configured"]:
            out.update({"ok": False, "error": {"code": "drive_not_configured",
                                               "message": "Drive 토큰이 등록되지 않았습니다."}})
            return _json(out)
        try:
            about = await self.rclone.about(remote)
            out.update({"ok": True, "auth_valid": True, "quota": about})
            self.m._drive_ok()
        except RcloneError as e:
            self.m._drive_error(e)
            out.update({"ok": False, "auth_valid": e.code not in ("drive_auth", "drive_not_configured"),
                        "error": {"code": e.code, "message": e.message}})
        return _json(out)

    async def drive_token(self, request):
        body = await _body(request, required=True)
        token = body.get("token")
        if isinstance(token, str):
            try:
                token = json.loads(token.strip())
            except ValueError:
                raise bad_request("token 은 rclone authorize 가 출력한 JSON 이어야 합니다.")
        if not isinstance(token, dict) or not token.get("access_token") or not token.get("refresh_token"):
            raise bad_request("token JSON 에 access_token, refresh_token 이 있어야 합니다.")
        remote = self.settings["drive_remote"]
        cp = self._remote_config()
        if not cp.has_section(remote):
            cp.add_section(remote)
        cp.set(remote, "type", "drive")
        cp.set(remote, "scope", cp.get(remote, "scope", fallback="drive") or "drive")
        for k in ("client_id", "client_secret"):
            v = body.get(k)
            if isinstance(v, str) and v.strip():
                cp.set(remote, k, v.strip())
        cp.set(remote, "token", json.dumps(token, separators=(",", ":")))
        p = paths.rclone_conf()
        p.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp = tempfile.mkstemp(dir=str(p.parent), prefix="rclone", suffix=".tmp")
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            cp.write(f)
        os.chmod(tmp, 0o600)
        os.replace(tmp, p)
        log.info("Drive 토큰을 등록했습니다 (remote=%s)", remote)
        return await self.drive_get(request)

    async def drive_test(self, request):
        remote, root = self.settings["drive_remote"], self.settings["drive_root"]
        try:
            await self.rclone.mkdir(self.rclone.remote_path(remote, root))
            items = await self.rclone.lsjson(self.rclone.remote_path(remote, root), hashes=False)
        except RcloneError as e:
            self.m._drive_error(e)
            return _json({"ok": False, "error": {"code": e.code, "message": e.message}})
        self.m._drive_ok()
        return _json({"ok": True, "path": f"{remote}:{root}", "files_at_root": len(items)})

    # --- 시스템 -------------------------------------------------------------
    async def system_get(self, request):
        loop = asyncio.get_running_loop()
        return _json(await loop.run_in_executor(None, system.info, self.rclone_version))

    async def logs_get(self, request):
        lines = _int_q(request, "lines", 200, 1, 2000)
        level = request.query.get("level") or None
        return _json({"lines": self.logs.tail(lines, level)})

    async def ack_error(self, request):
        self.m.last_error = None
        if self.m.led:
            self.m.led.acknowledge()
        if self.m.state == "error":
            self.m._set_state(self.m._idle_state())
        return _json({"ok": True})

    def sys_cmd(self, args: list[str]):
        async def handler(request):
            if args[-1] in ("reboot", "poweroff") and self.m.op_lock.locked():
                raise ApiError(409, "device_busy", "작업이 진행 중입니다. 끝난 뒤 다시 시도하세요.")
            self.m._spawn(system.delayed_command(args))
            return _json({"ok": True, "command": args[-1]}, 202)
        return handler
