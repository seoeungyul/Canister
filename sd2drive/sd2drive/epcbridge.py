"""vendor/epc/epc.py 를 모듈로 불러와 '파일 1개 → 상대 폴더' 계산에 쓴다 (명세 §4.1).

epc 에는 resolve_meta()/clean_camera() 가 이미 분리돼 있다. 패턴 적용만 main() 안에
있으므로 같은 규칙을 plan_subdir() 로 구현한다 (epc 쪽 제안 패치: docs/epc-plan-subdir.patch).
epc 에 plan_subdir 가 생기면 그것을 우선 사용한다.
"""

from __future__ import annotations

import importlib.util
import logging
import sys
from datetime import datetime
from pathlib import Path

from . import paths

log = logging.getLogger(__name__)

_epc = None


def epc():
    global _epc
    if _epc is None:
        path = paths.epc_file()
        if not path.exists():
            raise RuntimeError(
                f"epc.py 를 찾을 수 없습니다: {path} (git submodule update --init 필요)")
        spec = importlib.util.spec_from_file_location("sd2drive_vendor_epc", path)
        mod = importlib.util.module_from_spec(spec)
        sys.modules[spec.name] = mod
        spec.loader.exec_module(mod)
        _epc = mod
    return _epc


def image_suffixes() -> set[str]:
    return set(epc().IMAGE_SUFFIXES)


def unknown_camera() -> str:
    return epc().UNKNOWN_CAMERA


def clean_camera(make: str | None, model: str | None) -> str | None:
    return epc().clean_camera(make, model)


def is_plausible(dt: datetime) -> bool:
    return epc().is_plausible(dt)


def resolve_meta(path: Path, allow_mtime: bool) -> tuple[datetime | None, str | None, str | None]:
    """(촬영일시, 날짜 출처, 카메라)."""
    return epc().resolve_meta(Path(path), allow_mtime=allow_mtime)


def plan_subdir(dt: datetime | None, camera: str | None, pattern: str, unknown_dir: str) -> str:
    """epc main() 과 같은 규칙으로 상대 폴더를 만든다 ('/' 구분)."""
    fn = getattr(epc(), "plan_subdir", None)
    cam = camera or unknown_camera()
    if fn is not None:
        return str(fn(dt, camera, pattern=pattern, unknown_dir=unknown_dir)).replace("\\", "/")
    if dt is None:
        return f"{unknown_dir}/{cam}"
    return dt.strftime(pattern).replace("{camera}", cam).strip("/")
