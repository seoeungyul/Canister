"""ACT LED 상태 표시 (명세 §12, 선택).

idle: 원래 trigger / uploading: 느리게 / card_tool: 두 번씩 / done: 3초 켜짐 / error: 빠르게(확인 전까지)
"""

from __future__ import annotations

import asyncio
import contextlib
import logging
from pathlib import Path

log = logging.getLogger(__name__)

CANDIDATES = ("/sys/class/leds/ACT", "/sys/class/leds/led0")

PATTERNS = {
    "uploading": [(1, 1.0), (0, 1.0)],
    "card_tool": [(1, 0.15), (0, 0.15), (1, 0.15), (0, 0.8)],
    "error": [(1, 0.1), (0, 0.1)],
}


class Led:
    def __init__(self, enabled: bool = True):
        self.enabled = enabled
        self.path: Path | None = next((Path(p) for p in CANDIDATES if Path(p).exists()), None)
        self.original_trigger: str | None = None
        self._task: asyncio.Task | None = None
        self.mode = "idle"
        if self.path:
            raw = self._read("trigger")
            if raw:
                # "none [mmc0] timer ..." → 대괄호 안이 현재 값
                for tok in raw.split():
                    if tok.startswith("[") and tok.endswith("]"):
                        self.original_trigger = tok[1:-1]

    def _read(self, name: str) -> str | None:
        try:
            return (self.path / name).read_text().strip()
        except OSError:
            return None

    def _write(self, name: str, value: str) -> None:
        try:
            (self.path / name).write_text(value)
        except OSError:
            pass

    def set(self, mode: str) -> None:
        if not self.path:
            return
        if not self.enabled:
            mode = "idle"
        if mode == self.mode and mode != "done":
            return
        if self.mode == "error" and mode == "idle":
            return          # 에러 표시는 APK 에서 확인할 때까지 유지
        self.mode = mode
        if self._task:
            self._task.cancel()
            self._task = None
        if mode == "idle":
            self._restore()
            return
        self._write("trigger", "none")
        self._task = asyncio.get_event_loop().create_task(self._run(mode))

    def acknowledge(self) -> None:
        if self.mode == "error":
            self.mode = "ack"
            self.set("idle")

    async def _run(self, mode: str) -> None:
        try:
            if mode == "done":
                self._write("brightness", "1")
                await asyncio.sleep(3)
                self.mode = "idle"
                self._restore()
                return
            pattern = PATTERNS.get(mode, PATTERNS["uploading"])
            while True:
                for value, dur in pattern:
                    self._write("brightness", str(value))
                    await asyncio.sleep(dur)
        except asyncio.CancelledError:
            pass

    def _restore(self) -> None:
        if self.path and self.original_trigger:
            self._write("trigger", self.original_trigger)

    def close(self) -> None:
        if self._task:
            self._task.cancel()
        with contextlib.suppress(Exception):
            self._restore()
