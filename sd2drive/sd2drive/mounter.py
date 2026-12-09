"""마운트 / 언마운트 / 임시 rw remount (명세 §6.2).

기본은 읽기 전용. 카드에 쓰는 작업(원본 삭제, 소니 DB 삭제/복원)만 rw() 안에서 한다.
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
import os
import re
from pathlib import Path

from . import paths
from .devices import DeviceInfo

log = logging.getLogger(__name__)

RO_BASE = "ro,noatime,nodev,nosuid,noexec"
FS_OPTS = {
    "vfat": ",utf8,shortname=mixed,uid=0,gid=0,fmask=0022,dmask=0022",
    "exfat": ",iocharset=utf8,uid=0,gid=0,fmask=0022,dmask=0022",
}


class MountError(Exception):
    def __init__(self, message: str, detail: str = ""):
        self.message = message
        self.detail = detail
        super().__init__(message)


async def run(*args: str, timeout: float = 120) -> tuple[int, str]:
    proc = await asyncio.create_subprocess_exec(
        *args, stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT)
    try:
        out, _ = await asyncio.wait_for(proc.communicate(), timeout)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        return -1, f"timeout: {' '.join(args)}"
    return proc.returncode, out.decode("utf-8", "replace")


def safe_dirname(device_id: str) -> str:
    return re.sub(r"[^A-Za-z0-9_\-]", "_", device_id) or "card"


class Mounter:
    def mountpoint(self, dev: DeviceInfo) -> str:
        return str(paths.media_dir() / safe_dirname(dev.device_id))

    async def current_target(self, devnode: str) -> str | None:
        code, out = await run("findmnt", "-rno", "TARGET", "--source", devnode, timeout=15)
        if code != 0:
            return None
        lines = [l.strip() for l in out.splitlines() if l.strip()]
        return lines[0].replace("\\x20", " ") if lines else None

    async def is_mounted(self, dev: DeviceInfo) -> bool:
        return (await self.current_target(dev.devnode)) == self.mountpoint(dev)

    async def mount(self, dev: DeviceInfo) -> str:
        mp = self.mountpoint(dev)
        cur = await self.current_target(dev.devnode)
        if cur == mp:
            # 서비스 재시작 등으로 이미 마운트돼 있으면 ro 로 맞춰서 재사용
            await run("mount", "-o", "remount,ro", mp)
            return mp
        if cur:
            log.warning("%s 가 이미 %s 에 마운트돼 있어 해제합니다", dev.devnode, cur)
            code, out = await run("umount", cur)
            if code != 0:
                raise MountError("다른 곳에 마운트된 카드를 해제하지 못했습니다", out)
        Path(mp).mkdir(parents=True, exist_ok=True)
        opts = RO_BASE + FS_OPTS.get(dev.fs or "", "")
        args = ["mount", "-o", opts]
        if dev.fs in ("vfat", "exfat", "ext4"):
            args += ["-t", dev.fs]
        code, out = await run(*args, dev.devnode, mp)
        if code != 0:
            _, dmesg = await run("sh", "-c", "dmesg | tail -n 15", timeout=10)
            with contextlib.suppress(OSError):
                os.rmdir(mp)
            raise MountError("카드를 마운트하지 못했습니다", (out + "\n" + dmesg).strip()[-2000:])
        log.info("마운트: %s → %s (%s, ro)", dev.devnode, mp, dev.fs)
        return mp

    async def sync(self) -> None:
        await run("sync", timeout=600)

    async def umount(self, dev: DeviceInfo, lazy: bool = False) -> None:
        mp = self.mountpoint(dev)
        if lazy:
            await run("umount", "-l", mp)
        else:
            await self.sync()
            code, out = await run("umount", mp)
            if code != 0 and "not mounted" not in out:
                log.warning("umount 실패, lazy 로 재시도: %s", out.strip())
                await run("umount", "-l", mp)
        with contextlib.suppress(OSError):
            os.rmdir(mp)
        log.info("언마운트: %s", mp)

    @contextlib.asynccontextmanager
    async def rw(self, dev: DeviceInfo):
        mp = self.mountpoint(dev)
        code, out = await run("mount", "-o", "remount,rw", mp)
        if code != 0:
            raise MountError("카드를 쓰기 모드로 바꾸지 못했습니다 (쓰기 방지 스위치 확인)", out)
        log.info("rw remount: %s", mp)
        try:
            yield mp
        finally:
            await self.sync()
            code, out = await run("mount", "-o", "remount,ro", mp)
            if code != 0:
                log.error("ro 로 되돌리지 못했습니다: %s", out.strip())
            else:
                log.info("ro 복귀: %s", mp)


class FakeMounter(Mounter):
    """개발용: 가짜 카드는 이미 폴더이므로 마운트할 게 없다."""

    def mountpoint(self, dev: DeviceInfo) -> str:
        return dev.fake_root or super().mountpoint(dev)

    async def is_mounted(self, dev: DeviceInfo) -> bool:
        return True

    async def mount(self, dev: DeviceInfo) -> str:
        return self.mountpoint(dev)

    async def sync(self) -> None:
        return None

    async def umount(self, dev: DeviceInfo, lazy: bool = False) -> None:
        log.info("(가짜) 언마운트: %s", dev.fake_root)

    @contextlib.asynccontextmanager
    async def rw(self, dev: DeviceInfo):
        yield self.mountpoint(dev)
