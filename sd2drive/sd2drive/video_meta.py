"""XAVC S 사이드카 XML(*M01.XML) 파싱 (명세 §6.4).

소니 NonRealTimeMeta 형식(예상):
  <NonRealTimeMeta xmlns="urn:schemas-professionalDisc:nonRealTimeMeta:ver.2.00" ...>
    <CreationDate value="2015-03-14T12:34:56+09:00"/>
    <Device manufacturer="Sony" modelName="ILCE-7M2" serialNo="..."/>
네임스페이스 버전에 의존하지 않도록 로컬 이름으로 찾는다.
※ 실제 a5100 / a7 II 카드의 XML 로 확인해야 한다 (명세 §14). tests/fixtures 에 실물 XML 을 추가할 것.
"""

from __future__ import annotations

import re
import xml.etree.ElementTree as ET
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

MAX_XML_BYTES = 1 << 20     # 사이드카는 수 KB. 이보다 크면 비정상으로 본다.


@dataclass
class VideoMeta:
    created: datetime | None = None     # 촬영 현지 시각 (EXIF 와 같은 '벽시계' 기준)
    maker: str | None = None
    model: str | None = None


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def parse_datetime(value: str) -> datetime | None:
    """ISO 8601 → 시간대 정보를 떼어낸 현지 시각. EXIF DateTimeOriginal 과 같은 기준이 된다."""
    value = (value or "").strip()
    if not value:
        return None
    m = re.match(r"^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2}):(\d{2})", value)
    if not m:
        return None
    try:
        return datetime(*map(int, m.groups()))
    except ValueError:
        return None


def parse_sidecar_bytes(data: bytes) -> VideoMeta:
    meta = VideoMeta()
    if len(data) > MAX_XML_BYTES:
        return meta
    # 엔티티 확장 공격 방지: DTD 가 있으면 신뢰하지 않는다 (카메라 XML 에는 DTD 가 없다)
    head = data[:4096].upper()
    if b"<!DOCTYPE" in head or b"<!ENTITY" in data.upper():
        return meta
    try:
        root = ET.fromstring(data)
    except ET.ParseError:
        return meta
    for el in root.iter():
        name = _local(el.tag)
        if name == "CreationDate" and meta.created is None:
            meta.created = parse_datetime(el.get("value") or (el.text or ""))
        elif name == "Device" and meta.model is None:
            meta.maker = (el.get("manufacturer") or "").strip() or None
            meta.model = (el.get("modelName") or "").strip() or None
    return meta


def parse_sidecar(path: Path) -> VideoMeta:
    try:
        with open(path, "rb") as f:
            data = f.read(MAX_XML_BYTES + 1)
    except OSError:
        return VideoMeta()
    return parse_sidecar_bytes(data)
