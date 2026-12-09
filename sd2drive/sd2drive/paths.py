"""파일 위치 (명세 §10). 개발/테스트에서는 환경 변수로 바꿀 수 있다."""

from __future__ import annotations

import os
from pathlib import Path

PKG_DIR = Path(__file__).resolve().parent
PROJECT_DIR = PKG_DIR.parent


def _env_path(name: str, default: str) -> Path:
    return Path(os.environ.get(name, default))


def etc_dir() -> Path:
    return _env_path("SD2DRIVE_ETC", "/etc/sd2drive")


def var_dir() -> Path:
    return _env_path("SD2DRIVE_VAR", "/var/lib/sd2drive")


def media_dir() -> Path:
    return _env_path("SD2DRIVE_MEDIA", "/media/sd2drive")


def rclone_conf() -> Path:
    return etc_dir() / "rclone.conf"


def token_file() -> Path:
    return etc_dir() / "token"


def server_json() -> Path:
    return etc_dir() / "server.json"


def settings_json() -> Path:
    return var_dir() / "settings.json"


def db_file() -> Path:
    return var_dir() / "sd2drive.db"


def staging_dir() -> Path:
    return var_dir() / "staging"


def sonydb_backup_dir() -> Path:
    return var_dir() / "sonydb-backups"


def epc_file() -> Path:
    return _env_path("SD2DRIVE_EPC", str(PROJECT_DIR / "vendor" / "epc" / "epc.py"))


def profiles_file() -> Path:
    return _env_path("SD2DRIVE_PROFILES", str(PKG_DIR / "sonydb_profiles.json"))


def ensure_dirs() -> None:
    for d in (var_dir(), staging_dir(), sonydb_backup_dir()):
        d.mkdir(parents=True, exist_ok=True)
