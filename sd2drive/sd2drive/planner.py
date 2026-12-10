"""원본 → Drive 상대경로 계획 (명세 §6.4).

두 단계로 훑는다:
  1) 사진: epc 로 날짜/카메라 → 폴더. 이때 '모델 → 카메라 폴더 이름' 표를 모은다.
  2) 영상/사이드카/기타: 영상은 XML 사이드카(XAVC S) 또는 mtime(AVCHD).
     카메라 이름은 같은 카드 사진이 쓴 이름을 우선 재사용 → Sony/SONY 두 폴더가 생기지 않는다.

scope="upload": 설정의 필터(media_types 등)를 적용한 업로드 계획.
scope="all":    system 을 뺀 카드의 모든 파일 (백업 상태 계산용, 명세 §7.3).
"""

from __future__ import annotations

import fnmatch
import logging
import os
from dataclasses import dataclass, field
from datetime import datetime
from typing import Callable, Iterator

from . import epcbridge, media, preview, video_meta
from .media import CardFile, PHOTO, VIDEO, SIDECAR, SYSTEM, OTHER
from .profiles import Profiles, glob_match

log = logging.getLogger(__name__)

OTHER_DIR = "_기타"
AVCHD_DIR = "_AVCHD"
AVCHD_META = "avchd_meta"       # full_structure 에서 함께 올리는 AVCHD 관리 파일
PREVIEW = "preview"             # RAW 에서 꺼낸 확인용 JPG (카드에 없는 생성 파일)


def preview_root(settings: dict) -> str:
    return settings.get("raw_preview_drive_dir") or f"{settings['drive_root']}/_preview"


def drive_dir(kind: str, rel_dir: str, settings: dict) -> str:
    """계획의 상대 폴더 → Drive 최상위 기준 폴더. 미리보기는 별도 루트로 간다."""
    root = preview_root(settings) if kind == PREVIEW else settings["drive_root"]
    return f"{root}/{rel_dir}".strip("/") if rel_dir else root


@dataclass
class Planned:
    src_rel: str
    kind: str
    size: int
    mtime: float
    dest_dir: str
    dest_name: str
    partner_of: str | None = None       # 사이드카면 짝 영상의 src_rel

    @property
    def dest_rel(self) -> str:
        return f"{self.dest_dir}/{self.dest_name}" if self.dest_dir else self.dest_name


@dataclass
class PlanContext:
    root: str
    device_id: str
    card_label: str | None
    settings: dict
    profiles: Profiles
    meta_cache_get: Callable | None = None      # (src_rel,size,mtime) -> (dt_iso, camera) | None
    meta_cache_put: Callable | None = None
    camera_by_model: dict = field(default_factory=dict)
    excluded: dict = field(default_factory=dict)     # 이유 → 개수
    should_stop: Callable[[], bool] | None = None
    edit_get: Callable | None = None     # (src_rel,size,mtime) -> 업로드 때 적용할 EXIF 보정 | None (exifedit)


def _safe_label(label: str | None) -> str:
    s = "".join("_" if c in '<>:"/\\|?*' or ord(c) < 32 else c for c in (label or "").strip())
    return s or "NO_LABEL"


def avchd_folder(card_label: str | None, device_id: str) -> str:
    return f"{AVCHD_DIR}/{_safe_label(card_label)}_{device_id}"


def _subdir(ctx: PlanContext, dt: datetime | None, camera: str | None) -> str:
    return epcbridge.plan_subdir(dt, camera, ctx.settings["epc_pattern"], ctx.settings["epc_unknown_dir"])


def _plausible(dt: datetime | None) -> datetime | None:
    if dt is None:
        return None
    return dt if epcbridge.is_plausible(dt) else None


def _mtime_dt(ctx: PlanContext, f: CardFile) -> datetime | None:
    if not ctx.settings["epc_mtime_fallback"]:
        return None
    try:
        return _plausible(datetime.fromtimestamp(f.mtime))
    except (OverflowError, OSError, ValueError):
        return None


def _remember_camera(ctx: PlanContext, camera: str | None) -> None:
    if camera:
        ctx.camera_by_model.setdefault(camera.lower(), camera)


def _camera_for_video(ctx: PlanContext, maker: str | None, model: str | None) -> str | None:
    if not maker and not model:
        return None
    if model:
        m = model.strip().lower()
        for key, name in ctx.camera_by_model.items():
            if key == m or key.endswith(" " + m):
                return name
    return epcbridge.clean_camera(ctx.profiles.normalize_maker(maker), model)


def photo_meta(ctx: PlanContext, f: CardFile) -> tuple[datetime | None, str | None]:
    if ctx.meta_cache_get:
        cached = ctx.meta_cache_get(f.rel, f.size, f.mtime)
        if cached is not None:
            dt_s, cam = cached
            return (datetime.fromisoformat(dt_s) if dt_s else None), cam
    dt, _origin, cam = epcbridge.resolve_meta(media.card_path(ctx.root, f.rel),
                                              allow_mtime=ctx.settings["epc_mtime_fallback"])
    if ctx.meta_cache_put:
        ctx.meta_cache_put(f.rel, f.size, f.mtime, dt.isoformat() if dt else None, cam)
    return dt, cam


def matches_any(globs, rel: str) -> bool:
    """카드 기준 경로 glob 또는 파일 이름 패턴 (대소문자 무시)"""
    name = rel.rsplit("/", 1)[-1].lower()
    return any(glob_match(g, rel) or fnmatch.fnmatch(name, g.lower()) for g in globs or [])


def _excluded_by_filters(ctx: PlanContext, f: CardFile, kind: str) -> str | None:
    s = ctx.settings
    if matches_any(s.get("exclude_globs"), f.rel):
        return "exclude_globs"
    inc = s.get("include_extensions")
    if inc and kind != SIDECAR:
        if os.path.splitext(f.rel)[1].lower() not in inc:
            return "include_extensions"
    return None


def plan_card(ctx: PlanContext, scope: str = "upload") -> Iterator[Planned]:
    """계획을 하나씩 낸다. scope='upload' | 'all'."""
    s = ctx.settings
    full = scope == "all"
    want_photo = full or "photo" in s["media_types"]
    want_video = full or "video" in s["media_types"]
    want_sidecar = full or s["video_sidecar"]
    want_other = full or s["other_files"] == "upload_unsorted"
    full_avchd = s["avchd_mode"] == "full_structure"
    avchd_root = ctx.profiles.avchd_root.lower() + "/"

    def excluded(reason: str) -> None:
        ctx.excluded[reason] = ctx.excluded.get(reason, 0) + 1

    def stop() -> bool:
        return bool(ctx.should_stop and ctx.should_stop())

    # --- 1단계: 사진 ---------------------------------------------------------
    for f in media.walk_card(ctx.root):
        if stop():
            return
        kind = media.classify(f.rel, ctx.profiles)
        if kind != PHOTO:
            continue
        if not full:
            if not want_photo:
                excluded("media_types")
                continue
            reason = _excluded_by_filters(ctx, f, kind)
            if reason:
                excluded(reason)
                continue
        dt, cam = photo_meta(ctx, f)
        if ctx.edit_get:
            from .exifedit import adjust_datetime
            dt = adjust_datetime(dt, ctx.edit_get(f.rel, f.size, f.mtime))
        _remember_camera(ctx, cam)
        subdir = _subdir(ctx, dt, cam)
        name = f.rel.rsplit("/", 1)[-1]
        yield Planned(f.rel, PHOTO, f.size, f.mtime, subdir, name)
        # RAW 확인용 JPG (업로드 계획에서만. 카드 파일이 아니므로 백업 상태 계산에는 넣지 않는다)
        if not full and s.get("raw_preview") and os.path.splitext(name)[1].lower() in preview.RAW_SUFFIXES:
            yield Planned(f.rel, PREVIEW, 0, f.mtime, subdir, preview.preview_name(name), partner_of=f.rel)

    # --- 2단계: 나머지 --------------------------------------------------------
    sidecars_used: set[str] = set()
    pending_sidecars: list[CardFile] = []
    for f in media.walk_card(ctx.root):
        if stop():
            return
        kind = media.classify(f.rel, ctx.profiles)
        name = f.rel.rsplit("/", 1)[-1]
        in_avchd = f.rel.lower().startswith(avchd_root)

        if kind == PHOTO:
            continue

        if kind == SYSTEM:
            # full_structure 면 AVCHD 관리 파일도 구조 그대로 올린다 (백업 상태 계산 대상은 아님)
            if full_avchd and in_avchd and want_video and not full:
                d, _, n = f.rel.rpartition("/")
                yield Planned(f.rel, AVCHD_META, f.size, f.mtime,
                              f"{avchd_folder(ctx.card_label, ctx.device_id)}/{d}".rstrip("/"), n)
            continue

        if kind == SIDECAR:
            pending_sidecars.append(f)      # 짝 영상을 처리한 뒤에 판단
            continue

        if not full:
            reason = _excluded_by_filters(ctx, f, kind)
            if reason:
                excluded(reason)
                continue

        if kind == VIDEO:
            if not want_video:
                excluded("media_types")
                continue
            if media.is_avchd(f.rel):
                if full_avchd and in_avchd:
                    d, _, n = f.rel.rpartition("/")
                    yield Planned(f.rel, VIDEO, f.size, f.mtime,
                                  f"{avchd_folder(ctx.card_label, ctx.device_id)}/{d}".rstrip("/"), n)
                else:
                    yield Planned(f.rel, VIDEO, f.size, f.mtime, _subdir(ctx, _mtime_dt(ctx, f), None), name)
                continue
            # XAVC S / 일반 MP4
            d = f.rel.rpartition("/")[0]
            sc_name = media.sidecar_name_for(name)
            sc_rel = _find_case_insensitive(ctx.root, d, sc_name)
            vm = video_meta.parse_sidecar(media.card_path(ctx.root, sc_rel)) if sc_rel else video_meta.VideoMeta()
            dt = _plausible(vm.created) or _mtime_dt(ctx, f)
            cam = _camera_for_video(ctx, vm.maker, vm.model)
            subdir = _subdir(ctx, dt, cam)
            yield Planned(f.rel, VIDEO, f.size, f.mtime, subdir, name)
            if sc_rel:
                sidecars_used.add(sc_rel)
                if want_sidecar:
                    try:
                        st = os.stat(media.card_path(ctx.root, sc_rel))
                        yield Planned(sc_rel, SIDECAR, st.st_size, st.st_mtime, subdir,
                                      sc_rel.rsplit("/", 1)[-1], partner_of=f.rel)
                    except OSError:
                        pass
                else:
                    excluded("video_sidecar")
            continue

        # OTHER
        if not want_other:
            excluded("other_files")
            continue
        yield Planned(f.rel, OTHER, f.size, f.mtime, _other_dir(ctx, f), name)

    # 짝 영상이 없는 사이드카
    for f in pending_sidecars:
        if f.rel in sidecars_used:
            continue
        if not full:
            reason = _excluded_by_filters(ctx, f, SIDECAR)
            if reason:
                excluded(reason)
                continue
            if not want_sidecar or not want_other:
                excluded("orphan_sidecar")
                continue
        yield Planned(f.rel, SIDECAR, f.size, f.mtime, _other_dir(ctx, f), f.rel.rsplit("/", 1)[-1])


def _other_dir(ctx: PlanContext, f: CardFile) -> str:
    dt = None
    try:
        dt = _plausible(datetime.fromtimestamp(f.mtime))
    except (OverflowError, OSError, ValueError):
        pass
    if dt is None:
        return f"{OTHER_DIR}/{ctx.settings['epc_unknown_dir']}"
    return f"{OTHER_DIR}/{dt:%Y}/{dt:%m}"


def _find_case_insensitive(root: str, rel_dir: str, name: str) -> str | None:
    abs_dir = media.card_path(root, rel_dir) if rel_dir else root
    exact = os.path.join(abs_dir, name)
    if os.path.isfile(exact):
        return f"{rel_dir}/{name}" if rel_dir else name
    try:
        lname = name.lower()
        for e in os.scandir(abs_dir):
            if e.name.lower() == lname and e.is_file(follow_symlinks=False):
                return f"{rel_dir}/{e.name}" if rel_dir else e.name
    except OSError:
        pass
    return None


# --- 이름 충돌 처리 (명세 §6.5) ----------------------------------------------

def numbered_name(name: str, n: int) -> str:
    stem, ext = os.path.splitext(name)
    return f"{stem}_{n}{ext}"


def sidecar_name_for_video(video_dest_name: str) -> str:
    return media.sidecar_name_for(video_dest_name)
