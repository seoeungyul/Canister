"""RAW 내장 미리보기 JPEG 추출 — 확인용 JPG (Drive 에서 RAW 를 열면 느리므로).

RAW 를 현상하지 않는다. TIFF 기반 RAW(ARW/NEF/DNG/CR2/SRW)에 카메라가 넣어 둔
미리보기 JPEG 중 가장 큰 것을 그대로 꺼내고, 원본의 촬영 시각·카메라·회전 정보를
EXIF(APP1)로 붙인다. 재인코딩이 없어서 Pi 3B+ 에서도 장당 수십 ms 수준이다.
같은 입력이면 항상 같은 바이트가 나온다 (재업로드 판단이 흔들리지 않도록).
"""

from __future__ import annotations

import struct
from dataclasses import dataclass

from PIL import Image

RAW_SUFFIXES = {".arw", ".nef", ".dng", ".cr2", ".srw"}

T_COMPRESSION, T_STRIP_OFF, T_STRIP_LEN = 0x0103, 0x0111, 0x0117
T_JPEG_OFF, T_JPEG_LEN = 0x0201, 0x0202
T_SUBIFDS, T_EXIF = 0x014A, 0x8769
T_MAKE, T_MODEL, T_ORIENT, T_DATETIME = 0x010F, 0x0110, 0x0112, 0x0132
T_DTO = 0x9003

MAX_IFDS = 64
MAX_ENTRIES = 1024
MIN_PREVIEW_BYTES = 1_000
MIN_PREVIEW_EDGE = 400              # 긴 변이 이보다 작으면 썸네일(160x120)뿐 → 미리보기 없음으로 본다
TYPE_SIZE = {1: 1, 2: 1, 3: 2, 4: 4, 5: 8, 7: 1, 9: 4, 10: 8, 13: 4}


@dataclass
class RawInfo:
    make: str | None = None
    model: str | None = None
    orientation: int | None = None
    datetime: str | None = None             # "YYYY:MM:DD HH:MM:SS"
    datetime_original: str | None = None


class _Tiff:
    def __init__(self, f, size: int):
        self.f = f
        self.size = size
        head = f.read(8)
        if len(head) < 8 or head[:2] not in (b"II", b"MM"):
            raise ValueError("TIFF 아님")
        self.e = "<" if head[:2] == b"II" else ">"
        self.first = struct.unpack(self.e + "I", head[4:8])[0]

    def read_ifd(self, off: int) -> tuple[dict, int]:
        if off <= 0 or off + 2 > self.size:
            return {}, 0
        self.f.seek(off)
        (n,) = struct.unpack(self.e + "H", self.f.read(2))
        n = min(n, MAX_ENTRIES)
        raw = self.f.read(n * 12 + 4)
        entries = {}
        for i in range(min(n, len(raw) // 12)):
            tag, typ, cnt = struct.unpack_from(self.e + "HHI", raw, i * 12)
            entries[tag] = (typ, cnt, raw[i * 12 + 8:i * 12 + 12])
        nxt = struct.unpack_from(self.e + "I", raw, n * 12)[0] if len(raw) >= n * 12 + 4 else 0
        return entries, nxt

    def _data(self, entry) -> bytes:
        typ, cnt, val = entry
        size = TYPE_SIZE.get(typ, 1) * cnt
        if size <= 4:
            return val[:size]
        (ptr,) = struct.unpack(self.e + "I", val)
        if ptr + size > self.size or size > 1 << 20:
            return b""
        self.f.seek(ptr)
        return self.f.read(size)

    def ints(self, entry) -> list[int]:
        typ, cnt, _ = entry
        data = self._data(entry)
        fmt = {3: "H", 4: "I", 13: "I", 9: "i"}.get(typ)
        if not fmt:
            return []
        n = min(cnt, len(data) // struct.calcsize(fmt))
        return list(struct.unpack(self.e + fmt * n, data[:n * struct.calcsize(fmt)]))

    def text(self, entry) -> str | None:
        if entry[0] != 2:
            return None
        s = self._data(entry).split(b"\x00")[0].decode("ascii", "replace").strip()
        return s or None


def _jpeg_size(head: bytes) -> tuple[int, int] | None:
    """SOF 에서 (가로, 세로). 기본/점진적 JPEG 만 (DNG 의 무손실 JPEG(SOF3) 원본 데이터는 제외)."""
    if head[:2] != b"\xff\xd8":
        return None
    i = 2
    while i + 4 <= len(head):
        if head[i] != 0xFF:
            return None
        marker = head[i + 1]
        if marker in (0xD8, 0x01) or 0xD0 <= marker <= 0xD7:
            i += 2
            continue
        (seglen,) = struct.unpack(">H", head[i + 2:i + 4])
        if marker in (0xC0, 0xC1, 0xC2):
            if i + 9 > len(head):
                return None
            h, w = struct.unpack(">HH", head[i + 5:i + 9])
            return w, h
        if marker in (0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF, 0xDA):
            return None
        i += 2 + seglen
    return None


def scan(path: str) -> tuple[RawInfo, list[tuple[int, int, int]]]:
    """(메타데이터, [(픽셀 수, 오프셋, 길이)]) — 미리보기 후보는 큰 것부터."""
    info = RawInfo()
    cands: list[tuple[int, int, int]] = []
    with open(path, "rb") as f:
        f.seek(0, 2)
        size = f.tell()
        f.seek(0)
        t = _Tiff(f, size)
        todo, seen = [t.first], set()
        first = True
        while todo and len(seen) < MAX_IFDS:
            off = todo.pop(0)
            if off in seen or off <= 0:
                continue
            seen.add(off)
            ent, nxt = t.read_ifd(off)
            if first:
                first = False
                info.make = t.text(ent[T_MAKE]) if T_MAKE in ent else None
                info.model = t.text(ent[T_MODEL]) if T_MODEL in ent else None
                info.datetime = t.text(ent[T_DATETIME]) if T_DATETIME in ent else None
                if T_ORIENT in ent:
                    o = t.ints(ent[T_ORIENT])
                    info.orientation = o[0] if o and 1 <= o[0] <= 8 else None
                if T_EXIF in ent:
                    ex = t.ints(ent[T_EXIF])
                    if ex:
                        exif, _ = t.read_ifd(ex[0])
                        if T_DTO in exif:
                            info.datetime_original = t.text(exif[T_DTO])
            if nxt:
                todo.append(nxt)
            if T_SUBIFDS in ent:
                todo.extend(t.ints(ent[T_SUBIFDS]))
            pairs = []
            if T_JPEG_OFF in ent and T_JPEG_LEN in ent:
                a, b = t.ints(ent[T_JPEG_OFF]), t.ints(ent[T_JPEG_LEN])
                if a and b:
                    pairs.append((a[0], b[0]))
            if T_COMPRESSION in ent and T_STRIP_OFF in ent and T_STRIP_LEN in ent:
                comp = t.ints(ent[T_COMPRESSION])
                so, sl = t.ints(ent[T_STRIP_OFF]), t.ints(ent[T_STRIP_LEN])
                if comp and comp[0] in (6, 7) and len(so) == 1 and len(sl) == 1:
                    pairs.append((so[0], sl[0]))
            for o, n in pairs:
                if n < MIN_PREVIEW_BYTES or o <= 0 or o + n > size:
                    continue
                f.seek(o)
                dims = _jpeg_size(f.read(min(n, 65536)))
                if dims and max(dims) >= MIN_PREVIEW_EDGE:
                    cands.append((dims[0] * dims[1], o, n))
    cands.sort(reverse=True)
    return info, cands


def _exif_app1(info: RawInfo) -> bytes:
    ex = Image.Exif()
    if info.make:
        ex[T_MAKE] = info.make
    if info.model:
        ex[T_MODEL] = info.model
    if info.orientation:
        ex[T_ORIENT] = info.orientation
    dt = info.datetime_original or info.datetime
    if info.datetime:
        ex[T_DATETIME] = info.datetime
    if dt:
        ex.get_ifd(T_EXIF)[T_DTO] = dt
    data = ex.tobytes()
    if not data.startswith(b"Exif\x00\x00"):
        data = b"Exif\x00\x00" + data
    return b"\xff\xe1" + struct.pack(">H", len(data) + 2) + data


def _strip_exif(jpeg: bytes) -> bytes:
    """기존 APP1(Exif) 세그먼트를 뺀다 (우리가 넣는 EXIF 하나만 남도록)."""
    out = [jpeg[:2]]
    i = 2
    while i + 4 <= len(jpeg) and jpeg[i] == 0xFF:
        marker = jpeg[i + 1]
        if marker == 0xDA:          # SOS 부터는 그대로
            break
        (seglen,) = struct.unpack(">H", jpeg[i + 2:i + 4])
        seg = jpeg[i:i + 2 + seglen]
        if not (marker == 0xE1 and seg[4:10] == b"Exif\x00\x00"):
            out.append(seg)
        i += 2 + seglen
    out.append(jpeg[i:])
    return b"".join(out)


def extract(path: str) -> bytes | None:
    """미리보기 JPEG 바이트 (EXIF 포함). 없으면 None."""
    try:
        info, cands = scan(path)
    except (OSError, ValueError, struct.error):
        return None
    if not cands:
        return None
    _, off, n = cands[0]
    with open(path, "rb") as f:
        f.seek(off)
        jpeg = f.read(n)
    end = jpeg.rfind(b"\xff\xd9")
    if end > 0:
        jpeg = jpeg[:end + 2]       # 뒤에 붙은 패딩 제거
    body = _strip_exif(jpeg)
    return body[:2] + _exif_app1(info) + body[2:]


def preview_name(raw_name: str) -> str:
    stem = raw_name.rsplit(".", 1)[0]
    return stem + ".JPG"
