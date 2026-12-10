"""갤러리: 카드의 사진·영상 목록, 썸네일, EXIF 보기, 셀렉 사본용 EXIF 수정 인자.

카드는 읽기만 한다. EXIF 수정은 항상 Pi 의 임시 사본에만 하고 그 사본을 Drive 에 올린다.
EXIF 읽기·쓰기는 exiftool(libimage-exiftool-perl)을 쓴다. RAW·MP4 까지 안전하게 다룬다.
"""

from __future__ import annotations

import asyncio
import hashlib
import io
import json
import os
import re
import shutil
from pathlib import Path

from PIL import Image, ImageOps

from . import media, preview
from .profiles import Profiles

THUMB_SIZES = (240, 480, 1280, 2560)
EXIFTOOL_TIMEOUT = 60

# 앱에서 바꿀 수 있는 필드. 이 밖의 태그는 받지 않는다 (exiftool 인자로 그대로 가므로).
EDITABLE = {
    "Artist": "작가",
    "Copyright": "저작권",
    "ImageDescription": "설명",
    "UserComment": "메모",
    "Rating": "별점",
    "DateTimeOriginal": "촬영 시각",
}
_DATE_RE = re.compile(r"^\d{4}:\d{2}:\d{2} \d{2}:\d{2}:\d{2}$")

# 보기 화면에 위에 보여 줄 요약 (exiftool 태그 이름 → 라벨)
SUMMARY = [
    ("DateTimeOriginal", "촬영 시각"),
    ("Make", "제조사"),
    ("Model", "카메라"),
    ("LensModel", "렌즈"),
    ("FocalLength", "초점 거리"),
    ("ExposureTime", "셔터"),
    ("FNumber", "조리개"),
    ("ISO", "ISO"),
    ("ExposureCompensation", "노출 보정"),
    ("ImageSize", "크기"),
    ("Duration", "길이"),
    ("GPSPosition", "위치"),
    ("Artist", "작가"),
    ("Copyright", "저작권"),
    ("ImageDescription", "설명"),
    ("Rating", "별점"),
]


class GalleryError(Exception):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


# --------------------------------------------------------------------------- 목록
def list_media(root: str, profiles: Profiles) -> list[dict]:
    """사진·영상만, 최근 것부터."""
    out = []
    for f in media.walk_card(root):
        kind = media.classify(f.rel, profiles)
        if kind not in (media.PHOTO, media.VIDEO):
            continue
        ext = os.path.splitext(f.rel)[1].lower()
        out.append({"path": f.rel, "name": f.rel.rsplit("/", 1)[-1], "kind": kind, "size": f.size,
                    "mtime": f.mtime, "raw": ext in preview.RAW_SUFFIXES})
    out.sort(key=lambda x: (-x["mtime"], x["path"]))
    return out


def safe_path(root: str, rel: str) -> str:
    """카드 안의 실제 파일 경로. 카드 밖·없는 파일·심볼릭 링크는 거부."""
    if not rel or rel.startswith("/") or "\\" in rel or any(p in ("", ".", "..") for p in rel.split("/")):
        raise GalleryError("bad_path", "경로가 올바르지 않습니다.")
    path = media.card_path(root, rel)
    real_root = os.path.realpath(root)
    real = os.path.realpath(path)
    if not (real == real_root or real.startswith(real_root + os.sep)) or os.path.islink(path):
        raise GalleryError("bad_path", "카드 밖의 경로입니다.")
    if not os.path.isfile(path):
        raise GalleryError("not_found", "카드에 없는 파일입니다.")
    return path


# --------------------------------------------------------------------------- 썸네일
def thumb_cache_path(cache_dir: Path, device_id: str, rel: str, st: os.stat_result, size: int) -> Path:
    key = hashlib.sha1(f"{device_id}\0{rel}\0{st.st_size}\0{st.st_mtime_ns}\0{size}".encode()).hexdigest()
    return cache_dir / key[:2] / f"{key}.jpg"


def jpeg_preview(path: str) -> tuple[bytes, int] | None:
    """JPEG 안에 카메라가 넣어 둔 작은 사본 (MPF 두 번째 이미지, 소니는 1616x1080) 과 본 이미지의 Orientation.
    파일 앞 64KB 와 사본만 읽으므로 원본(10MB+)을 통째로 읽고 디코딩하는 것보다 열 배 이상 빠르다."""
    import struct
    try:
        with open(path, "rb") as f:
            head = f.read(65536)
            if head[:2] != b"\xff\xd8":
                return None
            i, orient, mp = 2, 1, None
            while i + 4 <= len(head) and head[i] == 0xFF:
                marker = head[i + 1]
                seg_len = struct.unpack(">H", head[i + 2:i + 4])[0]
                body = head[i + 4:i + 2 + seg_len]
                if marker == 0xE1 and body[:6] == b"Exif\x00\x00":
                    orient = _tiff_orientation(body[6:])
                elif marker == 0xE2 and body[:4] == b"MPF\x00":
                    mp = (i + 8, body[4:])         # 오프셋 기준: MPF 의 TIFF 헤더 위치 (파일 안)
                if marker in (0xDA, 0xD9):
                    break
                i += 2 + seg_len
            if not mp:
                return None
            base, t = mp
            e = "<" if t[:2] == b"II" else ">"
            ifd = struct.unpack(e + "I", t[4:8])[0]
            count = struct.unpack(e + "H", t[ifd:ifd + 2])[0]
            entries_off = entries_n = None
            for k in range(count):
                tag, _typ, n, val = struct.unpack(e + "HHII", t[ifd + 2 + 12 * k:ifd + 14 + 12 * k])
                if tag == 0xB002:
                    entries_off, entries_n = val, n // 16
            if entries_off is None:
                return None
            best = None
            for k in range(1, entries_n):              # 0번은 본 이미지
                _attr, size, off, _d1, _d2 = struct.unpack(e + "IIIHH", t[entries_off + 16 * k:entries_off + 16 * (k + 1)])
                if off and 1024 < size < 8 << 20 and (best is None or size > best[0]):
                    best = (size, base + off)
            if not best:
                return None
            f.seek(best[1])
            data = f.read(best[0])
            return (data, orient) if data[:2] == b"\xff\xd8" else None
    except (OSError, struct.error, IndexError):
        return None


def _tiff_orientation(t: bytes) -> int:
    import struct
    try:
        e = "<" if t[:2] == b"II" else ">"
        ifd = struct.unpack(e + "I", t[4:8])[0]
        for k in range(struct.unpack(e + "H", t[ifd:ifd + 2])[0]):
            p = ifd + 2 + 12 * k
            if struct.unpack(e + "H", t[p:p + 2])[0] == 0x0112:
                v = struct.unpack(e + "H", t[p + 8:p + 10])[0]
                return v if 1 <= v <= 8 else 1
    except struct.error:
        pass
    return 1


_TRANSPOSE = {2: Image.Transpose.FLIP_LEFT_RIGHT, 3: Image.Transpose.ROTATE_180, 4: Image.Transpose.FLIP_TOP_BOTTOM,
              5: Image.Transpose.TRANSPOSE, 6: Image.Transpose.ROTATE_270, 7: Image.Transpose.TRANSVERSE,
              8: Image.Transpose.ROTATE_90}


def make_thumb(path: str, size: int) -> bytes | None:
    """긴 변이 size 인 JPEG. 영상은 None (앱이 아이콘을 그린다)."""
    ext = os.path.splitext(path)[1].lower()
    if ext in media.VIDEO_SUFFIXES:
        # 소니 XAVC: M4ROOT/CLIP/C0001.MP4 → M4ROOT/THMBNL/C0001T01.JPG
        clip_dir, fname = os.path.split(path)
        stem = os.path.splitext(fname)[0]
        if os.path.basename(clip_dir).upper() != "CLIP":
            return None
        tdir = os.path.join(os.path.dirname(clip_dir), "THMBNL")
        cand = [os.path.join(tdir, n) for n in (f"{stem}T01.JPG", f"{stem}T01.jpg")]
        path = next((c for c in cand if os.path.isfile(c)), None)
        if not path:
            return None
        ext = ".jpg"
    orient = None
    if ext in (".jpg", ".jpeg") and size <= 1280:
        # 그리드·중간 크기: 카메라가 넣어 둔 작은 사본이 있으면 그것으로 (긴 변 1616 정도)
        emb = jpeg_preview(path)
        if emb and _jpeg_long_side(emb[0]) >= size:
            path, orient = None, emb[1]
            fp = io.BytesIO(emb[0])
    if orient is not None:
        pass
    elif ext in preview.RAW_SUFFIXES:
        src = preview.extract(path)            # 카메라가 넣어 둔 미리보기 (현상하지 않음)
        if not src:
            return None
        fp = io.BytesIO(src)
    else:
        fp = open(path, "rb")
    try:
        with Image.open(fp) as im:
            im.draft("RGB", (size, size))      # JPEG 는 디코딩 단계에서 줄여서 빠르다
            if orient is not None:
                im = im.transpose(_TRANSPOSE[orient]) if orient in _TRANSPOSE else im
            else:
                im = ImageOps.exif_transpose(im)
            im = im.convert("RGB")
            im.thumbnail((size, size), Image.Resampling.BILINEAR)
            buf = io.BytesIO()
            im.save(buf, "JPEG", quality=80, optimize=False)
            return buf.getvalue()
    except (OSError, ValueError, Image.DecompressionBombError):
        return None
    finally:
        fp.close()


def _jpeg_long_side(data: bytes) -> int:
    try:
        with Image.open(io.BytesIO(data)) as im:
            return max(im.size)
    except (OSError, ValueError):
        return 0


def thumb(cache_dir: Path, device_id: str, root: str, rel: str, size: int) -> bytes | None:
    size = min(THUMB_SIZES, key=lambda s: abs(s - size))
    path = safe_path(root, rel)
    st = os.stat(path)
    cp = thumb_cache_path(cache_dir, device_id, rel, st, size)
    if cp.exists():
        return cp.read_bytes()
    data = make_thumb(path, size)
    if data is None:
        return None
    cp.parent.mkdir(parents=True, exist_ok=True)
    tmp = cp.with_suffix(".tmp")
    tmp.write_bytes(data)
    os.replace(tmp, cp)
    return data


def prune_thumbs(cache_dir: Path, max_bytes: int = 300 << 20) -> None:
    """오래된 썸네일부터 지워 max_bytes 아래로."""
    if not cache_dir.exists():
        return
    files = [(p.stat().st_atime, p.stat().st_size, p) for p in cache_dir.rglob("*.jpg")]
    total = sum(s for _, s, _ in files)
    for _, s, p in sorted(files):
        if total <= max_bytes:
            break
        try:
            p.unlink()
            total -= s
        except OSError:
            pass


# --------------------------------------------------------------------------- exiftool
def exiftool_binary() -> str | None:
    return os.environ.get("SD2DRIVE_EXIFTOOL") or shutil.which("exiftool")


async def _exiftool(args: list[str], timeout: float = EXIFTOOL_TIMEOUT) -> tuple[int, str, str]:
    exe = exiftool_binary()
    if not exe:
        raise GalleryError("exiftool_missing", "Pi에 exiftool이 없습니다. sudo apt install libimage-exiftool-perl")
    proc = await asyncio.create_subprocess_exec(exe, *args, stdout=asyncio.subprocess.PIPE,
                                                stderr=asyncio.subprocess.PIPE)
    try:
        out, err = await asyncio.wait_for(proc.communicate(), timeout)
    except asyncio.TimeoutError:
        proc.kill()
        await proc.wait()
        raise GalleryError("exiftool_timeout", "exiftool 응답이 없습니다.")
    return proc.returncode, out.decode("utf-8", "replace"), err.decode("utf-8", "replace")


async def read_exif(path: str) -> dict:
    """{"summary": [{key,label,value}], "groups": [{group, tags:[{name, value}]}], "editable": {...}}"""
    code, out, err = await _exiftool(["-j", "-G1", "-a", "-charset", "utf8", "-api", "LargeFileSupport=1", path])
    if code != 0 and not out:
        raise GalleryError("exif_failed", f"EXIF를 읽지 못했습니다: {err.strip()[:200]}")
    try:
        data = json.loads(out)[0]
    except (ValueError, IndexError):
        raise GalleryError("exif_failed", "EXIF 출력을 해석하지 못했습니다.")
    data.pop("SourceFile", None)
    groups: dict[str, list] = {}
    flat: dict[str, str] = {}
    for k, v in data.items():
        g, _, name = k.partition(":") if ":" in k else ("", "", k)
        if isinstance(v, (dict, list)):
            v = json.dumps(v, ensure_ascii=False)
        v = str(v).strip()
        if not v or v.startswith("(Binary data"):
            continue
        groups.setdefault(g or "Other", []).append({"name": name, "value": v})
        flat.setdefault(name, v)            # 같은 이름은 먼저 나온 그룹(주로 EXIF) 값을 쓴다
    summary = [{"key": k, "label": label, "value": flat[k]} for k, label in SUMMARY if flat.get(k)]
    editable = {k: flat.get(k, "") for k in EDITABLE}
    return {"summary": summary,
            "groups": [{"group": g, "tags": t} for g, t in groups.items()],
            "editable": editable, "editable_labels": EDITABLE}


def edit_args(edit: dict | None) -> list[str]:
    """셀렉 사본에 적용할 exiftool 인자. 잘못된 값은 GalleryError. 바꿀 게 없으면 []."""
    if not edit:
        return []
    if not isinstance(edit, dict):
        raise GalleryError("bad_edit", "EXIF 수정 값이 올바르지 않습니다.")
    args: list[str] = []
    shift = edit.get("shift_sec") or 0
    if not isinstance(shift, int) or abs(shift) > 50 * 365 * 86400:
        raise GalleryError("bad_edit", "시각 보정 값이 올바르지 않습니다.")
    if shift:
        sign = "+" if shift > 0 else "-"
        s = abs(shift)
        d, s = divmod(s, 86400)
        h, s = divmod(s, 3600)
        m, s = divmod(s, 60)
        # AllDates = DateTimeOriginal·CreateDate·ModifyDate (MP4 는 QuickTime 시각도)
        args += [f"-AllDates{sign}=0:0:{d} {h}:{m}:{s}",
                 f"-QuickTime:CreateDate{sign}=0:0:{d} {h}:{m}:{s}",
                 f"-QuickTime:MediaCreateDate{sign}=0:0:{d} {h}:{m}:{s}"]
    if edit.get("strip_gps"):
        args += ["-gps:all=", "-xmp:geotag=", "-Keys:GPSCoordinates=", "-UserData:GPSCoordinates="]
    fields = edit.get("set") or {}
    if not isinstance(fields, dict):
        raise GalleryError("bad_edit", "EXIF 필드 값이 올바르지 않습니다.")
    for k, v in fields.items():
        if k not in EDITABLE:
            raise GalleryError("bad_edit", f"바꿀 수 없는 필드입니다: {k}")
        v = "" if v is None else str(v)
        if len(v) > 300 or any(c in v for c in "\r\n\x00"):
            raise GalleryError("bad_edit", f"{EDITABLE[k]} 값이 너무 길거나 줄바꿈이 있습니다.")
        if k == "Rating" and v and not (v.isdigit() and 0 <= int(v) <= 5):
            raise GalleryError("bad_edit", "별점은 0~5입니다.")
        if k == "DateTimeOriginal" and v and not _DATE_RE.match(v):
            raise GalleryError("bad_edit", "촬영 시각은 YYYY:MM:DD HH:MM:SS 형식입니다.")
        if k == "DateTimeOriginal" and v:
            args += [f"-AllDates={v}"]
        else:
            args += [f"-{k}={v}"]
    return args


async def apply_edit(path: str, args: list[str]) -> None:
    """임시 사본(path)에 EXIF 수정. 카드 파일에는 절대 쓰지 않는다 (호출자가 사본 경로를 준다)."""
    if not args:
        return
    code, out, err = await _exiftool(["-overwrite_original", "-P", "-m", "-charset", "utf8", *args, path],
                                     timeout=300)
    if code != 0:
        raise GalleryError("exif_write_failed", f"EXIF를 바꾸지 못했습니다: {(err or out).strip()[:200]}")
