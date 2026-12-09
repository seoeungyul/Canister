"""테스트 공용: 소니 카드 구조를 흉내 낸 픽스처 생성.

※ 실제 a5100 / a7 II 카드 덤프(명세 §14)로 tests/fixtures/ 를 채우면 이 합성 픽스처를 보완할 것.
"""

from __future__ import annotations

import os
import shutil
import sys
import tempfile
import time
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from PIL import Image  # noqa: E402

XML_TEMPLATE = """<?xml version="1.0" encoding="UTF-8"?>
<NonRealTimeMeta xmlns="urn:schemas-professionalDisc:nonRealTimeMeta:ver.2.00" xmlns:lib="urn:schemas-professionalDisc:lib:ver.2.00" lastUpdate="{dt}">
\t<TargetMaterial umidRef="060A2B340101010501010D4313000000"/>
\t<Duration value="300"/>
\t<CreationDate value="{dt}"/>
\t<VideoFormat><VideoRecPort port="DIRECT"/></VideoFormat>
\t<Device manufacturer="{maker}" modelName="{model}" serialNo="4294967295"/>
\t<RecordingMode type="normal" cacheRec="false"/>
</NonRealTimeMeta>
"""


def make_jpeg(path: Path, dt: datetime | None, make: str = "SONY", model: str = "ILCE-7M2",
              color=(200, 100, 50)) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    img = Image.new("RGB", (16, 16), color)
    exif = Image.Exif()
    exif[0x010F] = make
    exif[0x0110] = model
    if dt:
        exif[0x0132] = dt.strftime("%Y:%m:%d %H:%M:%S")
        exif.get_ifd(0x8769)[0x9003] = dt.strftime("%Y:%m:%d %H:%M:%S")
    img.save(path, "JPEG", exif=exif.tobytes())


def make_raw_nopreview(path: Path, dt: datetime, make: str = "SONY", model: str = "ILCE-7M2") -> None:
    """미리보기 JPEG 가 없는 TIFF 컨테이너."""
    path.parent.mkdir(parents=True, exist_ok=True)
    img = Image.new("RGB", (8, 8), (10, 20, 30))
    tmp = path.with_suffix(".tif")
    exif = Image.Exif()
    exif[0x010F] = make
    exif[0x0110] = model
    exif[0x0132] = dt.strftime("%Y:%m:%d %H:%M:%S")
    img.save(tmp, "TIFF", exif=exif)
    os.replace(tmp, path)


def _jpeg_bytes(size=(640, 427), seed: int = 1) -> bytes:
    import io
    img = Image.linear_gradient("L").resize(size).convert("RGB")
    img.putpixel((0, 0), (seed % 256, 0, 0))
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=60)
    return buf.getvalue()


def make_raw(path: Path, dt: datetime, make: str = "SONY", model: str = "ILCE-7M2",
             orientation: int = 1, seed: int = 1) -> bytes:
    """ARW 흉내: IFD0(Make/Model/Orientation/DateTime + JPEGInterchangeFormat 미리보기) + Exif IFD.
    실제 소니 ARW 처럼 미리보기 JPEG 가 IFD0 의 0x0201/0x0202 에 있다. 넣은 JPEG 를 돌려준다."""
    import struct
    path.parent.mkdir(parents=True, exist_ok=True)
    jpeg = _jpeg_bytes(seed=seed)
    ds = dt.strftime("%Y:%m:%d %H:%M:%S").encode() + b"\x00"
    mk, md = make.encode() + b"\x00", model.encode() + b"\x00"
    n0, ne = 7, 1
    ifd0_off = 8
    exif_off = ifd0_off + 2 + n0 * 12 + 4
    data_off = exif_off + 2 + ne * 12 + 4
    blobs, cursor = [], data_off

    def put(b: bytes) -> int:
        nonlocal cursor
        o = cursor
        blobs.append(b)
        cursor += len(b) + (len(b) & 1)
        if len(b) & 1:
            blobs.append(b"\x00")
        return o
    o_mk, o_md, o_dt, o_dto = put(mk), put(md), put(ds), put(ds)
    o_jpg = put(jpeg)

    def ent(tag, typ, cnt, val: int) -> bytes:
        if typ == 3:
            return struct.pack("<HHIHH", tag, typ, cnt, val, 0)
        return struct.pack("<HHII", tag, typ, cnt, val)
    ifd0 = struct.pack("<H", n0) + b"".join([
        ent(0x010F, 2, len(mk), o_mk), ent(0x0110, 2, len(md), o_md), ent(0x0112, 3, 1, orientation),
        ent(0x0132, 2, len(ds), o_dt), ent(0x0201, 4, 1, o_jpg), ent(0x0202, 4, 1, len(jpeg)),
        ent(0x8769, 4, 1, exif_off)]) + struct.pack("<I", 0)
    exif = struct.pack("<H", ne) + ent(0x9003, 2, len(ds), o_dto) + struct.pack("<I", 0)
    path.write_bytes(b"II*\x00" + struct.pack("<I", ifd0_off) + ifd0 + exif + b"".join(blobs))
    return jpeg


def write(path: Path, data: bytes | str, mtime: float | None = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if isinstance(data, str):
        data = data.encode("utf-8")
    path.write_bytes(data)
    if mtime is not None:
        os.utime(path, (mtime, mtime))


def make_sony_card(root: Path, model: str = "ILCE-7M2", maker_xml: str = "Sony") -> dict:
    """a7 II 스타일 카드. 생성한 파일 정보를 돌려준다."""
    dt1 = datetime(2026, 12, 1, 10, 0, 0)
    dt2 = datetime(2026, 11, 15, 9, 30, 0)
    make_jpeg(root / "DCIM/100MSDCF/DSC00001.JPG", dt1, model=model)
    make_raw(root / "DCIM/100MSDCF/DSC00001.ARW", dt1, model=model)
    make_jpeg(root / "DCIM/101MSDCF/DSC00001.JPG", dt2, model=model, color=(1, 2, 3))  # 이름 겹침
    # XAVC S
    write(root / "PRIVATE/M4ROOT/CLIP/C0001.MP4", b"\x00\x00\x00\x18ftypXAVC" + os.urandom(3000))
    write(root / "PRIVATE/M4ROOT/CLIP/C0001M01.XML",
          XML_TEMPLATE.format(dt="2026-12-01T10:05:00+09:00", maker=maker_xml, model=model))
    write(root / "PRIVATE/M4ROOT/MEDIAPRO.XML", "<MediaProfile/>")
    write(root / "PRIVATE/M4ROOT/STATUS.BIN", b"\x01\x02")
    write(root / "PRIVATE/M4ROOT/THMBNL/C0001T01.JPG", b"thumb")
    # AVCHD
    mts_mtime = time.mktime(datetime(2026, 10, 3, 12, 0, 0).timetuple())
    write(root / "PRIVATE/AVCHD/BDMV/STREAM/00000.MTS", os.urandom(2000), mtime=mts_mtime)
    write(root / "PRIVATE/AVCHD/BDMV/INDEX.BDM", b"INDX")
    write(root / "PRIVATE/AVCHD/BDMV/CLIPINF/00000.CPI", b"HDMV")
    # 소니 이미지 DB / 설정
    write(root / "AVF_INFO/AVIN0001.BNP", b"bnp" * 10)
    write(root / "AVF_INFO/AVIN0001.INP", b"inp" * 10)
    write(root / "AVF_INFO/PRV00001.BIN", b"prv" * 10)
    write(root / "PRIVATE/SONY/SONYCARD.IND", b"ind")
    # 기타
    other_mtime = time.mktime(datetime(2026, 9, 9, 9, 9, 9).timetuple())
    write(root / "notes.txt", "memo", mtime=other_mtime)
    return {"dt1": dt1, "dt2": dt2}


class TempDir:
    def __init__(self):
        self.path = Path(tempfile.mkdtemp(prefix="sd2drive-test-"))

    def cleanup(self):
        shutil.rmtree(self.path, ignore_errors=True)


def find_rclone() -> str | None:
    p = os.environ.get("SD2DRIVE_RCLONE")
    if p and os.path.exists(p):
        return p
    return shutil.which("rclone")
