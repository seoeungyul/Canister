"""카드 도구: 포맷 (명세 §7.1), 원본 삭제 (명세 §7.4).

호출 전에 반드시 safety.check_target() 와 prepare/confirm 을 통과해야 한다 (jobs.py 에서 보장).
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import shutil
import uuid as uuidlib
from pathlib import Path

from . import media
from .devices import DeviceInfo
from .mounter import run

log = logging.getLogger(__name__)

SDHC_MAX = 32 * 1024 ** 3      # 이보다 크면 SDXC → exFAT
NOTE_FORMAT = "카메라에서 한 번 더 포맷하는 것을 권장합니다."

VFAT_BAD = set('*?.,;:/\\|+=<>[]"')


class FormatError(Exception):
    def __init__(self, message: str, detail: str = ""):
        self.message = message
        self.detail = detail
        super().__init__(message)


def auto_fs(size_bytes: int) -> str:
    return "exfat" if size_bytes > SDHC_MAX else "vfat"


def normalize_label(label: str | None, fs: str) -> str:
    label = (label or "").strip()
    if fs == "vfat":
        s = "".join(c for c in label.upper() if 32 < ord(c) < 127 and c not in VFAT_BAD)
        return s[:11] or "SDCARD"
    s = "".join(c for c in label if ord(c) >= 32 and c not in '"*/:<>?\\|')
    return s[:15] or "SDCARD"


def partition_node(disk: str, n: int = 1) -> str:
    return f"{disk}p{n}" if re.search(r"\d$", disk) else f"{disk}{n}"


async def _run_input(args: list[str], data: str, timeout: float = 120) -> tuple[int, str]:
    proc = await asyncio.create_subprocess_exec(
        *args, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.STDOUT)
    try:
        out, _ = await asyncio.wait_for(proc.communicate(data.encode()), timeout)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        return -1, "timeout"
    return proc.returncode, out.decode("utf-8", "replace")


async def _must(args: list[str], what: str, timeout: float = 600) -> str:
    code, out = await run(*args, timeout=timeout)
    if code != 0:
        raise FormatError(f"{what} 실패", out.strip()[-1500:])
    return out


async def format_card(dev: DeviceInfo, fs: str, label: str) -> str:
    """디스크 전체를 MBR 1파티션(4MiB 정렬)으로 다시 만들고 포맷한다. 새 UUID 를 돌려준다."""
    if dev.fake_root is not None:
        return await _format_fake(dev, label)
    disk = dev.disk
    # 이 디스크의 다른 파티션 마운트도 모두 해제
    code, out = await run("lsblk", "-nrpo", "NAME,MOUNTPOINT", disk)
    for line in out.splitlines():
        parts = line.split(" ", 1)
        if len(parts) == 2 and parts[1].strip():
            await run("umount", parts[0])
    await _must(["wipefs", "-a", disk], "기존 서명 지우기")
    ptype = "c" if fs == "vfat" else "7"
    code, out = await _run_input(["sfdisk", "--wipe", "always", disk],
                                 f"label: dos\nstart=8192, type={ptype}\n")
    if code != 0:
        raise FormatError("파티션 만들기 실패", out.strip()[-1500:])
    await run("blockdev", "--rereadpt", disk)
    await run("udevadm", "settle", "--timeout=15")
    part = partition_node(disk, 1)
    for _ in range(20):
        if os.path.exists(part):
            break
        await asyncio.sleep(0.5)
    else:
        raise FormatError("새 파티션이 나타나지 않습니다", part)
    if fs == "exfat":
        await _must(["mkfs.exfat", "-L", label, part], "exFAT 포맷")
    else:
        await _must(["mkfs.vfat", "-F", "32", "-n", label, part], "FAT32 포맷")
    await run("sync")
    await run("udevadm", "settle", "--timeout=15")
    code, out = await run("blkid", "-o", "value", "-s", "UUID", part)
    new_uuid = out.strip() if code == 0 else ""
    log.info("포맷 완료: %s (%s, 라벨 %s, UUID %s)", part, fs, label, new_uuid)
    return new_uuid


async def _format_fake(dev: DeviceInfo, label: str) -> str:
    root = Path(dev.fake_root)
    for child in root.iterdir():
        if child.is_dir() and not child.is_symlink():
            shutil.rmtree(child)
        else:
            child.unlink()
    new_uuid = uuidlib.uuid4().hex[:4].upper() + "-" + uuidlib.uuid4().hex[:4].upper()
    meta_file = root.parent / f"{root.name}.card.json"
    meta = {}
    if meta_file.exists():
        try:
            meta = json.loads(meta_file.read_text(encoding="utf-8"))
        except ValueError:
            meta = {}
    meta.update({"uuid": new_uuid, "label": label})
    meta_file.write_text(json.dumps(meta, ensure_ascii=False), encoding="utf-8")
    log.info("(가짜) 포맷 완료: %s → UUID %s", root, new_uuid)
    return new_uuid


def unchanged(root: str, files: list) -> list:
    """prepare 때와 크기·수정 시각이 같은 파일만 (실제로 지워질 것들)."""
    out = []
    for f in files:
        rel, _kind, size, mtime = f
        try:
            st = os.stat(media.card_path(root, rel))
        except OSError:
            continue
        if st.st_size == size and abs(st.st_mtime - mtime) <= 1e-3:
            out.append(f)
    return out


def delete_originals(root: str, files: list[tuple[str, str, int, float]]) -> dict:
    """백업 확인된 파일만 지운다. 크기·수정 시각이 prepare 때와 다르면 건너뛴다. 폴더는 남긴다."""
    deleted, skipped, failed = [], [], []
    freed = 0
    for rel, kind, size, mtime in files:
        path = media.card_path(root, rel)
        try:
            st = os.stat(path)
        except FileNotFoundError:
            skipped.append({"path": rel, "reason": "already_gone"})
            continue
        except OSError as e:
            failed.append({"path": rel, "reason": str(e)})
            continue
        if st.st_size != size or abs(st.st_mtime - mtime) > 1e-3:
            skipped.append({"path": rel, "reason": "changed"})
            continue
        try:
            os.remove(path)
            deleted.append(rel)
            freed += size
        except OSError as e:
            failed.append({"path": rel, "reason": str(e)})
    return {"deleted": len(deleted), "freed_bytes": freed, "skipped": skipped[:100],
            "skipped_count": len(skipped), "failed": failed[:100], "failed_count": len(failed)}
