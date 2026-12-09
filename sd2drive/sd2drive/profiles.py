"""sonydb_profiles.json 로드 + 카드 경로용 glob 매칭."""

from __future__ import annotations

import json
import re
from functools import lru_cache
from pathlib import Path

from . import paths


@lru_cache(maxsize=512)
def _compile(pattern: str) -> re.Pattern:
    """카드 경로 glob → 정규식. 대소문자 무시, '/' 구분.

    `**` 는 0개 이상의 폴더(또는 끝에 오면 그 아래 전부), `*` 는 한 단계 안, `?` 는 한 글자.
    """
    out = []
    i, n = 0, len(pattern)
    while i < n:
        c = pattern[i]
        if pattern.startswith("**/", i):
            out.append("(?:.*/)?")
            i += 3
        elif pattern.startswith("**", i):
            out.append(".*")
            i += 2
        elif c == "*":
            out.append("[^/]*")
            i += 1
        elif c == "?":
            out.append("[^/]")
            i += 1
        else:
            out.append(re.escape(c))
            i += 1
    return re.compile("^" + "".join(out) + "$", re.IGNORECASE | re.DOTALL)


def glob_match(pattern: str, rel: str) -> bool:
    return bool(_compile(pattern).match(rel))


def any_match(patterns, rel: str) -> bool:
    return any(glob_match(p, rel) for p in patterns)


class Profiles:
    def __init__(self, data: dict):
        self.data = data
        self.maker_aliases = {k.lower(): v for k, v in data.get("maker_aliases", {}).items()}
        self.system_paths = list(data.get("system_paths", []))
        self.media_exceptions = list(data.get("media_exceptions", []))
        self.avchd_root = data.get("avchd_root", "PRIVATE/AVCHD").strip("/")
        sdb = data.get("sony_db", {})
        self.groups: dict[str, dict] = sdb.get("groups", {})
        self.restore_groups: list[str] = sdb.get("restore_groups", [])

    @classmethod
    def load(cls, path: Path | None = None) -> "Profiles":
        p = path or paths.profiles_file()
        return cls(json.loads(Path(p).read_text(encoding="utf-8")))

    def normalize_maker(self, maker: str | None) -> str | None:
        if not maker:
            return maker
        return self.maker_aliases.get(maker.strip().lower(), maker.strip())

    def is_system(self, rel: str) -> bool:
        if any_match(self.media_exceptions, rel):
            return False
        return any_match(self.system_paths, rel)

    def in_group(self, group: str, rel: str) -> bool:
        g = self.groups.get(group)
        if not g:
            return False
        return any_match(g.get("include", []), rel) and not any_match(g.get("exclude", []), rel)

    def group_of(self, rel: str) -> str | None:
        for name in self.groups:
            if self.in_group(name, rel):
                return name
        return None

    def group_roots(self, group: str) -> list[str]:
        """그룹을 탐지할 때 훑어볼 최상위 폴더들 (glob 앞부분의 고정 경로)."""
        roots = []
        for pat in self.groups.get(group, {}).get("include", []):
            fixed = []
            for part in pat.split("/"):
                if any(ch in part for ch in "*?"):
                    break
                fixed.append(part)
            roots.append("/".join(fixed))
        return roots


_default: Profiles | None = None


def default() -> Profiles:
    global _default
    if _default is None:
        _default = Profiles.load()
    return _default
