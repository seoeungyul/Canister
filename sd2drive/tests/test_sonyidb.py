"""소니 이미지 DB 항목 빼기 (sonyidb, idb 세션이 만든 도구) 와 sd2drive 연결.

픽스처: 실제 A5000 카드 스냅샷 (idb/samples/a5000-3338-6363)
  s3: 사진 2장 (DSC06904, DSC06905)
  s4: s3 에서 카메라가 DSC06905 를 지운 결과
"""

from __future__ import annotations

import gzip
import os
import unittest
from pathlib import Path

from helpers import TempDir

from sd2drive import sonydb, sonyidb

FIX = Path(__file__).parent / "fixtures" / "sonyidb"
IDB_SRC = Path(__file__).resolve().parents[2] / "idb" / "sonyidb.py"


def _load(name: str) -> bytes:
    return gzip.decompress((FIX / name).read_bytes())


def _card(root: Path, snap: str, body: str = "a5000") -> list[str]:
    """스냅샷의 AVF_INFO 와, DB 가 아는 파일 자리(빈 파일)로 가짜 카드를 만든다."""
    avf = root / "AVF_INFO"
    avf.mkdir(parents=True)
    inp = _load(f"{body}-{snap}-AVIN0001.INP.gz")
    (avf / "AVIN0001.INP").write_bytes(inp)
    (avf / "AVIN0001.BNP").write_bytes(inp)
    (avf / "PRV00001.BIN").write_bytes(_load(f"{body}-{snap}-PRV00001.BIN.gz"))
    files = sorted(sonyidb.AvIndex(inp).files())
    for f in files:
        p = root / "DCIM" / f
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_bytes(b"x")
    return files


def _diff(a: bytes, b: bytes) -> int:
    return sum(1 for x, y in zip(a, b) if x != y) + abs(len(a) - len(b))


class SonyIdb(unittest.TestCase):
    def setUp(self):
        self.t = TempDir()
        self.root = self.t.path / "card"

    def tearDown(self):
        self.t.cleanup()

    @unittest.skipUnless(IDB_SRC.exists(), "idb/ 가 없음")
    def test_copy_matches_idb(self):
        here = Path(sonyidb.__file__).read_bytes().replace(b"\r\n", b"\n")
        self.assertEqual(here, IDB_SRC.read_bytes().replace(b"\r\n", b"\n"),
                         "sd2drive/sonyidb.py 를 idb/sonyidb.py 로 다시 복사하세요")

    def test_matches_camera_delete(self):
        files = _card(self.root, "s3-shot2")
        target = next(f for f in files if "DSC06905" in f)
        res = sonydb.update_for_delete(str(self.root), [f"DCIM/{target}"])
        self.assertEqual(res, {"updated": 1, "reason": None})
        avf = self.root / "AVF_INFO"
        inp = (avf / "AVIN0001.INP").read_bytes()
        self.assertEqual(inp, (avf / "AVIN0001.BNP").read_bytes())
        cam_inp = _load("a5000-s4-del06905-AVIN0001.INP.gz")
        before = _load("a5000-s3-shot2-AVIN0001.INP.gz")
        # 카메라가 지운 결과와 시각 몇 바이트만 다르다
        self.assertGreater(_diff(before, cam_inp), 20)
        self.assertLessEqual(_diff(inp, cam_inp), 12)
        self.assertNotIn(target, sonyidb.AvIndex(inp).files())

    def test_matches_camera_delete_v7(self):
        """A7M2 에서 포맷한 카드 (PRV 배치 버전 7)"""
        files = _card(self.root, "v1-shot3", "a7m2")
        pair = [f"DCIM/{f}" for f in files if "DSC07414" in f]
        self.assertEqual(len(pair), 2)                       # RAW+JPEG
        res = sonydb.update_for_delete(str(self.root), pair[:1])
        self.assertEqual(res["updated"], 0)                  # 한쪽만 지우려 하면 거부
        res = sonydb.update_for_delete(str(self.root), pair)
        self.assertEqual(res, {"updated": 1, "reason": None})
        avf = self.root / "AVF_INFO"
        self.assertLessEqual(_diff((avf / "AVIN0001.INP").read_bytes(), _load("a7m2-v2-camdel07414-AVIN0001.INP.gz")), 12)
        prv = (avf / "PRV00001.BIN").read_bytes()
        cam = _load("a7m2-v2-camdel07414-PRV00001.BIN.gz")
        self.assertLessEqual(_diff(prv, cam), 12)
        self.assertGreater(_diff(_load("a7m2-v1-shot3-PRV00001.BIN.gz"), cam), _diff(prv, cam))

    def test_cleans_orphans_with_delete(self):
        """DB 에는 있는데 카드에 없는 파일(카메라에 '?' 로 보이는 항목)은 지울 때 함께 정리한다."""
        files = _card(self.root, "s3-shot2")
        os.remove(self.root / "DCIM" / files[0])
        res = sonydb.update_for_delete(str(self.root), [f"DCIM/{files[1]}"])
        self.assertEqual(res, {"updated": 2, "reason": None})
        self.assertEqual(sonyidb.AvIndex((self.root / "AVF_INFO/AVIN0001.INP").read_bytes()).files(), {})

    def test_cleanup_orphans_only(self):
        files = _card(self.root, "s3-shot2")
        self.assertEqual(sonydb.cleanup_orphans(str(self.root)), {"updated": 0, "partial": 0, "reason": None})
        os.remove(self.root / "DCIM" / files[0])
        self.assertEqual(sonydb.cleanup_orphans(str(self.root)), {"updated": 1, "partial": 0, "reason": None})
        left = sonyidb.AvIndex((self.root / "AVF_INFO/AVIN0001.INP").read_bytes()).files()
        self.assertEqual(sorted(left), [files[1]])            # 카드에 있는 사진은 그대로

    def test_refuses_mismatched_backup_and_leaves_it(self):
        files = _card(self.root, "s3-shot2")
        avf = self.root / "AVF_INFO"
        bnp = bytearray((avf / "AVIN0001.BNP").read_bytes())
        bnp[0x1A] ^= 0xFF
        (avf / "AVIN0001.BNP").write_bytes(bytes(bnp))
        before = {n: (avf / n).read_bytes() for n in sonydb.AVF_FILES}
        res = sonydb.update_for_delete(str(self.root), [f"DCIM/{files[1]}"])
        self.assertEqual(res["updated"], 0)
        self.assertIn("BNP", res["reason"])
        self.assertEqual(before, {n: (avf / n).read_bytes() for n in sonydb.AVF_FILES})

    def test_rolls_back_on_write_failure(self):
        files = _card(self.root, "s3-shot2")
        avf = self.root / "AVF_INFO"
        before = {n: (avf / n).read_bytes() for n in sonydb.AVF_FILES}
        orig = sonyidb.apply

        def boom(root, todo):
            (avf / "AVIN0001.INP").write_bytes(b"half-written")
            raise RuntimeError("disk")
        sonyidb.apply = boom
        try:
            res = sonydb.update_for_delete(str(self.root), [f"DCIM/{files[1]}"])
        finally:
            sonyidb.apply = orig
        self.assertEqual(res["updated"], 0)
        self.assertIn("되돌림", res["reason"])
        self.assertEqual(before, {n: (avf / n).read_bytes() for n in sonydb.AVF_FILES})

    def test_no_avf_and_non_dcim(self):
        self.root.mkdir()
        self.assertEqual(sonydb.update_for_delete(str(self.root), ["DCIM/100MSDCF/DSC1.ARW"]),
                         {"updated": 0, "reason": None})
        _card(self.root / "x", "s3-shot2")
        self.assertEqual(sonydb.update_for_delete(str(self.root / "x"), ["PRIVATE/M4ROOT/CLIP/C0001.MP4"]),
                         {"updated": 0, "reason": None})


if __name__ == "__main__":
    unittest.main()
