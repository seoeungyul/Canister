"""단위 테스트: 설정, 분류, XML, planner, 안전 가드, 확인 토큰, rclone 로그 파서, 소니 DB."""

from __future__ import annotations

import os
import io
import struct
import unittest
from datetime import datetime
from pathlib import Path

from helpers import TempDir, make_sony_card, write, XML_TEMPLATE  # noqa: F401

from sd2drive import config, media, rclone, safety, sonydb, video_meta
from sd2drive.confirm import ConfirmError, ConfirmStore
from sd2drive.devices import DeviceInfo
from sd2drive.planner import PlanContext, plan_card
from sd2drive.profiles import Profiles, glob_match


class ConfigTests(unittest.TestCase):
    def test_defaults_are_safe(self):
        d = config.DEFAULTS
        self.assertEqual(d["conflict_policy"], "rename")
        self.assertTrue(d["format_requires_backup"])
        self.assertNotIn("after_upload", d)          # 원본 자동 삭제 설정은 없다

    def test_validate(self):
        ok = config.validate_patch({"media_types": ["video", "photo", "video"], "rclone_transfers": 3})
        self.assertEqual(ok["media_types"], ["photo", "video"])
        with self.assertRaises(config.SettingsError) as cm:
            config.validate_patch({"rclone_transfers": 0, "conflict_policy": "x", "nope": 1,
                                   "media_types": []})
        self.assertEqual(set(cm.exception.errors), {"rclone_transfers", "conflict_policy", "nope", "media_types"})

    def test_pattern_validation(self):
        self.assertIsNone(config.validate_value("epc_pattern", "%Y/%m/{camera}")[1])
        self.assertIsNotNone(config.validate_value("epc_pattern", "../%Y")[1])
        self.assertIsNotNone(config.validate_value("epc_pattern", "/abs")[1])

    def test_overrides_restricted(self):
        with self.assertRaises(config.SettingsError):
            config.validate_patch({"drive_root": "x"}, config.OVERRIDABLE)

    def test_bwlimit_and_nullable(self):
        self.assertEqual(config.validate_value("rclone_bwlimit", "2M"), ("2M", None))
        self.assertEqual(config.validate_value("rclone_bwlimit", ""), (None, None))
        self.assertIsNotNone(config.validate_value("rclone_bwlimit", "fast")[1])
        self.assertEqual(config.validate_value("include_extensions", [".ARW", ".jpg"])[0], [".arw", ".jpg"])

    def test_settings_roundtrip(self):
        t = TempDir()
        try:
            p = t.path / "s.json"
            s = config.Settings(p)
            s.patch({"auto_start": False})
            s2 = config.Settings(p)
            self.assertFalse(s2["auto_start"])
            p.write_text('{"auto_start": "yes", "unknown": 1}', encoding="utf-8")
            self.assertTrue(config.Settings(p)["auto_start"])     # 잘못된 값 → 기본값
        finally:
            t.cleanup()


class ProfileMediaTests(unittest.TestCase):
    def setUp(self):
        self.p = Profiles.load()

    def test_glob(self):
        self.assertTrue(glob_match("AVF_INFO/**", "avf_info/AVIN0001.BNP"))
        self.assertTrue(glob_match("**/._*", "DCIM/._x.jpg"))
        self.assertTrue(glob_match("**/._*", "._x.jpg"))
        self.assertFalse(glob_match("PRIVATE/M4ROOT/CLIP/*.MP4", "PRIVATE/M4ROOT/CLIP/sub/a.mp4"))

    def test_classify(self):
        c = lambda r: media.classify(r, self.p)
        self.assertEqual(c("DCIM/100MSDCF/DSC00001.ARW"), "photo")
        self.assertEqual(c("PRIVATE/M4ROOT/CLIP/C0001.MP4"), "video")
        self.assertEqual(c("PRIVATE/M4ROOT/CLIP/C0001M01.XML"), "sidecar")
        self.assertEqual(c("PRIVATE/M4ROOT/MEDIAPRO.XML"), "system")
        self.assertEqual(c("PRIVATE/M4ROOT/THMBNL/C0001T01.JPG"), "system")
        self.assertEqual(c("PRIVATE/AVCHD/BDMV/STREAM/00000.MTS"), "video")
        self.assertEqual(c("PRIVATE/AVCHD/BDMV/INDEX.BDM"), "system")
        self.assertEqual(c("AVF_INFO/AVIN0001.BNP"), "system")
        self.assertEqual(c("notes.txt"), "other")
        self.assertEqual(c("DCIM/._DSC0001.JPG"), "system")

    def test_sony_groups(self):
        self.assertTrue(self.p.in_group("video_db", "PRIVATE/M4ROOT/MEDIAPRO.XML"))
        self.assertFalse(self.p.in_group("video_db", "PRIVATE/M4ROOT/CLIP/C0001.MP4"))
        self.assertEqual(self.p.normalize_maker("Sony"), "SONY")


class VideoMetaTests(unittest.TestCase):
    def test_parse(self):
        m = video_meta.parse_sidecar_bytes(
            XML_TEMPLATE.format(dt="2015-03-14T23:34:56+09:00", maker="Sony", model="ILCE-5100").encode())
        self.assertEqual(m.created, datetime(2015, 3, 14, 23, 34, 56))
        self.assertEqual((m.maker, m.model), ("Sony", "ILCE-5100"))

    def test_broken_and_dtd(self):
        self.assertIsNone(video_meta.parse_sidecar_bytes(b"<NonRealTimeMeta").created)
        evil = b'<?xml version="1.0"?><!DOCTYPE x [<!ENTITY a "aaaa">]><x>&a;</x>'
        self.assertIsNone(video_meta.parse_sidecar_bytes(evil).model)


class PlannerTests(unittest.TestCase):
    def setUp(self):
        self.t = TempDir()
        self.card = self.t.path / "card"
        make_sony_card(self.card)
        self.p = Profiles.load()

    def tearDown(self):
        self.t.cleanup()

    def plan(self, scope="upload", **over):
        s = dict(config.DEFAULTS)
        s.update(over)
        ctx = PlanContext(root=str(self.card), device_id="ABCD-1234", card_label="SONY_A7M2",
                          settings=s, profiles=self.p)
        return {p.src_rel: p for p in plan_card(ctx, scope)}, ctx

    def test_photo_and_video_share_folder(self):
        plan, ctx = self.plan()
        self.assertEqual(plan["DCIM/100MSDCF/DSC00001.JPG"].dest_dir, "2026/12/SONY ILCE-7M2")
        self.assertEqual(plan["DCIM/100MSDCF/DSC00001.ARW"].dest_dir, "2026/12/SONY ILCE-7M2")
        self.assertEqual(plan["DCIM/101MSDCF/DSC00001.JPG"].dest_dir, "2026/11/SONY ILCE-7M2")
        # XML 의 'Sony' 가 사진의 'SONY ILCE-7M2' 로 맞춰진다
        self.assertEqual(plan["PRIVATE/M4ROOT/CLIP/C0001.MP4"].dest_dir, "2026/12/SONY ILCE-7M2")
        sc = plan["PRIVATE/M4ROOT/CLIP/C0001M01.XML"]
        self.assertEqual((sc.kind, sc.dest_dir), ("sidecar", "2026/12/SONY ILCE-7M2"))
        self.assertEqual(plan["PRIVATE/AVCHD/BDMV/STREAM/00000.MTS"].dest_dir, "2026/10/_카메라없음")
        self.assertNotIn("notes.txt", plan)                 # other_files=skip
        self.assertNotIn("AVF_INFO/AVIN0001.BNP", plan)     # system
        self.assertEqual(ctx.excluded.get("other_files"), 1)

    def test_video_maker_alias_without_photos(self):
        plan, _ = self.plan(media_types=["video"])
        self.assertEqual(plan["PRIVATE/M4ROOT/CLIP/C0001.MP4"].dest_dir, "2026/12/SONY ILCE-7M2")
        self.assertNotIn("DCIM/100MSDCF/DSC00001.JPG", plan)

    def test_scope_all_ignores_filters(self):
        plan, _ = self.plan(scope="all", media_types=["photo"], other_files="skip", video_sidecar=False,
                            exclude_globs=["**/*.ARW"])
        for rel in ("DCIM/100MSDCF/DSC00001.ARW", "PRIVATE/M4ROOT/CLIP/C0001.MP4",
                    "PRIVATE/M4ROOT/CLIP/C0001M01.XML", "notes.txt"):
            self.assertIn(rel, plan)
        self.assertNotIn("PRIVATE/M4ROOT/MEDIAPRO.XML", plan)
        self.assertEqual(plan["notes.txt"].dest_dir, "_기타/2026/09")

    def test_filters(self):
        plan, ctx = self.plan(include_extensions=[".arw"], video_sidecar=False)
        self.assertIn("DCIM/100MSDCF/DSC00001.ARW", plan)
        self.assertNotIn("DCIM/100MSDCF/DSC00001.JPG", plan)
        self.assertNotIn("PRIVATE/M4ROOT/CLIP/C0001M01.XML", plan)

    def test_avchd_full_structure(self):
        plan, _ = self.plan(avchd_mode="full_structure")
        base = "_AVCHD/SONY_A7M2_ABCD-1234/PRIVATE/AVCHD/BDMV"
        self.assertEqual(plan["PRIVATE/AVCHD/BDMV/STREAM/00000.MTS"].dest_dir, base + "/STREAM")
        self.assertEqual(plan["PRIVATE/AVCHD/BDMV/INDEX.BDM"].dest_dir, base)


def dev(**kw) -> DeviceInfo:
    base = dict(device_id="ABCD-1234", devnode="/dev/sda1", disk="/dev/sda", bus="usb", removable=True,
                fs="exfat", size=64 * 10 ** 9)
    base.update(kw)
    return DeviceInfo(**base)


class FakeSys(safety.SystemProbe):
    def __init__(self, system=("mmcblk0",), parent=None, bus="usb", removable=True):
        self._system, self._parent, self._bus, self._rem = set(system), parent, bus, removable

    def system_disks(self):
        return self._system

    def parent_disk(self, devnode):
        return self._parent or os.path.basename(devnode).rstrip("0123456789")

    def is_removable(self, disk):
        return self._rem

    def bus(self, devnode):
        return self._bus


class SafetyTests(unittest.TestCase):
    ctx = safety.GuardContext(mounted_ids={"ABCD-1234"}, busy=False)

    def reasons(self, d, ctx=None, probe=None):
        try:
            safety.check_target(d, ctx or self.ctx, probe or FakeSys())
            return []
        except safety.UnsafeTarget as e:
            return e.reasons

    def test_ok(self):
        self.assertEqual(self.reasons(dev()), [])

    def test_boot_sd_rejected(self):
        self.assertIn("mmcblk", self.reasons(dev(devnode="/dev/mmcblk0p2", disk="/dev/mmcblk0")))

    def test_usb_root_disk_rejected(self):
        # USB SSD 부팅: 루트가 sda 에 있으면 sda1 포맷 거부
        r = self.reasons(dev(), probe=FakeSys(system=("sda",)))
        self.assertIn("boot_media", r)

    def test_lsblk_parent_mismatch_rejected(self):
        r = self.reasons(dev(disk="/dev/sdb"), probe=FakeSys(system=("sda",), parent="sda"))
        self.assertIn("boot_media", r)

    def test_unknown_system_disks_rejected(self):
        self.assertIn("boot_media", self.reasons(dev(), probe=FakeSys(system=())))

    def test_not_usb_or_removable(self):
        self.assertIn("not_usb", self.reasons(dev(bus=None), probe=FakeSys(bus="ata")))
        self.assertIn("not_removable", self.reasons(dev(removable=False), probe=FakeSys(removable=False)))

    def test_not_ours_and_busy(self):
        self.assertIn("not_ours", self.reasons(dev(device_id="OTHER")))
        self.assertIn("busy", self.reasons(dev(), ctx=safety.GuardContext({"ABCD-1234"}, True)))

    def test_bad_devnode(self):
        self.assertIn("bad_devnode", self.reasons(dev(devnode="/dev/sda1; rm -rf /")))


class ConfirmTests(unittest.TestCase):
    def setUp(self):
        self.now = 1000.0
        self.store = ConfirmStore(ttl=60, clock=lambda: self.now)

    def test_once(self):
        p = self.store.issue("format", "D1", ("fp",))
        self.assertEqual(self.store.consume(p.token, "format", "D1", ("fp",)).action, "format")
        with self.assertRaises(ConfirmError) as cm:
            self.store.consume(p.token, "format", "D1", ("fp",))
        self.assertEqual(cm.exception.code, "invalid_token")

    def test_expiry(self):
        p = self.store.issue("format", "D1", 1)
        self.now += 61
        with self.assertRaises(ConfirmError) as cm:
            self.store.consume(p.token, "format", "D1", 1)
        self.assertEqual(cm.exception.code, "token_expired")

    def test_mismatch(self):
        p = self.store.issue("format", "D1", 1)
        with self.assertRaises(ConfirmError) as cm:
            self.store.consume(p.token, "sonydb_delete", "D1", 1)
        self.assertEqual(cm.exception.code, "token_mismatch")
        p = self.store.issue("format", "D1", 1)
        with self.assertRaises(ConfirmError) as cm:
            self.store.consume(p.token, "format", "D2", 1)
        self.assertEqual(cm.exception.code, "token_mismatch")
        p = self.store.issue("format", "D1", 1)
        with self.assertRaises(ConfirmError) as cm:
            self.store.consume(p.token, "format", "D1", 2)
        self.assertEqual(cm.exception.code, "state_changed")

    def test_reissue_invalidates_previous(self):
        a = self.store.issue("format", "D1", 1)
        self.store.issue("format", "D1", 1)
        with self.assertRaises(ConfirmError):
            self.store.consume(a.token, "format", "D1", 1)


class RcloneParseTests(unittest.TestCase):
    def test_lines(self):
        ev = rclone.parse_log_line('{"level":"info","msg":"Copied (new)","object":"2026/12/A.JPG"}')
        self.assertEqual((ev.kind, ev.obj), ("copied", "2026/12/A.JPG"))
        ev = rclone.parse_log_line('{"level":"info","msg":"x","stats":{"bytes":10,"totalBytes":20,'
                                   '"speed":5.5,"eta":2,"transfers":1,"transferring":[{"name":"b"}]}}')
        self.assertEqual((ev.kind, ev.stats.bytes_done, ev.stats.eta_sec, ev.stats.current), ("stats", 10, 2, ["b"]))
        ev = rclone.parse_log_line('{"level":"error","msg":"Failed to copy: x","object":"c"}')
        self.assertEqual(ev.kind, "error")

    def test_classify(self):
        self.assertEqual(rclone.classify_error("oauth2: cannot fetch token: invalid_grant"), "drive_auth")
        self.assertEqual(rclone.classify_error("googleapi: Error 403: storageQuotaExceeded"), "drive_quota")
        self.assertEqual(rclone.classify_error("dial tcp: lookup www.googleapis.com: no such host"), "offline")
        self.assertEqual(rclone.classify_error("something"), "rclone_error")

    def test_combined(self):
        self.assertEqual(rclone.parse_combined_line("= a b/c.jpg\n"), ("=", "a b/c.jpg"))
        self.assertIsNone(rclone.parse_combined_line("garbage"))


class PreviewTests(unittest.TestCase):
    def setUp(self):
        self.t = TempDir()

    def tearDown(self):
        self.t.cleanup()

    def test_extract_with_exif(self):
        import io
        from PIL import Image
        from helpers import make_raw
        from sd2drive import preview
        p = self.t.path / "DSC00001.ARW"
        make_raw(p, datetime(2026, 12, 1, 10, 0, 0), orientation=6)
        data = preview.extract(str(p))
        self.assertIsNotNone(data)
        self.assertEqual(data, preview.extract(str(p)))          # 결정적
        im = Image.open(io.BytesIO(data))
        im.load()
        self.assertEqual(im.size, (640, 427))
        ex = im.getexif()
        self.assertEqual((ex[0x010F], ex[0x0110], ex[0x0112]), ("SONY", "ILCE-7M2", 6))
        self.assertEqual(ex.get_ifd(0x8769)[0x9003], "2026:12:01 10:00:00")
        self.assertEqual(data.count(b"Exif\x00\x00"), 1)

    def test_no_preview(self):
        from helpers import make_raw_nopreview
        from sd2drive import preview
        p = self.t.path / "X.ARW"
        make_raw_nopreview(p, datetime(2026, 1, 1))
        self.assertIsNone(preview.extract(str(p)))
        bad = self.t.path / "bad.ARW"
        bad.write_bytes(b"not a tiff")
        self.assertIsNone(preview.extract(str(bad)))

    def test_planner_emits_previews(self):
        card = self.t.path / "card"
        make_sony_card(card)
        s = dict(config.DEFAULTS, raw_preview=True, raw_preview_drive_dir="Photo/jpg")
        ctx = PlanContext(root=str(card), device_id="D", card_label="L", settings=s, profiles=Profiles.load())
        plan = list(plan_card(ctx, "upload"))
        pv = [p for p in plan if p.kind == "preview"]
        self.assertEqual([(p.src_rel, p.dest_name) for p in pv], [("DCIM/100MSDCF/DSC00001.ARW", "DSC00001.JPG")])
        from sd2drive.planner import drive_dir
        self.assertEqual(drive_dir("preview", pv[0].dest_dir, s), "Photo/jpg/2026/12/SONY ILCE-7M2")
        self.assertEqual(drive_dir("photo", pv[0].dest_dir, s), "RPi-Uploads/2026/12/SONY ILCE-7M2")
        # 백업 상태 계산(scope=all)에는 미리보기가 없다
        self.assertFalse(any(p.kind == "preview" for p in plan_card(ctx, "all")))


class SonyDbTests(unittest.TestCase):
    def setUp(self):
        self.t = TempDir()
        self.card = self.t.path / "card"
        make_sony_card(self.card)
        self.p = Profiles.load()

    def tearDown(self):
        self.t.cleanup()

    def test_detect_backup_delete_restore(self):
        det = sonydb.detect(str(self.card), self.p)
        self.assertTrue(det["present"])
        self.assertEqual(det["groups"]["still_db"]["file_count"], 3)
        self.assertEqual(det["groups"]["video_db"]["file_count"], 3)    # MEDIAPRO, STATUS, THMBNL
        rec = sonydb.make_backup(str(self.card), self.p, self.t.path / "bk", "ABCD-1234", "L", "test")
        self.assertTrue(os.path.exists(rec["path"]))

        res = sonydb.delete_groups(str(self.card), self.p, ["still_db", "video_db"])
        self.assertEqual(len(res["deleted"]), 6)
        self.assertTrue((self.card / "PRIVATE/M4ROOT/CLIP/C0001.MP4").exists())      # 영상은 그대로
        self.assertTrue((self.card / "PRIVATE/SONY/SONYCARD.IND").exists())
        self.assertFalse((self.card / "AVF_INFO/AVIN0001.BNP").exists())
        with self.assertRaises(ValueError):
            sonydb.delete_groups(str(self.card), self.p, ["settings"])

        out = sonydb.restore(str(self.card), self.p, rec["path"], self.p.restore_groups)
        self.assertEqual(sorted(out["groups"]), ["still_db", "video_db"])
        self.assertEqual((self.card / "AVF_INFO/AVIN0001.BNP").read_bytes(), b"bnp" * 10)
        self.assertTrue((self.card / "PRIVATE/M4ROOT/MEDIAPRO.XML").exists())


def _exfat_image(entries, vol_len=124735488, serial=0) -> bytes:
    """최소 exFAT 이미지: 부트 섹터 + 루트 폴더 클러스터. entries = [(이름, 생성시각, 10ms)]"""
    import struct
    sec, spc_shift = 512, 3                     # 4KB 클러스터
    heap_off, root_cl = 64, 4
    bs = bytearray(512)
    bs[3:11] = b"EXFAT   "
    struct.pack_into("<Q", bs, 72, vol_len)
    struct.pack_into("<IIIII", bs, 80, 32, 16, heap_off, 30000, root_cl)
    struct.pack_into("<I", bs, 100, serial)
    bs[108], bs[109] = 9, spc_shift
    root = bytearray()
    root += bytes([0x83]) + bytes(31)           # 볼륨 라벨 (비어 있음)
    root += bytes([0x81]) + bytes(31)           # 비트맵
    for name, created, ms10 in entries:
        n = name.encode("utf-16-le")
        parts = [n[k:k + 30] for k in range(0, len(n), 30)]
        fe = bytearray(32); fe[0] = 0x85; fe[1] = 1 + len(parts)
        struct.pack_into("<I", fe, 8, created); fe[20] = ms10
        se = bytearray(32); se[0] = 0xC0; se[3] = len(name)
        root += fe + se
        for part in parts:
            ne = bytearray(32); ne[0] = 0xC1; ne[2:2 + len(part)] = part
            root += ne
    img = bytearray((heap_off + (root_cl - 2) * 8) * sec + 4096)
    img[0:512] = bs
    off = (heap_off + (root_cl - 2) * 8) * sec
    img[off:off + len(root)] = root
    return bytes(img)


class FsIdTests(unittest.TestCase):
    """볼륨 일련번호가 0 인 exFAT 카드끼리 구분 (카메라가 이렇게 포맷하는 경우)"""

    def fp(self, img):
        import io
        from sd2drive import fsid
        return fsid.exfat_fingerprint(io.BytesIO(img))

    def test_distinct_cards_same_geometry(self):
        a = self.fp(_exfat_image([("DCIM", 0x5A2B1000, 10), ("PRIVATE", 0x5A2B1001, 20)]))
        b = self.fp(_exfat_image([("DCIM", 0x5B000000, 10), ("PRIVATE", 0x5B000001, 20)]))
        self.assertIsNotNone(a)
        self.assertNotEqual(a, b)

    def test_stable_when_new_folders_appear(self):
        base = [("DCIM", 0x5A2B1000, 10), ("PRIVATE", 0x5A2B1001, 20), ("AVF_INFO", 0x5A2B1002, 0)]
        a = self.fp(_exfat_image(base))
        # 나중에 생긴 폴더(더 늦은 시각)는 지문에 안 들어간다. 순서가 달라도 같다
        b = self.fp(_exfat_image(list(reversed(base)) + [("System Volume Information", 0x5C000000, 0)]))
        self.assertEqual(a, b)

    def test_long_names_and_not_exfat(self):
        self.assertIsNotNone(self.fp(_exfat_image([("A_VERY_LONG_FOLDER_NAME_OVER_15", 1, 0)])))
        self.assertIsNone(self.fp(b"\xeb\x58\x90MSDOS5.0" + bytes(600)))


def _fat32_image(entries, spc=64) -> bytes:
    """볼륨 일련번호 0 인 FAT32: [(이름 11자, 날짜, 시각)]"""
    bps, reserved, nfats, fat_len, root_cl = 512, 32, 2, 8, 2
    bs = bytearray(512)
    bs[0:3] = b"\xeb\x00\x90"
    struct.pack_into("<HBHBHHBH", bs, 11, bps, spc, reserved, nfats, 0, 0, 0xF8, 0)
    struct.pack_into("<I", bs, 32, 60_000_000)
    struct.pack_into("<I", bs, 36, fat_len)
    struct.pack_into("<I", bs, 44, root_cl)
    bs[82:90] = b"FAT32   "
    bs[510:512] = b"\x55\xaa"
    root = bytearray()
    root += b"NO NAME    " + bytes([0x08]) + bytes(20)          # 볼륨 이름 항목
    for name, d, t in entries:
        e = bytearray(32)
        e[0:11] = name.encode().ljust(11)[:11]
        e[11] = 0x10
        struct.pack_into("<HH", e, 14, t, d)
        root += e
    img = bytearray((reserved + nfats * fat_len) * bps) + root
    img[0:512] = bs
    return bytes(img)


class FatFingerprint(unittest.TestCase):
    def fp(self, img):
        from sd2drive import fsid
        return fsid.fat_fingerprint(io.BytesIO(img))

    def test_distinct_and_stable(self):
        base = [("DCIM", 0x5B8A, 0x6000), ("MISC", 0x5B8A, 0x6001), ("SAMSUNG", 0x5B8A, 0x6002)]
        a = self.fp(_fat32_image(base))
        self.assertIsNotNone(a)
        self.assertNotEqual(a, self.fp(_fat32_image([("DCIM", 0x5B8B, 0x6000), ("MISC", 0x5B8B, 0x6001)])))
        # 나중에 생긴 폴더는 지문에 안 들어간다
        self.assertEqual(a, self.fp(_fat32_image(list(reversed(base)) + [("SYSTEM~1", 0x5C00, 0)])))

    def test_not_fat(self):
        self.assertIsNone(self.fp(bytes(1024)))


if __name__ == "__main__":
    unittest.main()
