"""카드 파일 분류: photo / video / sidecar / system / other (명세 §6.3).

경로는 항상 카드 루트 기준 상대 경로, '/' 구분.
"""

from __future__ import annotations

import os
import re
from dataclasses import dataclass
from typing import Iterator

from . import epcbridge
from .profiles import Profiles

VIDEO_SUFFIXES = {".mp4", ".mov", ".mts", ".m2ts"}
AVCHD_SUFFIXES = {".mts", ".m2ts"}
SIDECAR_RE = re.compile(r"^(?P<stem>.+)M01\.XML$", re.IGNORECASE)

PHOTO, VIDEO, SIDECAR, SYSTEM, OTHER = "photo", "video", "sidecar", "system", "other"


@dataclass
class CardFile:
    rel: str          # 카드 루트 기준 '/' 경로
    size: int
    mtime: float


def classify(rel: str, profiles: Profiles) -> str:
    if profiles.is_system(rel):
        return SYSTEM
    name = rel.rsplit("/", 1)[-1]
    ext = os.path.splitext(name)[1].lower()
    if SIDECAR_RE.match(name):
        return SIDECAR
    if ext in epcbridge.image_suffixes():
        return PHOTO
    if ext in VIDEO_SUFFIXES:
        return VIDEO
    return OTHER


def is_avchd(rel: str) -> bool:
    return os.path.splitext(rel)[1].lower() in AVCHD_SUFFIXES


def sidecar_name_for(video_name: str) -> str:
    """C0001.MP4 → C0001M01.XML"""
    return os.path.splitext(video_name)[0] + "M01.XML"


def video_stem_of_sidecar(sidecar_name: str) -> str | None:
    m = SIDECAR_RE.match(sidecar_name)
    return m.group("stem") if m else None


def walk_card(root: str) -> Iterator[CardFile]:
    """카드 전체를 재귀로 훑는다. 심볼릭 링크는 따라가지 않는다. 정렬된 순서로 낸다."""
    stack = [""]
    while stack:
        rel_dir = stack.pop()
        abs_dir = os.path.join(root, rel_dir) if rel_dir else root
        try:
            with os.scandir(abs_dir) as it:
                entries = sorted(it, key=lambda e: e.name)
        except OSError:
            continue
        subdirs = []
        for e in entries:
            rel = f"{rel_dir}/{e.name}" if rel_dir else e.name
            try:
                if e.is_symlink():
                    continue
                if e.is_dir(follow_symlinks=False):
                    subdirs.append(rel)
                elif e.is_file(follow_symlinks=False):
                    st = e.stat(follow_symlinks=False)
                    yield CardFile(rel, st.st_size, st.st_mtime)
            except OSError:
                continue
        stack.extend(reversed(subdirs))


def card_path(root: str, rel: str) -> str:
    return os.path.join(root, *rel.split("/"))
