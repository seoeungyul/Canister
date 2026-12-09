"""이벤트 버스 → SSE (명세 §9.1) + 최근 로그 버퍼 (/logs)."""

from __future__ import annotations

import asyncio
import collections
import itertools
import logging
import time
from typing import Any


class EventBus:
    def __init__(self, queue_size: int = 500):
        self._subs: set[asyncio.Queue] = set()
        self._ids = itertools.count(1)
        self._queue_size = queue_size
        self.loop: asyncio.AbstractEventLoop | None = None

    def subscribe(self) -> asyncio.Queue:
        q: asyncio.Queue = asyncio.Queue(self._queue_size)
        self._subs.add(q)
        return q

    def unsubscribe(self, q: asyncio.Queue) -> None:
        self._subs.discard(q)

    def emit(self, event: str, data: Any) -> None:
        """이벤트 루프 스레드에서 호출. 다른 스레드에서는 emit_threadsafe."""
        item = (next(self._ids), event, data)
        for q in list(self._subs):
            if q.full():            # 느린 클라이언트: 가장 오래된 것을 버린다
                try:
                    q.get_nowait()
                except asyncio.QueueEmpty:
                    pass
            q.put_nowait(item)

    def emit_threadsafe(self, event: str, data: Any) -> None:
        loop = self.loop
        if loop is None or loop.is_closed():
            return
        try:
            running = asyncio.get_running_loop()
        except RuntimeError:
            running = None
        if running is loop:
            self.emit(event, data)
        else:
            loop.call_soon_threadsafe(self.emit, event, data)


class RingLogHandler(logging.Handler):
    """최근 로그를 메모리에 두고, INFO 이상은 SSE log 이벤트로도 보낸다."""

    def __init__(self, bus: EventBus | None, capacity: int = 2000):
        super().__init__(logging.DEBUG)
        self.records: collections.deque = collections.deque(maxlen=capacity)
        self.bus = bus

    def emit(self, record: logging.LogRecord) -> None:
        try:
            item = {"time": record.created, "level": record.levelname.lower(),
                    "logger": record.name, "message": record.getMessage()}
            if record.exc_info and record.levelno >= logging.ERROR:
                item["message"] += "\n" + logging.Formatter().formatException(record.exc_info)
            self.records.append(item)
            if self.bus and record.levelno >= logging.INFO and not record.name.startswith("aiohttp.access"):
                self.bus.emit_threadsafe("log", item)
        except Exception:       # 로깅이 서비스를 죽이면 안 된다
            pass

    def tail(self, lines: int = 200, level: str | None = None) -> list[dict]:
        minimum = logging.getLevelName(level.upper()) if level else logging.DEBUG
        if not isinstance(minimum, int):
            minimum = logging.DEBUG
        out = [r for r in self.records
               if logging.getLevelName(r["level"].upper()) >= minimum]
        return out[-lines:]


def now() -> float:
    return time.time()
