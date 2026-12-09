"""API 오류: { "error": { "code", "message" } } (명세 §9)."""

from __future__ import annotations


class ApiError(Exception):
    def __init__(self, status: int, code: str, message: str, **extra):
        self.status = status
        self.code = code
        self.message = message
        self.extra = extra
        super().__init__(message)

    def to_json(self) -> dict:
        err = {"code": self.code, "message": self.message}
        err.update(self.extra)
        return {"error": err}


def not_found(what: str = "대상") -> ApiError:
    return ApiError(404, "not_found", f"{what}을(를) 찾을 수 없습니다.")


def device_not_found() -> ApiError:
    return ApiError(404, "device_not_found", "카드를 찾을 수 없습니다. 꽂혀 있는지 확인하세요.")


def device_busy() -> ApiError:
    return ApiError(409, "device_busy", "다른 작업이 진행 중입니다. 끝난 뒤 다시 시도하세요.")


def bad_request(message: str, **extra) -> ApiError:
    return ApiError(400, "bad_request", message, **extra)
