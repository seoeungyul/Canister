"""감지된 카드(블록 디바이스) 정보."""

from __future__ import annotations

from dataclasses import asdict, dataclass

SUPPORTED_FS = {"vfat", "exfat", "ntfs", "ntfs3", "ext4"}


@dataclass
class DeviceInfo:
    device_id: str              # 파일시스템 UUID (API 의 device id)
    devnode: str                # 예: /dev/sda1 (FS 가 있는 노드)
    disk: str                   # 예: /dev/sda (부모 디스크. 파티션 없는 카드면 devnode 와 같음)
    devtype: str = "partition"  # partition | disk
    fs: str | None = None
    label: str | None = None
    size: int = 0               # 바이트 (FS 가 있는 노드 기준)
    disk_size: int = 0
    bus: str | None = None      # usb
    removable: bool = False
    model: str | None = None
    serial: str | None = None
    fake_root: str | None = None    # 개발용 가짜 카드: 이미 존재하는 폴더

    def to_api(self) -> dict:
        d = asdict(self)
        d.pop("fake_root", None)
        d["id"] = d.pop("device_id")
        d["fake"] = self.fake_root is not None
        return d
