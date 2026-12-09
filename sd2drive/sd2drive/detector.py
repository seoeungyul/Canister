"""USB 블록 디바이스 삽입/제거 감지 (명세 §6.1).

콜백 on_event(kind, payload) 를 이벤트 루프 스레드에서 호출한다.
  kind="added"   payload=DeviceInfo
  kind="removed" payload=devnode (str)
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import shutil
from pathlib import Path
from typing import Callable

from .devices import SUPPORTED_FS, DeviceInfo

from . import fsid

log = logging.getLogger(__name__)

Callback = Callable[[str, object], None]


class Detector:
    def __init__(self, loop: asyncio.AbstractEventLoop, on_event: Callback):
        self.loop = loop
        self.on_event = on_event

    def _emit(self, kind: str, payload: object) -> None:
        self.loop.call_soon_threadsafe(self.on_event, kind, payload)

    def start(self) -> None:
        raise NotImplementedError

    def stop(self) -> None:
        pass

    def rescan(self) -> None:
        pass


def _int(v, default=0) -> int:
    try:
        return int(v)
    except (TypeError, ValueError):
        return default


class UdevDetector(Detector):
    def start(self) -> None:
        import pyudev      # Pi 에서만 필요 (python3-pyudev)

        self.pyudev = pyudev
        self.context = pyudev.Context()
        monitor = pyudev.Monitor.from_netlink(self.context)
        monitor.filter_by("block")
        self.observer = pyudev.MonitorObserver(monitor, callback=self._on_udev, name="sd2drive-udev")
        self.observer.daemon = True
        self.observer.start()
        self.rescan()

    def stop(self) -> None:
        obs = getattr(self, "observer", None)
        if obs is not None:
            obs.send_stop()

    def rescan(self) -> None:
        """서비스 시작 시 이미 꽂혀 있는 카드도 처리 (명세 §6.1)."""
        for dev in self.context.list_devices(subsystem="block"):
            info = self.info(dev)
            if info:
                self._emit("added", info)

    def _on_udev(self, device) -> None:
        try:
            action = device.action
            node = device.device_node
            if not node:
                return
            if action == "remove":
                self._emit("removed", node)
                return
            if action not in ("add", "change"):
                return
            info = self.info(device)
            if info:
                self._emit("added", info)
            elif action == "change":
                # 카드리더에서 카드가 빠진 경우(media change) 등: 이 노드의 FS 가 사라짐
                self._emit("removed", node)
        except Exception:
            log.exception("udev 이벤트 처리 실패")

    def info(self, device) -> DeviceInfo | None:
        p = device.properties
        if p.get("ID_BUS") != "usb":
            return None
        fs = p.get("ID_FS_TYPE")
        if not fs or fs not in SUPPORTED_FS or p.get("ID_FS_USAGE", "filesystem") != "filesystem":
            return None
        devtype = p.get("DEVTYPE", "partition")
        node = device.device_node
        if devtype == "partition":
            parent = device.find_parent("block", "disk")
            disk_dev = parent
        else:
            disk_dev = device
        disk = disk_dev.device_node if disk_dev is not None else node
        size = _int(device.attributes.get("size")) * 512 if device.attributes.get("size") else 0
        disk_size = _int(disk_dev.attributes.get("size")) * 512 if disk_dev is not None and disk_dev.attributes.get("size") else size
        if size == 0:
            return None     # 카드 없는 카드리더
        removable = False
        if disk_dev is not None:
            removable = (disk_dev.attributes.get("removable") or b"0").strip() in (b"1", "1")
        uuid = p.get("ID_FS_UUID")
        if not uuid:
            # 볼륨 일련번호가 0 인 카드(일부 카메라가 이렇게 포맷함): 카드 구조로 고정 ID 를 만든다
            uuid = fsid.fingerprint(node, fs) or f"{p.get('ID_SERIAL_SHORT', 'nouuid')}-{os.path.basename(node)}"
        return DeviceInfo(
            device_id=uuid, devnode=node, disk=disk, devtype=devtype, fs=fs,
            label=p.get("ID_FS_LABEL") or None, size=size, disk_size=disk_size, bus="usb",
            removable=removable, model=p.get("ID_MODEL"), serial=p.get("ID_SERIAL_SHORT"))


class FakeDetector(Detector):
    """개발용: 폴더 하나를 카드리더로 본다. 하위 폴더 하나 = 꽂힌 카드 하나.

    선택 메타데이터: <폴더>/<카드이름>.card.json = {"uuid": ..., "label": ..., "fs": ..., "size": ...}
    """

    def __init__(self, loop, on_event, root: str, interval: float = 2.0):
        super().__init__(loop, on_event)
        self.root = Path(root)
        self.interval = interval
        self.known: dict[str, DeviceInfo] = {}
        self._task: asyncio.Task | None = None

    def start(self) -> None:
        self.root.mkdir(parents=True, exist_ok=True)
        self._task = self.loop.create_task(self._poll())

    def stop(self) -> None:
        if self._task:
            self._task.cancel()

    def rescan(self) -> None:
        self.known.clear()

    def _scan(self) -> dict[str, DeviceInfo]:
        found = {}
        for d in sorted(self.root.iterdir()):
            if not d.is_dir() or d.name.startswith("."):
                continue
            meta = {}
            mf = self.root / f"{d.name}.card.json"
            if mf.exists():
                try:
                    meta = json.loads(mf.read_text(encoding="utf-8"))
                except ValueError:
                    meta = {}
            node = f"/dev/fake-{d.name}"
            try:
                total = shutil.disk_usage(d).total
            except OSError:
                total = 0
            found[node] = DeviceInfo(
                device_id=str(meta.get("uuid") or f"FAKE-{d.name}"), devnode=node, disk=node,
                devtype="disk", fs=meta.get("fs", "exfat"), label=meta.get("label", d.name),
                size=int(meta.get("size", total)), disk_size=int(meta.get("size", total)),
                bus="usb", removable=True, model="FakeReader", fake_root=str(d))
        return found

    async def _poll(self) -> None:
        while True:
            try:
                found = self._scan()
                for node in list(self.known):
                    if node not in found or found[node].device_id != self.known[node].device_id:
                        del self.known[node]
                        self.on_event("removed", node)
                for node, info in found.items():
                    if node not in self.known:
                        self.known[node] = info
                        self.on_event("added", info)
            except Exception:
                log.exception("가짜 감지기 오류")
            await asyncio.sleep(self.interval)
