"""업로드 때 적용하는 EXIF 보정 (날짜 틀어진 사진 등).

카드 파일은 그대로 두고, Pi DB(exif_edits)에 '이 파일은 이렇게 고친다'만 저장한다.
업로드할 때 staging 에 사본을 만들어 exiftool 로 고친 뒤 올리고, 계획은 고친 날짜로 폴더를 정한다.
보정은 (카드 경로, 크기, 수정 시각) 에 묶이므로 카드 파일이 바뀌면 적용되지 않는다.
edit 형식은 gallery.edit_args 와 같다: {"shift_sec": int, "strip_gps": bool, "set": {태그: 값}}
"""

from __future__ import annotations

import os
import subprocess
from datetime import datetime, timedelta

from . import gallery


def normalize(edit: dict | None) -> dict:
    """빈 값은 뺀다. 검증은 gallery.edit_args 가 한다 (잘못되면 GalleryError)."""
    if not edit:
        return {}
    gallery.edit_args(edit)
    out: dict = {}
    if edit.get("shift_sec"):
        out["shift_sec"] = int(edit["shift_sec"])
    if edit.get("strip_gps"):
        out["strip_gps"] = True
    fields = {k: str(v) for k, v in (edit.get("set") or {}).items() if v is not None and str(v).strip() != ""}
    if fields:
        out["set"] = fields
    return out


def adjust_datetime(dt: datetime | None, edit: dict | None) -> datetime | None:
    """계획(폴더 날짜)에 쓸 보정된 촬영 시각."""
    if not edit:
        return dt
    when = (edit.get("set") or {}).get("DateTimeOriginal")
    if when:
        try:
            return datetime.strptime(when, "%Y:%m:%d %H:%M:%S")
        except ValueError:
            return dt
    if dt is not None and edit.get("shift_sec"):
        return dt + timedelta(seconds=int(edit["shift_sec"]))
    return dt


def apply_copy(src: str, dst: str, edit: dict) -> None:
    """카드 파일(src)을 dst 로 복사하고 dst 에만 보정을 적용한다 (동기, executor 에서 부른다).
    수정 시각은 원본 + 1초: rclone 은 크기·수정 시각으로 같은 파일인지 보므로, 크기가 같게 고쳐져도
    Drive 에 있는 보정 전 파일을 교체하게 하려는 것."""
    args = gallery.edit_args(edit)
    exe = gallery.exiftool_binary()
    if not exe:
        raise gallery.GalleryError("exiftool_missing", "Pi에 exiftool이 없습니다.")
    with open(src, "rb") as a, open(dst, "wb") as b:
        while chunk := a.read(1 << 20):
            b.write(chunk)
    st = os.stat(src)
    p = subprocess.run([exe, "-overwrite_original", "-m", "-charset", "utf8", *args, dst],
                       capture_output=True, timeout=300)
    if p.returncode != 0:
        raise gallery.GalleryError("exif_write_failed",
                                   "EXIF를 바꾸지 못했습니다: " + (p.stderr or p.stdout).decode("utf-8", "replace")[:200])
    os.utime(dst, (st.st_atime, st.st_mtime + 1))
