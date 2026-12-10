"""소니 이미지 DB 탐지 / 백업 / 삭제 / 되돌리기 (명세 §7.2).

생성·수리는 하지 않는다 (소니 독자 포맷). 카메라의 Recover Image DB 를 안내만 한다.
예외: 원본 삭제 때 지운 사진 항목만 DB(AVF_INFO)에서 빼는 것은 sonyidb 로 한다 (update_for_delete).
sonyidb.py 는 idb/sonyidb.py 를 그대로 복사한 것이다. 고칠 때는 idb 쪽을 고치고 다시 복사한다.
경로 정의는 sonydb_profiles.json 에 있다.
"""

from __future__ import annotations

import io
import json
import logging
import os
from struct import error as struct_error
import tarfile
import time
from datetime import datetime
from pathlib import Path

from . import media
from .profiles import Profiles

log = logging.getLogger(__name__)

MANIFEST = "sd2drive-manifest.json"

NOTE_DELETE = "카메라에 카드를 넣으면 이미지 DB 생성을 물어봅니다. '확인'을 선택하세요."
NOTE_REPAIR = "DB를 새로 만들거나 수리하려면 카메라에서 MENU → Recover Image DB 를 사용하세요."
NOTE_UPDATED = "소니 DB에서 지운 사진 항목도 함께 뺐어요. 카메라 재생 화면에 '?'로 남지 않아요."
AVF_FILES = ("AVIN0001.INP", "AVIN0001.BNP", "PRV00001.BIN")


def plan_update(root: str, rels: list[str]) -> tuple[list[str] | None, str | None]:
    """원본 삭제 때 DB 를 같이 고칠 수 있는지. (고칠 사진 목록, None) 또는 (None, 못 고치는 이유).
    AVF_INFO 가 없으면 ([], None)."""
    from . import sonyidb
    try:
        return sonyidb.plan(root, rels), None
    except sonyidb.PlanError as e:
        return None, str(e)
    except (OSError, ValueError, IndexError, struct_error) as e:
        return None, f"DB를 읽지 못함: {e}"


def update_for_delete(root: str, rels: list[str]) -> dict:
    """rels(지울 파일) 의 사진 항목을 DB 에서 뺀다. 파일을 지우기 전에 부른다.
    못 고치면 DB 는 그대로 두고 {"updated": 0, "reason": ...}. 쓰다가 실패하면 원래 바이트로 되돌린다."""
    from . import sonyidb
    todo, reason = plan_update(root, rels)
    if todo is None:
        return {"updated": 0, "reason": reason}
    if not todo:
        return {"updated": 0, "reason": None}
    return _apply_safely(root, todo)


def cleanup_orphans(root: str) -> dict:
    """카드에 파일이 없어 카메라에 '?' 로 보이는 DB 항목만 뺀다.
    {"updated": 뺀 수, "partial": RAW+JPEG 중 한쪽만 없어 못 고친 수, "reason": 못 고친 이유}"""
    from . import sonyidb
    try:
        st = sonyidb.status(root)
    except (OSError, ValueError, IndexError, struct_error) as e:
        return {"updated": 0, "partial": 0, "reason": f"DB를 읽지 못함: {e}"}
    partial = len(st["partial"])
    if not st["orphans"]:
        return {"updated": 0, "partial": partial, "reason": None}
    todo, reason = plan_update(root, [])
    if todo is None:
        return {"updated": 0, "partial": partial, "reason": reason}
    return {**_apply_safely(root, todo), "partial": partial}


def _apply_safely(root: str, todo: list[str]) -> dict:
    """apply 하다 실패하면 원래 바이트로 되돌린다."""
    from . import sonyidb
    avf = os.path.join(root, "AVF_INFO")
    before = {}
    for n in AVF_FILES:
        p = os.path.join(avf, n)
        if os.path.isfile(p):
            with open(p, "rb") as fh:
                before[n] = fh.read()
    try:
        sonyidb.apply(root, todo)
    except Exception as e:
        log.exception("소니 DB 고치기 실패, 원래대로 되돌림")
        for n, data in before.items():
            with open(os.path.join(avf, n), "wb") as fh:
                fh.write(data)
                fh.flush()
                os.fsync(fh.fileno())
        return {"updated": 0, "reason": f"DB를 고치다 실패해서 원래대로 되돌림: {e}"}
    return {"updated": len(todo), "reason": None}


def _walk_group(root: str, profiles: Profiles, group: str) -> list[dict]:
    files = []
    seen = set()
    for top in profiles.group_roots(group):
        abs_top = media.card_path(root, top) if top else root
        if not os.path.isdir(abs_top):
            # 대소문자가 다른 폴더 찾기 (FAT 는 대소문자 무시지만 마운트 옵션에 따라 다르게 보일 수 있음)
            continue
        for f in media.walk_card(abs_top):
            rel = f"{top}/{f.rel}" if top else f.rel
            if rel in seen or not profiles.in_group(group, rel):
                continue
            seen.add(rel)
            files.append({"path": rel, "size": f.size, "mtime": f.mtime})
    return files


def detect(root: str, profiles: Profiles) -> dict:
    groups = {}
    for name, g in profiles.groups.items():
        files = _walk_group(root, profiles, name)
        groups[name] = {
            "label": g.get("label", name),
            "present": bool(files),
            "delete": g.get("delete", "never"),
            "file_count": len(files),
            "bytes": sum(f["size"] for f in files),
            "last_modified": max((f["mtime"] for f in files), default=None),
            "files": files[:200],
        }
    return {"present": any(g["present"] for k, g in groups.items() if k != "settings"),
            "groups": groups, "profile_status": profiles.data.get("status")}


def _safe_ts() -> str:
    return datetime.now().strftime("%Y%m%d-%H%M%S")


def make_backup(root: str, profiles: Profiles, backup_dir: Path, device_id: str,
                label: str | None, reason: str) -> dict:
    """관리 파일 전부(모든 그룹)를 tar.gz 로. 레코드 dict 를 돌려준다."""
    ts = _safe_ts()
    dest_dir = backup_dir / _safe_component(device_id)
    dest_dir.mkdir(parents=True, exist_ok=True)
    path = dest_dir / f"{ts}.tar.gz"
    n = 1
    while path.exists():
        path = dest_dir / f"{ts}_{n}.tar.gz"
        n += 1
    groups_info: dict = {}
    tmp = path.with_suffix(".tmp")
    with tarfile.open(tmp, "w:gz") as tar:
        for name in profiles.groups:
            files = _walk_group(root, profiles, name)
            groups_info[name] = {"file_count": len(files), "bytes": sum(f["size"] for f in files),
                                 "files": [f["path"] for f in files]}
            for f in files:
                tar.add(media.card_path(root, f["path"]), arcname=f["path"], recursive=False)
        manifest = json.dumps({"device_id": device_id, "label": label, "created_at": time.time(),
                               "reason": reason, "groups": groups_info,
                               "profile_status": profiles.data.get("status")},
                              ensure_ascii=False, indent=2).encode("utf-8")
        ti = tarfile.TarInfo(MANIFEST)
        ti.size = len(manifest)
        ti.mtime = int(time.time())
        tar.addfile(ti, io.BytesIO(manifest))
    os.replace(tmp, path)
    backup_id = f"{_safe_component(device_id)}__{path.name[:-len('.tar.gz')]}"
    return {"id": backup_id, "device_id": device_id, "label": label, "created_at": time.time(),
            "path": str(path), "size": path.stat().st_size,
            "groups": {k: {"file_count": v["file_count"], "bytes": v["bytes"]} for k, v in groups_info.items()},
            "reason": reason}


def _safe_component(s: str) -> str:
    return "".join(c if c.isalnum() or c in "-_" else "_" for c in s) or "card"


def delete_groups(root: str, profiles: Profiles, groups: list[str]) -> dict:
    """그룹의 파일을 지운다. 'never' 그룹과 영상 파일(CLIP 등 media 예외)은 절대 지우지 않는다."""
    deleted, skipped = [], []
    for name in groups:
        g = profiles.groups.get(name)
        if not g or g.get("delete") == "never":
            raise ValueError(f"삭제할 수 없는 그룹: {name}")
        for f in _walk_group(root, profiles, name):
            rel = f["path"]
            kind = media.classify(rel, profiles)
            if kind != media.SYSTEM:
                skipped.append(rel)      # 영상/사진은 어떤 경우에도 건드리지 않는다
                continue
            try:
                os.remove(media.card_path(root, rel))
                deleted.append(rel)
            except OSError as e:
                log.error("소니 DB 파일 삭제 실패 %s: %s", rel, e)
                skipped.append(rel)
    return {"deleted": deleted, "skipped": skipped}


def _safe_member(m: tarfile.TarInfo) -> bool:
    name = m.name
    if not m.isfile():
        return False
    if name.startswith("/") or "\\" in name or ".." in name.split("/"):
        return False
    return True


def restore(root: str, profiles: Profiles, backup_path: str, groups: list[str]) -> dict:
    """백업본의 해당 그룹 파일을 카드에 다시 쓴다. 그 그룹의 현재 파일은 먼저 지운다."""
    written = []
    with tarfile.open(backup_path, "r:gz") as tar:
        members = [m for m in tar.getmembers() if m.name != MANIFEST and _safe_member(m)]
        selected = [m for m in members if any(profiles.in_group(g, m.name) for g in groups)
                    and media.classify(m.name, profiles) == media.SYSTEM]
        present_groups = {g for g in groups if any(profiles.in_group(g, m.name) for m in selected)}
        # 백업에 있는 그룹만 현재 파일을 정리한다 (백업에 없는 그룹은 건드리지 않음)
        for g in present_groups:
            for f in _walk_group(root, profiles, g):
                if media.classify(f["path"], profiles) == media.SYSTEM:
                    try:
                        os.remove(media.card_path(root, f["path"]))
                    except OSError as e:
                        log.warning("되돌리기 전 정리 실패 %s: %s", f["path"], e)
        for m in selected:
            dest = media.card_path(root, m.name)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            src = tar.extractfile(m)
            if src is None:
                continue
            with src, open(dest, "wb") as out:
                while True:
                    chunk = src.read(1 << 20)
                    if not chunk:
                        break
                    out.write(chunk)
            try:
                os.utime(dest, (m.mtime, m.mtime))
            except OSError:
                pass
            written.append(m.name)
    return {"written": written, "groups": sorted(present_groups)}


def read_manifest(backup_path: str) -> dict | None:
    try:
        with tarfile.open(backup_path, "r:gz") as tar:
            f = tar.extractfile(MANIFEST)
            return json.loads(f.read().decode("utf-8")) if f else None
    except (OSError, KeyError, tarfile.TarError, ValueError):
        return None
