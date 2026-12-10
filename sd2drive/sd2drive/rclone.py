"""rclone 실행 래퍼 + JSON 로그 파서 (명세 §4.2, §6.5).

항상 --config 를 명시한다. 원격 경로는 "remote:root/sub" 형태로 만든다.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import shutil
from dataclasses import dataclass, field
from pathlib import Path
from typing import Awaitable, Callable

log = logging.getLogger(__name__)

BASE_UPLOAD_OPTS = ["--checkers", "4", "--drive-chunk-size", "8M", "--buffer-size", "8M",
                    "--retries", "3", "--low-level-retries", "10"]

DIR_NOT_FOUND_EXIT = 3


class RcloneError(Exception):
    def __init__(self, code: str, message: str, detail: str = ""):
        self.code = code            # drive_auth | drive_quota | offline | drive_not_configured | rclone_missing | rclone_error
        self.message = message
        self.detail = detail
        super().__init__(f"{code}: {message}")


_AUTH_RE = re.compile(r"invalid_grant|token expired|unauthorized_client|invalid_client|"
                      r"couldn't fetch token|oauth2: cannot fetch token|401 unauthorized|"
                      r"empty token found|didn't find section in config file|"
                      r"invalidcredentials|authError", re.I)
_QUOTA_RE = re.compile(r"storageQuotaExceeded|quotaExceeded|teamDriveFileLimitExceeded|"
                       r"insufficient storage|The user's Drive storage quota has been exceeded", re.I)
_OFFLINE_RE = re.compile(r"no such host|network is unreachable|connection refused|i/o timeout|"
                         r"dial tcp|TLS handshake timeout|connection reset by peer|"
                         r"temporary failure in name resolution|context deadline exceeded|"
                         r"server misbehaving|no route to host", re.I)
_NOT_CONFIGURED_RE = re.compile(r"didn't find section in config file|config file .* not found|"
                                r"NOTICE: Config file .* not found", re.I)


def classify_error(text: str) -> str:
    if _NOT_CONFIGURED_RE.search(text):
        return "drive_not_configured"
    if _QUOTA_RE.search(text):
        return "drive_quota"
    if _AUTH_RE.search(text):
        return "drive_auth"
    if _OFFLINE_RE.search(text):
        return "offline"
    return "rclone_error"


ERROR_MESSAGES = {
    "drive_auth": "Google Drive 인증이 만료되었거나 잘못되었습니다. 토큰을 다시 등록하세요.",
    "drive_quota": "Google Drive 저장 공간이 부족합니다.",
    "offline": "네트워크에 연결할 수 없습니다.",
    "drive_not_configured": "Drive 가 아직 설정되지 않았습니다. 토큰을 등록하세요.",
    "rclone_missing": "rclone 이 설치되어 있지 않습니다.",
    "rclone_error": "rclone 실행 중 오류가 발생했습니다.",
}


def make_error(text: str) -> RcloneError:
    code = classify_error(text)
    return RcloneError(code, ERROR_MESSAGES[code], text[-2000:])


# --- JSON 로그 파싱 ------------------------------------------------------------

@dataclass
class CopyProgress:
    bytes_done: int = 0
    bytes_total: int = 0
    speed_bps: float = 0.0
    eta_sec: int | None = None
    transfers: int = 0
    checks: int = 0
    errors: int = 0
    current: list[str] = field(default_factory=list)


@dataclass
class LogEvent:
    kind: str                   # stats | copied | error | other
    level: str = ""
    msg: str = ""
    obj: str | None = None
    stats: CopyProgress | None = None


def parse_log_line(line: str) -> LogEvent | None:
    line = line.strip()
    if not line or not line.startswith("{"):
        return LogEvent("other", msg=line) if line else None
    try:
        d = json.loads(line)
    except ValueError:
        return LogEvent("other", msg=line)
    level = str(d.get("level", "")).lower()
    msg = str(d.get("msg", ""))
    obj = d.get("object")
    if isinstance(d.get("stats"), dict):
        s = d["stats"]
        cur = [t.get("name") for t in (s.get("transferring") or []) if isinstance(t, dict) and t.get("name")]
        eta = s.get("eta")
        return LogEvent("stats", level, msg, obj, CopyProgress(
            bytes_done=int(s.get("bytes") or 0), bytes_total=int(s.get("totalBytes") or 0),
            speed_bps=float(s.get("speed") or 0.0),
            eta_sec=int(eta) if isinstance(eta, (int, float)) else None,
            transfers=int(s.get("transfers") or 0), checks=int(s.get("checks") or 0),
            errors=int(s.get("errors") or 0), current=cur))
    if level in ("error", "critical", "fatal"):
        return LogEvent("error", level, msg, obj)
    if obj and (msg.startswith("Copied") or msg.startswith("Multi-thread Copied")):
        return LogEvent("copied", level, msg, obj)
    return LogEvent("other", level, msg, obj)


def parse_combined_line(line: str) -> tuple[str, str] | None:
    """rclone check --combined 출력: '= path' 같음, '- path' 대상에 없음, '+ path' 원본에 없음,
    '* path' 다름, '! path' 오류."""
    line = line.rstrip("\r\n")
    if len(line) < 3 or line[1] != " " or line[0] not in "=-+*!":
        return None
    return line[0], line[2:]


# --- 실행 --------------------------------------------------------------------

class Rclone:
    def __init__(self, config_path: Path, binary: str | None = None):
        self.config_path = Path(config_path)
        self.binary = binary or os.environ.get("SD2DRIVE_RCLONE") or shutil.which("rclone") or "rclone"
        self._proc: asyncio.subprocess.Process | None = None

    def remote_path(self, remote: str, *parts: str) -> str:
        sub = "/".join(p.strip("/") for p in parts if p and p.strip("/"))
        return f"{remote}:{sub}"

    def _base(self) -> list[str]:
        return [self.binary, "--config", str(self.config_path)]

    async def _run(self, args: list[str], timeout: float | None = 300) -> tuple[int, str, str]:
        try:
            proc = await asyncio.create_subprocess_exec(
                *self._base(), *args,
                stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        except FileNotFoundError:
            raise RcloneError("rclone_missing", ERROR_MESSAGES["rclone_missing"])
        try:
            out, err = await asyncio.wait_for(proc.communicate(), timeout)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.wait()
            raise RcloneError("offline", "rclone 응답 시간 초과 (네트워크 확인)")
        except asyncio.CancelledError:
            if proc.returncode is None:
                proc.kill()
                await proc.wait()
            raise
        return proc.returncode, out.decode("utf-8", "replace"), err.decode("utf-8", "replace")

    async def version(self) -> str | None:
        try:
            code, out, _ = await self._run(["version"], timeout=20)
        except RcloneError:
            return None
        return out.splitlines()[0].strip() if code == 0 and out else None

    async def lsjson(self, path: str, hashes: bool = True, recursive: bool = False) -> list[dict]:
        """폴더의 파일 목록. 폴더가 없으면 [] ."""
        args = ["lsjson", path, "--files-only", "--no-mimetype"]
        if hashes:
            args += ["--hash", "--hash-type", "md5"]
        if recursive:
            args.append("-R")
        code, out, err = await self._run(args)
        if code == DIR_NOT_FOUND_EXIT or "directory not found" in err.lower():
            return []
        if code != 0:
            raise make_error(err or out)
        try:
            items = json.loads(out or "[]")
        except ValueError:
            raise RcloneError("rclone_error", "rclone lsjson 출력을 해석하지 못했습니다", out[-500:])
        for it in items:
            h = it.get("Hashes") or {}
            it["md5"] = (h.get("md5") or h.get("MD5") or "").lower() or None
        return items

    async def about(self, remote: str) -> dict:
        code, out, err = await self._run(["about", f"{remote}:", "--json"], timeout=60)
        if code != 0:
            raise make_error(err or out)
        return json.loads(out or "{}")

    async def mkdir(self, path: str) -> None:
        code, out, err = await self._run(["mkdir", path], timeout=120)
        if code != 0:
            raise make_error(err or out)

    async def deletefile(self, path: str) -> None:
        code, out, err = await self._run(["deletefile", path], timeout=120)
        if code != 0:
            raise make_error(err or out)

    async def copyto(self, src: str, dst: str) -> None:
        code, out, err = await self._run(["copyto", src, dst, *BASE_UPLOAD_OPTS], timeout=1800)
        if code != 0:
            raise make_error(err or out)

    async def copy(self, src_dir: str, dst: str, extra: list[str],
                   on_event: Callable[[LogEvent], Awaitable[None] | None]) -> tuple[int, str]:
        """rclone copy 를 실행하며 JSON 로그를 한 줄씩 on_event 로 넘긴다. (exit code, 마지막 오류 텍스트)."""
        args = [*self._base(), "copy", src_dir, dst, "--copy-links", "--use-json-log", "-v",
                "--stats", "1s", "--stats-log-level", "INFO", *BASE_UPLOAD_OPTS, *extra]
        return await self._stream(args, on_event)

    async def check_one_way(self, src_dir: str, dst: str,
                            on_line: Callable[[str, str], None]) -> int:
        args = [*self._base(), "check", src_dir, dst, "--one-way", "--copy-links",
                "--combined", "-", "--checkers", "4"]
        try:
            proc = await asyncio.create_subprocess_exec(
                *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.PIPE)
        except FileNotFoundError:
            raise RcloneError("rclone_missing", ERROR_MESSAGES["rclone_missing"])
        self._proc = proc
        err_task = asyncio.ensure_future(proc.stderr.read())
        try:
            async for raw in proc.stdout:
                parsed = parse_combined_line(raw.decode("utf-8", "replace"))
                if parsed:
                    on_line(*parsed)
            await proc.wait()
        finally:
            self._proc = None
            if proc.returncode is None:
                proc.kill()
                await proc.wait()
        err = (await err_task).decode("utf-8", "replace")
        if proc.returncode not in (0, 1):
            raise make_error(err)
        return proc.returncode

    async def _stream(self, args: list[str], on_event) -> tuple[int, str]:
        try:
            proc = await asyncio.create_subprocess_exec(
                *args, stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.PIPE,
                limit=1 << 20)
        except FileNotFoundError:
            raise RcloneError("rclone_missing", ERROR_MESSAGES["rclone_missing"])
        self._proc = proc
        last_errors: list[str] = []
        try:
            async for raw in proc.stderr:
                ev = parse_log_line(raw.decode("utf-8", "replace"))
                if ev is None:
                    continue
                if ev.kind == "error" or (ev.kind == "other" and ev.level in ("", "notice") and ev.msg):
                    last_errors.append(ev.msg)
                    last_errors = last_errors[-20:]
                r = on_event(ev)
                if asyncio.iscoroutine(r):
                    await r
            await proc.wait()
        finally:
            self._proc = None
            if proc.returncode is None:
                proc.kill()
                await proc.wait()
        return proc.returncode, "\n".join(last_errors)

    def terminate(self) -> None:
        p = self._proc
        if p is not None and p.returncode is None:
            try:
                p.terminate()
            except ProcessLookupError:
                pass
