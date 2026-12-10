"""설정: 스키마, 기본값, 검증, 저장 (명세 §8).

GET /settings 는 값과 함께 SCHEMA 를 그대로 돌려줘서 APK 가 설정 화면을 자동으로 그린다.
기본값은 항상 가장 안전한 쪽이다. 어떤 설정값으로도 카드에 쓰는 작업이 자동 실행되지 않는다.
"""

from __future__ import annotations

import json
import logging
import os
import re
import secrets
import tempfile
from copy import deepcopy
from datetime import datetime
from pathlib import Path
from typing import Any

from . import paths

log = logging.getLogger(__name__)

MEDIA_TYPES = ["photo", "video"]

GROUPS = [
    {"id": "drive", "label": "Drive"},
    {"id": "organize", "label": "정리"},
    {"id": "target", "label": "대상"},
    {"id": "upload", "label": "업로드"},
    {"id": "originals", "label": "원본"},
    {"id": "network", "label": "네트워크"},
    {"id": "cardtools", "label": "카드 도구"},
    {"id": "select", "label": "셀렉"},
    {"id": "misc", "label": "기타"},
]


def _opt(value: str, label: str) -> dict:
    return {"value": value, "label": label}


# type: bool | int | string | enum | list
# nullable: null 허용 여부. list 는 item_options(고정 선택지) 또는 자유 문자열.
SCHEMA: list[dict[str, Any]] = [
    {"key": "drive_remote", "group": "drive", "type": "string", "default": "gdrive",
     "label": "rclone remote 이름", "description": "rclone.conf 안의 Drive remote 이름",
     "pattern": r"^[A-Za-z0-9_\-. ]{1,64}$"},
    {"key": "drive_root", "group": "drive", "type": "string", "default": "RPi-Uploads",
     "label": "Drive 최상위 폴더", "description": "모든 파일이 이 폴더 아래에 정리됩니다",
     "pattern": r"^[^\\:*?\"<>|]{1,200}$"},

    {"key": "epc_pattern", "group": "organize", "type": "string", "default": "%Y/%m/{camera}",
     "label": "폴더 패턴", "description": "사진·영상 공통. %Y=연도, %m=월, %d=일, {camera}=카메라"},
    {"key": "epc_unknown_dir", "group": "organize", "type": "string", "default": "_날짜없음",
     "label": "날짜 없음 폴더", "description": "촬영 날짜를 찾지 못한 파일을 모을 폴더",
     "pattern": r"^[^/\\:*?\"<>|]{1,64}$"},
    {"key": "epc_mtime_fallback", "group": "organize", "type": "bool", "default": True,
     "label": "수정 시각으로 대체", "description": "EXIF·파일명에서 날짜를 못 찾으면 파일 수정 시각 사용"},

    {"key": "media_types", "group": "target", "type": "list", "default": ["photo", "video"],
     "label": "업로드할 종류", "description": "사진, 영상 중 무엇을 올릴지",
     "item_options": [_opt("photo", "사진"), _opt("video", "영상")], "min_items": 1},
    {"key": "video_sidecar", "group": "target", "type": "bool", "default": True,
     "label": "영상 XML 같이 올리기", "description": "XAVC S 영상의 메타데이터 XML(*M01.XML)을 영상 옆에 업로드"},
    {"key": "avchd_mode", "group": "target", "type": "enum", "default": "streams_only",
     "label": "AVCHD 처리", "description": "AVCHD(MTS) 영상 업로드 방식",
     "options": [_opt("streams_only", "영상 파일만 정리해서"),
                 _opt("full_structure", "폴더 구조 통째로")]},
    {"key": "other_files", "group": "target", "type": "enum", "default": "skip",
     "label": "기타 파일", "description": "사진·영상이 아닌 파일",
     "options": [_opt("skip", "올리지 않음"), _opt("upload_unsorted", "_기타 폴더에 올림")]},
    {"key": "raw_preview", "group": "target", "type": "bool", "default": False,
     "label": "RAW 확인용 JPG 같이 올리기",
     "description": "RAW(ARW 등)에 들어 있는 미리보기 JPEG를 꺼내 별도 폴더에 올림. Drive에서 빠르게 확인용"},
    {"key": "raw_preview_drive_dir", "group": "target", "type": "string", "default": None, "nullable": True,
     "label": "확인용 JPG Drive 폴더",
     "description": "Drive 최상위 기준 경로. 그 아래에 원본과 같은 연도/월/카메라 구조. 비우면 <Drive 최상위 폴더>/_preview",
     "pattern": r"^[^\\:*?\"<>|]{1,200}$"},
    {"key": "include_extensions", "group": "target", "type": "list", "default": None, "nullable": True,
     "label": "포함할 확장자", "description": "비워 두면 전부. 예: .arw, .jpg",
     "item_pattern": r"^\.[A-Za-z0-9]{1,10}$"},
    {"key": "exclude_globs", "group": "target", "type": "list", "default": [],
     "label": "제외 패턴", "description": "카드 기준 경로 glob. 예: DCIM/**/*.JPG",
     "item_pattern": r"^.{1,200}$"},

    {"key": "conflict_policy", "group": "upload", "type": "enum", "default": "rename",
     "label": "이름이 겹칠 때", "description": "Drive에 같은 이름의 다른 파일이 있을 때",
     "options": [_opt("rename", "이름 바꿔 올림(_1)"), _opt("skip", "건너뜀"),
                 _opt("overwrite", "덮어씀")]},
    {"key": "auto_start", "group": "upload", "type": "bool", "default": True,
     "label": "자동 업로드", "description": "카드를 꽂으면 바로 업로드 시작"},
    {"key": "auto_eject", "group": "upload", "type": "bool", "default": True,
     "label": "완료 후 자동 제거", "description": "업로드가 끝나면 카드를 언마운트"},
    {"key": "verify_after_upload", "group": "upload", "type": "bool", "default": False,
     "label": "업로드 후 검증", "description": "rclone check 로 한 번 더 대조 (느림)"},
    {"key": "rclone_transfers", "group": "upload", "type": "int", "default": 2, "min": 1, "max": 8,
     "label": "동시 전송 수", "description": "Pi 3B+는 2 권장"},
    {"key": "rclone_bwlimit", "group": "upload", "type": "string", "default": None, "nullable": True,
     "label": "속도 제한", "description": "예: 2M (비우면 제한 없음)",
     "pattern": r"^\d+(\.\d+)?[BKMGbkmg]?$"},

    {"key": "sony_db_after_delete", "group": "originals", "type": "enum", "default": "update",
     "label": "원본 삭제 후 소니 DB",
     "description": "카드 도구의 원본 삭제 뒤 소니 이미지 DB 처리 (항상 백업 후 처리)",
     "options": [_opt("update", "지운 사진만 DB에서 빼기(재생 화면에 '?'가 남지 않음, 지원되는 카드만)"),
                 _opt("delete", "백업 후 삭제(카메라가 새로 만듦)"), _opt("keep", "그대로 둠")]},

    {"key": "offline_policy", "group": "network", "type": "enum", "default": "retry",
     "label": "네트워크 끊김", "description": "업로드 중 네트워크가 끊겼을 때",
     "options": [_opt("retry", "기다렸다가 재시도"), _opt("fail", "실패 처리")]},
    {"key": "retry_max", "group": "network", "type": "int", "default": 10, "min": 0, "max": 1000,
     "label": "재시도 횟수", "description": ""},
    {"key": "retry_interval_sec", "group": "network", "type": "int", "default": 60, "min": 5, "max": 3600,
     "label": "재시도 간격(초)", "description": ""},
    {"key": "auto_resume", "group": "network", "type": "bool", "default": True,
     "label": "중단된 작업 이어하기", "description": "전원이 꺼져 중단된 작업을 같은 카드를 다시 꽂으면 이어서 업로드"},

    {"key": "format_requires_backup", "group": "cardtools", "type": "bool", "default": True,
     "label": "백업 확인 후에만 포맷", "description": "Drive에 없는 파일이 하나라도 있으면 포맷 거부"},
    {"key": "backup_ignore_globs", "group": "cardtools", "type": "list", "default": [],
     "label": "백업 확인에서 무시할 파일",
     "description": "카메라 앱 로그처럼 백업이 필요 없는 파일. 카드 기준 경로 glob(예: TWEAKLOG.TXT, RECIPLAB/**). "
                    "맞는 파일은 미백업으로 세지 않고, 포맷하면 함께 지워집니다.",
     "item_pattern": r"^.{1,200}$"},
    {"key": "delete_video_db", "group": "cardtools", "type": "bool", "default": False,
     "label": "영상 관리 파일도 삭제", "description": "소니 DB 삭제 시 PRIVATE/M4ROOT 관리 파일도 삭제 (영상 파일은 절대 지우지 않음)"},
    {"key": "sonydb_backup_to_drive", "group": "cardtools", "type": "bool", "default": True,
     "label": "소니 DB 백업을 Drive에도", "description": ""},
    {"key": "sonydb_backup_drive_dir", "group": "cardtools", "type": "string", "default": None,
     "nullable": True, "label": "소니 DB 백업 Drive 폴더",
     "description": "Drive 최상위 기준 경로. 비우면 <Drive 최상위 폴더>/_sonydb_backup",
     "pattern": r"^[^\\:*?\"<>|]{1,200}$"},
    {"key": "sony_db_cleanup_orphans", "group": "cardtools", "type": "bool", "default": False,
     "label": "업로드 뒤 소니 DB '?' 항목 정리",
     "description": "업로드가 다 끝나면 소니 DB를 백업하고, 카드에 파일이 없어 카메라에 '?'로 보이는 항목을 DB에서 뺍니다"},
    {"key": "sonydb_backup_keep", "group": "cardtools", "type": "int", "default": 10, "min": 1, "max": 100,
     "label": "카드별 백업 보관 개수", "description": ""},

    {"key": "led_enabled", "group": "misc", "type": "bool", "default": True,
     "label": "LED 표시", "description": "Pi의 ACT LED로 상태 표시"},
    {"key": "select_drive_dir", "group": "select", "type": "string", "default": None, "nullable": True,
     "label": "셀렉 폴더", "description": "갤러리에서 고른 파일을 보낼 Drive 폴더. 비우면 '최상위 폴더/Select'",
     "pattern": r"^[^\\:*?\"<>|]{1,200}$"},
    {"key": "select_ask_folder", "group": "select", "type": "bool", "default": False,
     "label": "보낼 때마다 폴더 이름 묻기", "description": "켜면 셀렉 폴더 아래에 하위 폴더 이름을 정해서 보내요"},
]

SCHEMA_BY_KEY = {s["key"]: s for s in SCHEMA}
DEFAULTS = {s["key"]: deepcopy(s["default"]) for s in SCHEMA}

# 작업 하나에만 적용할 수 있는 키 (POST /jobs, POST /devices/{id}/plan 의 overrides)
OVERRIDABLE = {"media_types", "video_sidecar", "avchd_mode", "other_files", "raw_preview",
               "include_extensions", "exclude_globs", "conflict_policy", "verify_after_upload"}


class SettingsError(ValueError):
    def __init__(self, errors: dict[str, str]):
        self.errors = errors
        super().__init__("; ".join(f"{k}: {v}" for k, v in errors.items()))


def _validate_pattern(value: str) -> str | None:
    if not value or len(value) > 200:
        return "비어 있거나 너무 깁니다"
    if value.startswith("/") or "\\" in value:
        return "상대 경로여야 합니다 (/ 로 시작하거나 \\ 사용 불가)"
    try:
        sample = datetime(2026, 1, 2, 3, 4, 5).strftime(value).replace("{camera}", "CAM")
    except ValueError as e:
        return f"날짜 형식 오류: {e}"
    parts = sample.split("/")
    if any(p in ("", ".", "..") for p in parts):
        return "빈 폴더 이름이나 . / .. 는 쓸 수 없습니다"
    if re.search(r'[<>:"|?*\x00-\x1f]', sample):
        return "폴더 이름에 쓸 수 없는 문자가 있습니다"
    return None


def validate_value(key: str, value: Any) -> tuple[Any, str | None]:
    """(정규화된 값, 오류 메시지) 를 돌려준다."""
    spec = SCHEMA_BY_KEY.get(key)
    if spec is None:
        return None, "알 수 없는 설정입니다"
    if value is None:
        if spec.get("nullable"):
            return None, None
        return None, "값이 필요합니다"
    t = spec["type"]
    if t == "bool":
        if not isinstance(value, bool):
            return None, "true/false 여야 합니다"
        return value, None
    if t == "int":
        if isinstance(value, bool) or not isinstance(value, int):
            return None, "정수여야 합니다"
        if "min" in spec and value < spec["min"]:
            return None, f"{spec['min']} 이상이어야 합니다"
        if "max" in spec and value > spec["max"]:
            return None, f"{spec['max']} 이하여야 합니다"
        return value, None
    if t == "string":
        if not isinstance(value, str):
            return None, "문자열이어야 합니다"
        value = value.strip()
        if value == "" and spec.get("nullable"):
            return None, None
        if "pattern" in spec and not re.match(spec["pattern"], value):
            return None, "형식이 올바르지 않습니다"
        if key == "epc_pattern":
            err = _validate_pattern(value)
            if err:
                return None, err
        if key in ("drive_root", "sonydb_backup_drive_dir", "raw_preview_drive_dir", "select_drive_dir"):
            value = value.strip("/")
            if not value or any(p in ("", ".", "..") for p in value.split("/")):
                return None, "올바른 폴더 경로가 아닙니다"
        return value, None
    if t == "enum":
        allowed = [o["value"] for o in spec["options"]]
        if value not in allowed:
            return None, f"다음 중 하나여야 합니다: {', '.join(allowed)}"
        return value, None
    if t == "list":
        if not isinstance(value, list) or not all(isinstance(v, str) for v in value):
            return None, "문자열 목록이어야 합니다"
        if "item_options" in spec:
            allowed = [o["value"] for o in spec["item_options"]]
            bad = [v for v in value if v not in allowed]
            if bad:
                return None, f"허용되지 않는 값: {', '.join(bad)}"
            value = [v for v in allowed if v in value]      # 순서 정규화 + 중복 제거
        if "item_pattern" in spec:
            bad = [v for v in value if not re.match(spec["item_pattern"], v)]
            if bad:
                return None, f"형식이 올바르지 않은 항목: {', '.join(bad)}"
        if key == "include_extensions":
            value = sorted({v.lower() for v in value})
            if not value:
                return None, None
        if len(value) < spec.get("min_items", 0):
            return None, f"최소 {spec['min_items']}개를 골라야 합니다"
        return value, None
    return None, "지원하지 않는 타입"


def validate_patch(patch: Any, allowed_keys: set[str] | None = None) -> dict[str, Any]:
    if not isinstance(patch, dict):
        raise SettingsError({"_": "JSON 객체여야 합니다"})
    out, errors = {}, {}
    for key, value in patch.items():
        if allowed_keys is not None and key not in allowed_keys:
            errors[key] = "이 작업에서는 바꿀 수 없는 설정입니다"
            continue
        norm, err = validate_value(key, value)
        if err:
            errors[key] = err
        else:
            out[key] = norm
    if errors:
        raise SettingsError(errors)
    return out


def _atomic_write_json(path: Path, data: Any, mode: int | None = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=str(path.parent), prefix=path.name, suffix=".tmp")
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
            f.flush()
            os.fsync(f.fileno())
        if mode is not None:
            os.chmod(tmp, mode)
        os.replace(tmp, path)
    except BaseException:
        try:
            os.unlink(tmp)
        except OSError:
            pass
        raise


class Settings:
    """settings.json 을 관리한다. values 는 항상 모든 키를 갖는다."""

    def __init__(self, path: Path | None = None):
        self.path = path or paths.settings_json()
        self.values: dict[str, Any] = deepcopy(DEFAULTS)
        self.load()

    def load(self) -> None:
        self.values = deepcopy(DEFAULTS)
        if not self.path.exists():
            return
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError) as e:
            log.error("설정 파일을 읽지 못해 기본값을 씁니다: %s", e)
            return
        if not isinstance(data, dict):
            return
        for key, value in data.items():
            if key not in SCHEMA_BY_KEY:
                log.warning("알 수 없는 설정 키 무시: %s", key)
                continue
            norm, err = validate_value(key, value)
            if err:
                log.warning("설정 %s 값이 잘못되어 기본값 사용: %s", key, err)
                continue
            self.values[key] = norm

    def save(self) -> None:
        _atomic_write_json(self.path, self.values)

    def patch(self, patch: Any) -> dict[str, Any]:
        changes = validate_patch(patch)
        self.values.update(changes)
        self.save()
        return changes

    def reset(self) -> None:
        self.values = deepcopy(DEFAULTS)
        self.save()

    def snapshot(self, overrides: dict[str, Any] | None = None) -> dict[str, Any]:
        snap = deepcopy(self.values)
        if overrides:
            snap.update(deepcopy(overrides))
        return snap

    def __getitem__(self, key: str) -> Any:
        return self.values[key]

    def to_api(self) -> dict:
        return {"values": self.values, "schema": SCHEMA, "groups": GROUPS,
                "overridable": sorted(OVERRIDABLE)}


# --- /etc/sd2drive ---------------------------------------------------------

SERVER_DEFAULTS = {"bind": "0.0.0.0", "port": 8765, "name": None}


def load_server_config() -> dict:
    cfg = dict(SERVER_DEFAULTS)
    p = paths.server_json()
    if p.exists():
        try:
            data = json.loads(p.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                cfg.update({k: v for k, v in data.items() if k in SERVER_DEFAULTS})
        except (OSError, ValueError) as e:
            log.error("server.json 을 읽지 못함: %s", e)
    return cfg


def generate_token() -> str:
    return secrets.token_urlsafe(32)


def write_token(token: str) -> None:
    p = paths.token_file()
    p.parent.mkdir(parents=True, exist_ok=True)
    fd, tmp = tempfile.mkstemp(dir=str(p.parent), prefix="token", suffix=".tmp")
    with os.fdopen(fd, "w") as f:
        f.write(token + "\n")
    os.chmod(tmp, 0o600)
    os.replace(tmp, p)


class TokenSource:
    """토큰 파일을 읽는다. sd2drive-pair --rotate 로 바뀌면 재시작 없이 반영된다."""

    def __init__(self, path: Path | None = None):
        self.path = path or paths.token_file()
        self._mtime: float | None = None
        self._token: str | None = None

    def get(self) -> str | None:
        try:
            mtime = self.path.stat().st_mtime
        except OSError:
            return None
        if mtime != self._mtime:
            try:
                self._token = self.path.read_text().strip() or None
            except OSError:
                self._token = None
            self._mtime = mtime
        return self._token
