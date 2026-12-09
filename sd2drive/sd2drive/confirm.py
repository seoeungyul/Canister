"""파괴적 작업용 prepare/confirm 토큰 (명세 §9.5).

토큰은 1회용, 60초 유효, 같은 디바이스·같은 작업에만 쓸 수 있다.
prepare 때의 카드 상태 지문(fingerprint)이 confirm 때와 다르면 거부한다.
"""

from __future__ import annotations

import secrets
import threading
import time
from dataclasses import dataclass, field
from typing import Any, Callable

TTL_SEC = 60


class ConfirmError(Exception):
    def __init__(self, code: str, message: str):
        self.code = code        # invalid_token | token_expired | token_mismatch | state_changed
        self.message = message
        super().__init__(message)


@dataclass
class Pending:
    token: str
    action: str
    device_id: str
    fingerprint: Any
    expires_at: float
    payload: dict = field(default_factory=dict)


class ConfirmStore:
    def __init__(self, ttl: float = TTL_SEC, clock: Callable[[], float] = time.monotonic):
        self.ttl = ttl
        self.clock = clock
        self._items: dict[str, Pending] = {}
        self._lock = threading.Lock()

    def issue(self, action: str, device_id: str, fingerprint: Any, payload: dict | None = None) -> Pending:
        now = self.clock()
        with self._lock:
            self._gc(now)
            # 같은 디바이스·작업의 이전 토큰은 무효화
            for k in [k for k, p in self._items.items() if p.action == action and p.device_id == device_id]:
                del self._items[k]
            p = Pending("c_" + secrets.token_hex(16), action, device_id, fingerprint,
                        now + self.ttl, payload or {})
            self._items[p.token] = p
            return p

    def consume(self, token: Any, action: str, device_id: str, fingerprint: Any) -> Pending:
        if not isinstance(token, str) or not token:
            raise ConfirmError("invalid_token", "확인 토큰이 없습니다. 다시 시도하세요.")
        now = self.clock()
        with self._lock:
            p = self._items.pop(token, None)    # 성공·실패와 관계없이 1회용
            self._gc(now)
        if p is None:
            raise ConfirmError("invalid_token", "확인 토큰이 올바르지 않거나 이미 사용되었습니다.")
        if now > p.expires_at:
            raise ConfirmError("token_expired", "확인 시간이 지났습니다. 다시 확인하세요.")
        if p.action != action or p.device_id != device_id:
            raise ConfirmError("token_mismatch", "다른 작업이나 다른 카드의 확인 토큰입니다.")
        if p.fingerprint != fingerprint:
            raise ConfirmError("state_changed", "확인 이후 카드 상태가 바뀌었습니다. 다시 확인하세요.")
        return p

    def invalidate_device(self, device_id: str) -> None:
        with self._lock:
            for k in [k for k, p in self._items.items() if p.device_id == device_id]:
                del self._items[k]

    def _gc(self, now: float) -> None:
        for k in [k for k, p in self._items.items() if now > p.expires_at + 5]:
            del self._items[k]
