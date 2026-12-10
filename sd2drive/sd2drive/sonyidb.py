"""소니 사진 DB(AVF_INFO/AVIN0001.INP) 읽기·항목 삭제 시제품.

A5000 스냅샷(samples/)에서 관찰한 동작만 재현한다. 자세한 근거는 NOTES.md.
빅엔디언. 노드 128바이트, 레코드는 노드 +0x0E부터 +0x14의 길이만큼, 참조 r의 노드는 0x4000 + (r-1)*0x80.
시각은 1972-01-01 UTC 기준 초(= 유닉스초 - 730일).
"""
from __future__ import annotations

import struct
import time

NODE0 = 0x4000
NODE = 0x80
EPOCH_OFFSET = 730 * 86400

T_FILE = 0x0072
T_LIST = 0x01C8
T_COUNT = 0x3900
T_VIDEO = 0x00E4        # 동영상 노드 (경로 앞 바이트 03 = PRIVATE/M4ROOT 기준, 예: CLIP/C0001.MP4)

BITMAP_NODE = 0x86      # 할당 비트맵이 시작하는 노드 참조 (오프셋 0x8280)
BITMAP_FIRST = 0x24     # 첫 비트맵 노드에서 데이터가 시작하는 위치
BITMAP_NEXT = 0x0E      # 이어지는 비트맵 노드의 데이터 시작 위치
HDR_TS = 0x1A
HDR_MAXREF = 0xC0


def u16(b, o):
    return struct.unpack_from(">H", b, o)[0]


def u32(b, o):
    return struct.unpack_from(">I", b, o)[0]


def now_ts() -> int:
    return int(time.time()) - EPOCH_OFFSET


class AvIndex:
    def __init__(self, data: bytes):
        self.b = bytearray(data)

    # ---- 노드 ----
    def off(self, ref: int) -> int:
        return NODE0 + (ref - 1) * NODE

    def flag(self, ref):
        return self.b[self.off(ref)]

    def ntype(self, ref):
        return u16(self.b, self.off(ref) + 0x10)

    def nlen(self, ref):
        return u16(self.b, self.off(ref) + 0x14)

    def parent(self, ref):
        return u16(self.b, self.off(ref) + 0x1A)

    def nrefs(self):
        return (len(self.b) - NODE0) // NODE

    # 경로 앞 바이트(+0x44) = 기준 폴더 코드 (헤더 0x88~ 폴더 표)
    BASES = {1: "MP_ROOT", 2: "DCIM", 3: "PRIVATE/M4ROOT", 4: "AUDIO"}

    def entries(self):
        """사용 중인 모든 미디어 노드: {카드 루트 기준 경로: 참조}"""
        out = {}
        for r in range(1, self.nrefs() + 1):
            o = self.off(r)
            if self.b[o] != 1 or u16(self.b, o + 0x10) not in (T_FILE, T_VIDEO):
                continue
            p = self.b[o + 0x45:o + 0x80].split(b"\0", 1)[0]
            base = self.BASES.get(self.b[o + 0x44])
            if b"/" in p and base:
                out[base + "/" + p.decode("ascii", "replace")] = r
        return out

    def files(self):
        """DCIM 사진: {DCIM 기준 경로: 참조}"""
        return {k[5:]: r for k, r in self.entries().items()
                if k.startswith("DCIM/") and self.ntype(r) == T_FILE}

    def videos(self):
        """DCIM 밖 항목(동영상): {카드 루트 기준 경로: 참조}
        예: PRIVATE/M4ROOT/CLIP/C0001.MP4(M2, 노드 0x00E4), MP_ROOT/100ANV01/MAH00001.MP4(A5000, 노드 0x0072)"""
        return {k: r for k, r in self.entries().items()
                if not k.startswith("DCIM/") or self.ntype(r) != T_FILE}

    def link(self, ref):
        """파일 노드의 마지막 하위 레코드(000a 010x 0000 <ref>)가 가리키는 짝 노드"""
        o = self.off(ref)
        return u32(self.b, o + 0x0E + self.nlen(ref) - 4)

    # ---- 레코드 (여러 노드에 걸칠 수 있음) ----
    # 레코드는 참조 r부터 이어지는 노드들의 +0x0E~+0x80(114바이트)을 이어 붙인 것.
    # 레코드 기준 오프셋 = 노드 기준 오프셋 - 0x0E.
    SEG = NODE - 0x0E

    def rec_read(self, ref):
        n = -(-self.nlen(ref) // self.SEG)
        return bytearray(b"".join(self.b[self.off(ref + i) + 0x0E:self.off(ref + i) + NODE] for i in range(n)))

    def rec_write(self, ref, rec):
        for i in range(len(rec) // self.SEG):
            o = self.off(ref + i) + 0x0E
            self.b[o:o + self.SEG] = rec[i * self.SEG:(i + 1) * self.SEG]

    def children(self, ref, sub):
        """노드 기준 +sub에 길이, +sub+6부터 u32 참조가 있는 자식 목록"""
        rec = self.rec_read(ref)
        s = sub - 0x0E
        n = (u16(rec, s) - 8) // 4
        return [u32(rec, s + 6 + 4 * i) for i in range(n)]

    def list_children(self, ref):
        return self.children(ref, 0x28)

    def _remove_child(self, ref, sub, child, ts):
        """자식 목록에서 child를 뺀다. 남은 자식 수를 돌려준다."""
        rec = self.rec_read(ref)
        s = sub - 0x0E
        n = (u16(rec, s) - 8) // 4
        kids = [u32(rec, s + 6 + 4 * i) for i in range(n)]
        pos = s + 6 + 4 * kids.index(child)
        end = u16(rec, 0x06)
        # 카메라는 뒤를 4바이트 당기고 마지막 4바이트는 그대로 남긴다
        rec[pos:end - 4] = rec[pos + 4:end]
        struct.pack_into(">H", rec, 0x06, end - 4)
        struct.pack_into(">H", rec, s, u16(rec, s) - 4)
        struct.pack_into(">I", rec, 0x22 - 0x0E, ts)
        self.rec_write(ref, rec)
        return n - 1

    def list_remove(self, lref, child, ts):
        """목록 lref에서 child를 빼고 카운트 노드 수를 줄인다. 목록이 비면 True."""
        left = self._remove_child(lref, 0x28, child, ts)
        cref = self.parent(lref)
        co = self.off(cref)
        if self.ntype(cref) == T_COUNT:
            struct.pack_into(">H", self.b, co + 0x30, u16(self.b, co + 0x30) - 1)
        return left == 0

    def free_list(self, lref, ts):
        """빈 목록 해제: 카운트 노드에서 참조를 빼고, 목록 노드와 뒤의 예비 노드(최대 3개)를 비운다."""
        parent = self.parent(lref)
        self._remove_child(parent, 0x34, lref, ts)
        self.freed_lists.append((lref, parent))
        block = [lref]
        r = lref + 1
        while len(block) < 4 and self.flag(r) == 2:
            block.append(r)
            r += 1
        for r in block:
            self.b[self.off(r)] = 0
            self.bit_clear(r)

    # ---- 비트맵 ----
    def _bit_pos(self, ref):
        bit = ref - 1
        first = NODE - BITMAP_FIRST   # 첫 노드 데이터 바이트 수 (0x24~0x80 = 92)
        nb = bit // 8
        if nb < first:
            return self.off(BITMAP_NODE) + BITMAP_FIRST + nb, bit % 8
        nb -= first
        per = NODE - BITMAP_NEXT
        return self.off(BITMAP_NODE + 1 + nb // per) + BITMAP_NEXT + nb % per, bit % 8

    def bit(self, ref):
        o, k = self._bit_pos(ref)
        return (self.b[o] >> (7 - k)) & 1

    def bit_clear(self, ref):
        o, k = self._bit_pos(ref)
        self.b[o] &= ~(0x80 >> k) & 0xFF

    # ---- 삭제 ----
    def link_type(self, ref):
        """링크 하위 레코드 종류: 0x0104 = 주 항목(PRV가 가리킴), 0x0105 = 보조 항목"""
        o = self.off(ref)
        return u16(self.b, o + 0x0E + self.nlen(ref) - 6)

    def pair(self, path: str):
        """경로가 속한 사진의 (보조 항목, 주 항목) 참조.
        A5000 RAW만: ARW 경로 노드(0105) + 경로 없는 짝 노드(0104).
        A7M2 RAW+JPEG: ARW(0105) + JPG(0104)."""
        r = self.files()[path]
        m = self.link(r)
        return (r, m) if self.link_type(r) == 0x0105 else (m, r)

    def paths_of(self, path: str):
        """같은 사진에 속한 경로 전부 (함께 지워야 하는 파일)"""
        inv = {v: k for k, v in self.files().items()}
        return [inv[r] for r in self.pair(path) if r in inv]

    def delete(self, path: str, ts: int | None = None):
        """사진 하나(RAW+JPEG면 두 파일 모두)를 DB에서 지운다. PRV용 주 항목 참조를 돌려준다."""
        ts = now_ts() if ts is None else ts
        fref, cref = self.pair(path)
        emptied = [self.parent(ref) for ref in (fref, cref)
                   if self.list_remove(self.parent(ref), ref, ts)]
        self.freed_lists = []
        for lref in emptied:
            self.free_list(lref, ts)
        # 경로 노드: 링크 레코드(10바이트) 통째로 제거
        fo = self.off(fref)
        self.b[fo] = 0
        struct.pack_into(">H", self.b, fo + 0x14, self.nlen(fref) - 0x0A)
        # 짝 노드: 링크 레코드를 10→6바이트로 줄임
        co = self.off(cref)
        self.b[co] = 0
        sub = co + 0x0E + self.nlen(cref) - 8
        struct.pack_into(">H", self.b, sub, 0x06)
        struct.pack_into(">H", self.b, co + 0x14, self.nlen(cref) - 4)
        for ref in (fref, cref):
            self.bit_clear(ref)
        maxref = u16(self.b, HDR_MAXREF)
        while maxref > 1 and not self.bit(maxref):
            maxref -= 1
        struct.pack_into(">H", self.b, HDR_MAXREF, maxref)
        struct.pack_into(">I", self.b, HDR_TS, ts)
        return cref


    # ---- 짝 없는 항목 삭제 (JPG만 사진, A5000 MP4, M2 동영상) ----
    def subrecords(self, ref):
        """레코드 끝의 하위 레코드들 [(레코드 기준 위치, 길이, 종류)]. 형식: [u16 0][u16 길이][u16 종류]..."""
        rec = self.rec_read(ref)
        end = u16(rec, 0x06)
        p = rec.find(b"\x00\x08\x01\x22\x02\x1c", 0x30) + 6
        out = []
        while 0 < p and p + 6 <= end:
            ln = u16(rec, p + 2)
            if ln < 6:
                break
            out.append((p, ln, u16(rec, p + 4)))
            p += ln
        return out

    def _free_block(self, ref, limit):
        """노드 ref와 뒤따르는 예비 노드(플래그 02, 최대 limit개)를 비운다."""
        block = [ref]
        r = ref + 1
        while len(block) <= limit and self.flag(r) == 2:
            block.append(r)
            r += 1
        for r in block:
            self.b[self.off(r)] = 0
            self.bit_clear(r)

    def delete_single(self, ref, ts):
        """짝 없는 항목 하나를 지운다 (JPG만 사진, A5000 MP4: 노드 0x0072 / M2 동영상: 노드 0x00E4)."""
        self.freed_lists = []
        lref = self.parent(ref)
        if self.list_remove(lref, ref, ts):
            self.free_list(lref, ts)
        nodes = -(-self.nlen(ref) // self.SEG)
        if self.ntype(ref) == T_VIDEO:
            rec = self.rec_read(ref)
            end = u16(rec, 0x06)
            subs = self.subrecords(ref)
            # 0x0129 하위 레코드(촬영 정보)는 통째로 빼고, 0x0101 자식 목록(메타 노드)은 참조 4바이트를 줄인다
            for p, ln, typ in reversed(subs):
                if typ == 0x0129:
                    rec[p:end - ln] = rec[p + ln:end]
                    end -= ln
            for p, ln, typ in self.subrecords_from(rec, end):
                if typ == 0x0101:
                    child = u32(rec, p + ln - 4)
                    struct.pack_into(">H", rec, p + 2, ln - 4)
                    end -= 4
                    self._free_block(child, 7)
            struct.pack_into(">H", rec, 0x06, end)
            self.rec_write(ref, rec)
        for i in range(nodes):
            self.b[self.off(ref + i)] = 0
            self.bit_clear(ref + i)
        maxref = u16(self.b, HDR_MAXREF)
        while maxref > 1 and not self.bit(maxref):
            maxref -= 1
        struct.pack_into(">H", self.b, HDR_MAXREF, maxref)
        struct.pack_into(">I", self.b, HDR_TS, ts)

    @staticmethod
    def subrecords_from(rec, end):
        p = rec.find(b"\x00\x08\x01\x22\x02\x1c", 0x30) + 6
        out = []
        while 0 < p and p + 6 <= end:
            ln = u16(rec, p + 2)
            if ln < 6:
                break
            out.append((p, ln, u16(rec, p + 4)))
            p += ln
        return out


def _dt(ts):
    """1972 기준 초 → (년, 월, 일, 시, 분, 초)"""
    t = time.gmtime(ts + EPOCH_OFFSET)
    return t.tm_year, t.tm_mon, t.tm_mday, t.tm_hour, t.tm_min, t.tm_sec


class Prv:
    """AVF_INFO/PRV00001.BIN (리틀엔디언).

    0x00 사진 수, 0x16 수정 시각(UTC, INP 헤더 시각과 같음), 0x20 배치 버전, 0x28 가장 최근 사진의 현지 시각,
    0x34 날짜 그룹 수, 0x38 마지막 그룹 사진 수. 버전별로 다른 필드는 LAYOUT.
    0x200부터 사진당 32바이트 레코드 [id, 현지 ts, 짝 노드 참조, 순번, 0, tz분, ...],
    바로 뒤에 8바이트 색인 [04, 그룹 첫 항목이면 0 아니면 1, 그룹 번호 u16, 짝 노드 참조 u32] (시간순).
    """
    REC = 0x200
    # 배치 버전(0x20)별 필드 위치: 최근 날짜 목록, 최근 시각(tz), 작업 코드, 사진 수
    LAYOUT = {
        6: dict(list=0xB8, recent=0xEC, op=0xF8, count=0xFC),   # A5000에서 만든 카드
        7: dict(list=0xC8, recent=0x108, op=0x114, count=0x118),  # A7M2에서 만든 카드
    }

    def __init__(self, data: bytes):
        self.b = bytearray(data)

    def version(self):
        return struct.unpack_from("<I", self.b, 0x20)[0]

    def layout(self):
        return self.LAYOUT[self.version()]

    def count(self):
        return struct.unpack_from("<I", self.b, 0)[0]

    def records(self):
        n = self.count()
        return [bytes(self.b[self.REC + 32 * i:self.REC + 32 * (i + 1)]) for i in range(n)]

    def index(self):
        n = self.count()
        base = self.REC + 32 * n
        return [struct.unpack_from("<BBHI", self.b, base + 8 * i) for i in range(n)]

    def can_update(self, cref: int, has_videos: bool) -> bool:
        """이 PRV를 안전하게 고칠 수 있는지. 카메라는 화면 표시에 PRV를 쓰지 않고
        (다른 바디가 찍으면 PRV는 그대로 둠, 어긋나도 오류 없음) 고치지 못하면 그대로 두면 된다."""
        if self.version() not in self.LAYOUT or has_videos:
            return False   # 모르는 배치, 또는 동영상 항목이 섞인 색인(그룹 규칙이 다름)
        if struct.unpack_from("<I", self.b, self.layout()["count"])[0] != self.count():
            return False
        return any(struct.unpack_from("<I", r, 8)[0] == cref for r in self.records())

    def delete(self, cref: int, ts: int, freed_lists=(), inp: "AvIndex | None" = None):
        recs = self.records()
        idx = self.index()
        n = len(recs)
        k = next(i for i, r in enumerate(recs) if struct.unpack_from("<I", r, 8)[0] == cref)
        recs.pop(k)
        # 색인: 항목 제거 후 그룹 첫 표시와 번호 다시 매김
        groups = []
        for e in idx:
            if e[3] == cref:
                continue
            if e[1] == 0 or not groups or groups[-1][0] != e[2]:
                groups.append([e[2], []])
            groups[-1][1].append(e)
        new_idx = []
        for g, (_, es) in enumerate(groups, 1):
            for j, e in enumerate(es):
                new_idx.append((e[0], 0 if j == 0 else 1, g, e[3]))
        # 쓰기: 레코드를 당기고 색인을 바로 뒤에 둔다. 그 뒤 옛 바이트는 카메라처럼 그대로 둔다
        o = self.REC
        for r in recs:
            self.b[o:o + 32] = r
            o += 32
        for e in new_idx:
            struct.pack_into("<BBHI", self.b, o, *e)
            o += 8
        L = self.layout()
        m = n - 1
        struct.pack_into("<I", self.b, 0x00, m)
        struct.pack_into("<I", self.b, L["count"], m)
        struct.pack_into("<I", self.b, 0x34, len(groups))
        struct.pack_into("<I", self.b, 0x38, len(groups[-1][1]) if groups else 0)
        y, mo, d, h, mi, s = _dt(ts)
        struct.pack_into("<HBBBBB", self.b, 0x16, y, mo, d, h, mi, s)
        rc = L["recent"]
        if recs:
            lt = max(struct.unpack_from("<I", r, 4)[0] for r in recs)
            y, mo, d, h, mi, s = _dt(lt)
            struct.pack_into("<HBBBBB", self.b, 0x2A, y, mo, d, h, mi, s)
            struct.pack_into("<HBBBB", self.b, rc + 2, y, mo, d, h, mi)
            struct.pack_into("<I", self.b, rc + 8, s)
        else:
            # 마지막 사진: 카메라는 최근 사진 시각(0x28~0x31과 recent~recent+0x0B)을 0으로 지운다
            self.b[0x28:0x32] = bytes(10)
            self.b[rc:rc + 12] = bytes(12)
        # 최근 날짜 목록이 해제되면 남은 마지막 목록으로 (없으면 0)
        cur = struct.unpack_from("<I", self.b, L["list"])[0]
        for lref, parent in freed_lists:
            if lref == cur:
                rest = inp.children(parent, 0x34) if inp is not None else []
                struct.pack_into("<I", self.b, L["list"], rest[-1] if rest else 0)
        struct.pack_into("<I", self.b, L["op"], 3)


def _group(a: "AvIndex", key: str):
    """항목(카드 루트 기준 경로)이 속한 한 장(한 개)의 경로 전부. RAW+JPEG/RAW만은 짝, 나머지는 단독."""
    ents = a.entries()
    r = ents[key]
    if key.startswith("DCIM/") and a.ntype(r) == T_FILE and a.link_type(r) in (0x0104, 0x0105):
        return ["DCIM/" + p for p in a.paths_of(key[5:])]
    return [key]


def delete_entry(avf_dir, key: str, ts: int | None = None):
    """AVF_INFO의 INP·BNP(·PRV)에서 한 장(또는 동영상 하나)을 지운다. 파일 자체는 지우지 않는다.
    key는 카드 루트 기준 경로 (DCIM/…, MP_ROOT/…, PRIVATE/M4ROOT/…). 예전 형식(DCIM 기준)도 받는다.
    RAW+JPEG면 두 파일 항목이 함께 빠진다."""
    import os
    ts = now_ts() if ts is None else ts
    inp = os.path.join(avf_dir, "AVIN0001.INP")
    prv = os.path.join(avf_dir, "PRV00001.BIN")
    a = AvIndex(open(inp, "rb").read())
    p = Prv(open(prv, "rb").read()) if os.path.isfile(prv) else None
    ents = a.entries()
    if key not in ents:
        key = "DCIM/" + key
    r = ents[key]
    has_videos = bool(a.videos())
    if key.startswith("DCIM/") and a.ntype(r) == T_FILE and a.link_type(r) in (0x0104, 0x0105):
        main = a.delete(key[5:], ts)
    else:
        a.delete_single(r, ts)
        main = r
    outs = [("AVIN0001.INP", a.b), ("AVIN0001.BNP", a.b)]
    if p is not None and p.can_update(main, has_videos):
        p.delete(main, ts, a.freed_lists, a)
        outs.append(("PRV00001.BIN", p.b))
    for name, data in outs:
        with open(os.path.join(avf_dir, name), "r+b") as fh:
            fh.write(data)
            fh.flush()
            os.fsync(fh.fileno())


delete_photo = delete_entry   # 예전 이름


class PlanError(Exception):
    pass


def _load(card_root):
    import os
    avf = os.path.join(card_root, "AVF_INFO")
    if not os.path.isfile(os.path.join(avf, "AVIN0001.INP")):
        return None
    inp = open(os.path.join(avf, "AVIN0001.INP"), "rb").read()
    if inp != open(os.path.join(avf, "AVIN0001.BNP"), "rb").read():
        raise PlanError("AVIN0001.INP와 BNP가 다름")
    return AvIndex(inp)


def status(card_root):
    """카드의 DB 상태. orphans: 카드에 파일이 없어 카메라에 "?"로 보이는 항목 중 정리할 수 있는 것(대표 경로),
    partial: RAW+JPEG 중 한쪽만 없어져 정리할 수 없는 것 [(없는 경로, 남은 경로)]."""
    import os
    a = _load(card_root)
    if a is None:
        return {"orphans": [], "partial": []}
    have = lambda k: os.path.isfile(os.path.join(card_root, k))
    orphans, partial, seen = [], [], set()
    for k in sorted(a.entries()):
        if k in seen:
            continue
        g = _group(a, k)
        seen.update(g)
        gone = [x for x in g if not have(x)]
        if gone and len(gone) == len(g):
            orphans.append(g[0])
        elif gone:
            partial.append((gone, [x for x in g if x not in gone]))
    return {"orphans": orphans, "partial": partial}


def plan(card_root, delete_rel: list[str], cleanup: bool = True):
    """지울 파일(카드 루트 기준, 예: DCIM/100MSDCF/DSC00001.ARW, PRIVATE/M4ROOT/CLIP/C0001.MP4) 목록을 받아
    DB에서 뺄 항목(카드 루트 기준 대표 경로) 목록을 돌려준다. 아무것도 쓰지 않는다. 안 되면 PlanError.

    - AVF_INFO가 없으면 []
    - INP와 BNP가 다르면 거부
    - RAW+JPEG 중 한 파일만 지우려 하면 거부 (짝이 이미 카드에 없으면 함께 뺀다)
    - cleanup=True면 카드에 파일이 없는 항목(카메라에 "?"로 보이는 것)도 함께 뺀다
      (RAW+JPEG 중 한쪽만 없는 항목은 고칠 수 없어 그대로 둔다 → status()의 partial)
    - 사진(RAW+JPEG, RAW만, JPG만)과 동영상(PRIVATE/M4ROOT, MP_ROOT) 모두 지원
    - PRV는 검사하지 않는다 (apply가 고칠 수 있을 때만 고침)
    - DB에 없는 파일(다른 카메라 파일 등)은 무시
    """
    import os
    a = _load(card_root)
    if a is None:
        return []
    ents = a.entries()
    want = {x.replace("\\", "/") for x in delete_rel}
    have = lambda k: os.path.isfile(os.path.join(card_root, k))
    todo, seen = [], set()
    for k in sorted(ents):
        if k in seen:
            continue
        g = _group(a, k)
        seen.update(g)
        asked = [x for x in g if x in want]
        if asked:
            rest = [x for x in g if x not in want and have(x)]
            if rest:
                raise PlanError("%s를 지우려면 %s도 함께 지워야 함" % (", ".join(asked), ", ".join(rest)))
            todo.append(g[0])
        elif cleanup and not any(have(x) for x in g):
            todo.append(g[0])
    return todo


def apply(card_root, todo: list[str]):
    """plan()이 돌려준 항목들을 DB에서 지운다. 파일 삭제는 호출한 쪽 몫 (DB 수정 뒤에 지울 것)."""
    import os
    avf = os.path.join(card_root, "AVF_INFO")
    for k in todo:
        delete_entry(avf, k)
