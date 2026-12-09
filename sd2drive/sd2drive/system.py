"""시스템 정보: 온도, 스로틀링, 메모리, 디스크, IP, 업타임 (명세 §9.8)."""

from __future__ import annotations

import asyncio
import logging
import os
import shutil
import socket
import subprocess
import time

from . import NAME, __version__, paths

log = logging.getLogger(__name__)

STARTED_AT = time.time()

THROTTLE_BITS = {
    0: "under_voltage", 1: "freq_capped", 2: "throttled", 3: "soft_temp_limit",
    16: "under_voltage_occurred", 17: "freq_capped_occurred", 18: "throttled_occurred",
    19: "soft_temp_limit_occurred",
}


def _read(path: str) -> str | None:
    try:
        with open(path) as f:
            return f.read()
    except OSError:
        return None


def cpu_temp_c() -> float | None:
    raw = _read("/sys/class/thermal/thermal_zone0/temp")
    try:
        return round(int(raw.strip()) / 1000, 1) if raw else None
    except ValueError:
        return None


def throttled() -> dict | None:
    try:
        out = subprocess.run(["vcgencmd", "get_throttled"], capture_output=True, text=True,
                             timeout=5).stdout.strip()
    except (OSError, subprocess.SubprocessError):
        return None
    if "=" not in out:
        return None
    try:
        value = int(out.split("=", 1)[1], 16)
    except ValueError:
        return None
    flags = [name for bit, name in THROTTLE_BITS.items() if value & (1 << bit)]
    return {"raw": hex(value), "flags": flags,
            "under_voltage_now": bool(value & 1), "under_voltage_ever": bool(value & (1 << 16))}


def memory() -> dict | None:
    raw = _read("/proc/meminfo")
    if not raw:
        return None
    vals = {}
    for line in raw.splitlines():
        k, _, v = line.partition(":")
        try:
            vals[k] = int(v.strip().split()[0]) * 1024
        except (ValueError, IndexError):
            pass
    return {"total": vals.get("MemTotal"), "available": vals.get("MemAvailable"),
            "swap_total": vals.get("SwapTotal"), "swap_free": vals.get("SwapFree")}


def disk() -> dict:
    out = {}
    for name, p in (("root", "/"), ("var", str(paths.var_dir()))):
        try:
            u = shutil.disk_usage(p)
            out[name] = {"total": u.total, "used": u.used, "free": u.free}
        except OSError:
            pass
    return out


def uptime_sec() -> float | None:
    raw = _read("/proc/uptime")
    try:
        return float(raw.split()[0]) if raw else None
    except (ValueError, IndexError):
        return None


def ip_addresses() -> list[str]:
    try:
        out = subprocess.run(["hostname", "-I"], capture_output=True, text=True, timeout=5).stdout
        ips = [x for x in out.split() if ":" not in x]
        if ips:
            return ips
    except (OSError, subprocess.SubprocessError):
        pass
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("10.255.255.255", 1))
            return [s.getsockname()[0]]
    except OSError:
        return []


def info(rclone_version: str | None = None) -> dict:
    return {
        "name": NAME, "version": __version__, "hostname": socket.gethostname(),
        "uptime_sec": uptime_sec(), "service_uptime_sec": round(time.time() - STARTED_AT),
        "cpu_temp_c": cpu_temp_c(), "throttled": throttled(), "memory": memory(),
        "disk": disk(), "ip": ip_addresses(), "rclone": rclone_version,
        "load": os.getloadavg() if hasattr(os, "getloadavg") else None,
    }


async def delayed_command(args: list[str], delay: float = 1.5) -> None:
    """응답을 먼저 보내고 실행한다 (재시작/재부팅/종료)."""
    await asyncio.sleep(delay)
    log.warning("시스템 명령 실행: %s", " ".join(args))
    try:
        await asyncio.create_subprocess_exec(*args)
    except OSError as e:
        log.error("시스템 명령 실패: %s", e)
