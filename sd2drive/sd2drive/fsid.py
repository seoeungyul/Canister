"""파일시스템 UUID(볼륨 일련번호)가 없는 카드에 줄 고정 ID.

일부 카메라는 exFAT 볼륨 일련번호를 0 으로 포맷한다. 그러면 udev 에 UUID 가 없어서
모든 카드가 같은 ID 를 받고, 업로드 이력과 백업 상태가 카드끼리 섞인다.

그래서 카드에서 읽기만 해서 지문을 만든다:
- exFAT 부트 섹터의 배치 정보(볼륨 길이, FAT 위치, 클러스터 수 등)
- 루트 폴더에서 가장 먼저 만들어진 항목 몇 개(DCIM, PRIVATE 등)의 이름과 생성 시각(10ms 단위)

생성 시각은 카메라가 포맷하면서 폴더를 만들 때 정해지므로 카드마다 다르고,
사진을 찍거나 지워도 바뀌지 않는다. 나중에 생긴 폴더는 더 늦은 시각이라 지문에 끼지 않는다.
카드를 다시 포맷하면 새 카드로 본다(맞는 동작).
"""
from __future__ import annotations

import hashlib
import logging
import struct

log = logging.getLogger(__name__)

OLDEST_N = 3            # 지문에 쓰는 루트 항목 수 (가장 오래된 것부터)
MAX_ROOT_BYTES = 1 << 20


def _read(dev, off: int, n: int) -> bytes:
    dev.seek(off)
    return dev.read(n)


def exfat_fingerprint(dev) -> str | None:
    """열린 장치(또는 이미지)에서 exFAT 지문. exFAT 가 아니거나 못 읽으면 None."""
    bs = _read(dev, 0, 512)
    if len(bs) < 512 or bs[3:11] != b"EXFAT   ":
        return None
    vol_len, = struct.unpack_from("<Q", bs, 72)
    fat_off, fat_len, heap_off, clusters, root_cl = struct.unpack_from("<IIIII", bs, 80)
    serial, = struct.unpack_from("<I", bs, 100)
    sec_shift, clu_shift = bs[108], bs[109]
    if not (9 <= sec_shift <= 12) or clu_shift > 25 or root_cl < 2:
        return None
    sector = 1 << sec_shift
    cluster = sector << clu_shift

    root = _read(dev, (heap_off + (root_cl - 2) * (1 << clu_shift)) * sector, min(cluster, MAX_ROOT_BYTES))
    entries = []        # (생성 시각, 10ms, utc, 이름)
    i = 0
    while i + 32 <= len(root):
        t = root[i]
        if t == 0x00:
            break                       # 끝
        if t == 0x85:                   # 파일/폴더 항목
            sec_count = root[i + 1]
            created, = struct.unpack_from("<I", root, i + 8)
            ms10, utc = root[i + 20], root[i + 22]
            name = ""
            for k in range(1, sec_count + 1):
                j = i + 32 * k
                if j + 32 > len(root):
                    break
                if root[j] == 0xC1:     # 이름 조각 (UTF-16LE 15자)
                    name += root[j + 2:j + 32].decode("utf-16-le", "ignore")
            entries.append((created, ms10, utc, name.rstrip("\x00")))
            i += 32 * (sec_count + 1)
            continue
        i += 32
    entries.sort()
    h = hashlib.sha1()
    h.update(struct.pack("<QIIIIII", vol_len, fat_off, fat_len, heap_off, clusters, root_cl, serial))
    for e in entries[:OLDEST_N]:
        h.update(repr(e).encode())
    return h.hexdigest()[:8].upper()


def fingerprint(node: str, fs: str) -> str | None:
    """장치 노드에서 지문을 읽는다. 실패하면 None (호출한 쪽이 예전 방식으로)."""
    if fs != "exfat":
        return None
    try:
        with open(node, "rb", buffering=0) as dev:
            fp = exfat_fingerprint(dev)
    except OSError as e:
        log.warning("카드 지문을 읽지 못함 (%s): %s", node, e)
        return None
    return f"X-{fp}" if fp else None
