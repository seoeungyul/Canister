"""파괴적 작업 안전 가드 (명세 §7.0). 하나라도 실패하면 403 unsafe_target.

시스템 조회는 SystemProbe 로 분리해서 단위 테스트에서 가짜로 바꿀 수 있게 했다.
"""

from __future__ import annotations

import os
import re
import subprocess
from dataclasses import dataclass

from .devices import DeviceInfo


class UnsafeTarget(Exception):
    def __init__(self, reasons: list[str]):
        self.reasons = reasons
        super().__init__("; ".join(reasons))


REASON_TEXT = {
    "not_usb": "USB 장치가 아닙니다",
    "not_removable": "이동식 장치가 아닙니다",
    "boot_media": "부팅/시스템 디스크입니다",
    "mmcblk": "Pi 내장 SD 슬롯 장치는 다룰 수 없습니다",
    "not_ours": "sd2drive 가 마운트한 카드가 아닙니다",
    "device_mismatch": "장치 정보가 감지된 카드와 다릅니다",
    "busy": "다른 작업이 진행 중입니다",
    "bad_devnode": "장치 경로가 올바르지 않습니다",
}


def _base(dev: str) -> str:
    return os.path.basename(dev.rstrip("/"))


class SystemProbe:
    """실제 시스템 조회 (Linux)."""

    def system_disks(self) -> set[str]:
        """/ 와 /boot(/boot/firmware) 가 올라가 있는 디스크 이름들 (예: {'mmcblk0'})."""
        disks: set[str] = set()
        for mp in ("/", "/boot", "/boot/firmware"):
            try:
                src = subprocess.run(["findmnt", "-no", "SOURCE", mp], capture_output=True,
                                     text=True, timeout=10).stdout.strip()
            except (OSError, subprocess.SubprocessError):
                continue
            if not src.startswith("/dev/"):
                continue
            disks.add(_base(src))
            try:
                pk = subprocess.run(["lsblk", "-no", "PKNAME", src], capture_output=True,
                                    text=True, timeout=10).stdout.strip()
            except (OSError, subprocess.SubprocessError):
                pk = ""
            for line in pk.splitlines():
                if line.strip():
                    disks.add(line.strip())
        return disks

    def parent_disk(self, devnode: str) -> str:
        try:
            pk = subprocess.run(["lsblk", "-no", "PKNAME", devnode], capture_output=True,
                                text=True, timeout=10).stdout.strip().splitlines()
        except (OSError, subprocess.SubprocessError):
            pk = []
        pk = [p.strip() for p in pk if p.strip()]
        return pk[0] if pk else _base(devnode)

    def is_removable(self, disk: str) -> bool:
        try:
            with open(f"/sys/block/{_base(disk)}/removable") as f:
                return f.read().strip() == "1"
        except OSError:
            return False

    def bus(self, devnode: str) -> str | None:
        try:
            out = subprocess.run(["udevadm", "info", "--query=property", f"--name={devnode}"],
                                 capture_output=True, text=True, timeout=10).stdout
        except (OSError, subprocess.SubprocessError):
            return None
        m = re.search(r"^ID_BUS=(\S+)", out, re.M)
        return m.group(1) if m else None


class FakeProbe(SystemProbe):
    """개발용 가짜 카드: 시스템 디스크와 겹칠 일이 없다."""

    def system_disks(self) -> set[str]:
        return {"mmcblk0"}

    def parent_disk(self, devnode: str) -> str:
        return _base(devnode)

    def is_removable(self, disk: str) -> bool:
        return True

    def bus(self, devnode: str) -> str | None:
        return "usb"


DEVNODE_RE = re.compile(r"^/dev/[A-Za-z0-9_\-]+$")


@dataclass
class GuardContext:
    mounted_ids: set[str]       # sd2drive 가 마운트(관리)하는 카드 id
    busy: bool


def check_target(dev: DeviceInfo, ctx: GuardContext, probe: SystemProbe) -> None:
    """통과하면 None, 아니면 UnsafeTarget."""
    reasons: list[str] = []
    is_fake = dev.fake_root is not None

    if not is_fake:
        for node in (dev.devnode, dev.disk):
            if not DEVNODE_RE.match(node or ""):
                reasons.append("bad_devnode")
                break
    names = {_base(dev.devnode), _base(dev.disk)}
    if any(n.startswith("mmcblk") for n in names):
        reasons.append("mmcblk")

    # 부모 디스크는 udev 정보와 lsblk 를 둘 다 본다 (어느 쪽이든 시스템 디스크면 거부)
    parents = {_base(dev.disk), probe.parent_disk(dev.devnode)}
    system = probe.system_disks()
    if not system:
        # 시스템 디스크를 못 알아내면 안전하게 거부
        reasons.append("boot_media")
    elif parents & system or names & system:
        reasons.append("boot_media")

    if (dev.bus or probe.bus(dev.devnode)) != "usb":
        reasons.append("not_usb")
    if not (dev.removable or probe.is_removable(dev.disk)):
        reasons.append("not_removable")
    if dev.device_id not in ctx.mounted_ids:
        reasons.append("not_ours")
    if ctx.busy:
        reasons.append("busy")

    if reasons:
        # 중복 제거, 순서 유지
        raise UnsafeTarget(list(dict.fromkeys(reasons)))


def describe(reasons: list[str]) -> str:
    return ", ".join(REASON_TEXT.get(r, r) for r in reasons)
