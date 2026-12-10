"""끝에서 끝까지: 가짜 카드 + 실제 rclone(local/alias remote) + HTTP API.

rclone 이 없으면 건너뛴다 (SD2DRIVE_RCLONE=경로 로 지정 가능).
"""

from __future__ import annotations

import asyncio
import json
import os
import unittest
from pathlib import Path

from helpers import TempDir, find_rclone, make_jpeg, make_sony_card, write
from datetime import datetime

RCLONE = find_rclone()


@unittest.skipUnless(RCLONE, "rclone 이 없어 E2E 테스트를 건너뜁니다")
class EndToEnd(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        from aiohttp.test_utils import TestClient, TestServer

        self.t = TempDir()
        base = self.t.path
        self.etc, self.var, self.drive = base / "etc", base / "var", base / "drive"
        for d in (self.etc, self.var, self.drive):
            d.mkdir(parents=True)
        os.environ["SD2DRIVE_ETC"] = str(self.etc)
        os.environ["SD2DRIVE_VAR"] = str(self.var)
        (self.etc / "rclone.conf").write_text(
            f"[gdrive]\ntype = alias\nremote = {self.drive.as_posix()}\n", encoding="utf-8")
        (self.etc / "token").write_text("secret-token\n")

        from sd2drive import config, paths
        from sd2drive.api import Api
        from sd2drive.db import DB
        from sd2drive.events import EventBus, RingLogHandler
        from sd2drive.jobs import JobManager
        from sd2drive.mounter import FakeMounter
        from sd2drive.profiles import Profiles
        from sd2drive.rclone import Rclone
        from sd2drive.safety import FakeProbe

        paths.ensure_dirs()
        self.bus = EventBus()
        self.bus.loop = asyncio.get_running_loop()
        self.settings = config.Settings()
        self.settings.patch({"auto_eject": False})
        self.db = DB(paths.db_file())
        self.rclone = Rclone(paths.rclone_conf(), binary=RCLONE)
        self.m = JobManager(settings=self.settings, db=self.db, bus=self.bus, rclone=self.rclone,
                            mounter=FakeMounter(), probe=FakeProbe(), profiles=Profiles.load(), led=None,
                            staging_root=paths.staging_dir(), sonydb_dir=paths.sonydb_backup_dir())
        self.m.start()
        self.events = self.bus.subscribe()
        api = Api(self.m, self.settings, self.bus, self.rclone, RingLogHandler(None), config.TokenSource())
        self.client = TestClient(TestServer(api.app()))
        await self.client.start_server()
        self.H = {"Authorization": "Bearer secret-token"}

        self.card = base / "cards" / "A7M2"
        make_sony_card(self.card)

    async def asyncTearDown(self):
        await self.client.close()
        await self.m.stop()
        self.db.close()
        self.t.cleanup()

    # --- 도우미 ---------------------------------------------------------------
    def insert(self, device_id="ABCD-1234", root=None, label="A7M2"):
        from sd2drive.devices import DeviceInfo
        root = root or self.card
        info = DeviceInfo(device_id=device_id, devnode=f"/dev/fake-{device_id}", disk=f"/dev/fake-{device_id}",
                          devtype="disk", fs="exfat", label=label, size=64 * 10 ** 9, disk_size=64 * 10 ** 9,
                          bus="usb", removable=True, fake_root=str(root))
        self.m.on_device_event("added", info)
        return info

    def remove(self, device_id="ABCD-1234"):
        self.m.on_device_event("removed", f"/dev/fake-{device_id}")

    async def wait_for(self, name, pred=lambda d: True, timeout=60):
        async def inner():
            while True:
                _, ev, data = await self.events.get()
                if ev == name and pred(data):
                    return data
        return await asyncio.wait_for(inner(), timeout)

    async def wait_idle(self, timeout=60):
        async def inner():
            while self.m.op_lock.locked() or not self.m.queue.empty():
                await asyncio.sleep(0.05)
        await asyncio.wait_for(inner(), timeout)

    async def api(self, method, path, body=None, status=None, auth=True):
        r = await self.client.request(method, "/api/v1" + path, json=body, headers=self.H if auth else {})
        data = await r.json()
        if status is not None:
            self.assertEqual(r.status, status, json.dumps(data, ensure_ascii=False))
        return r.status, data

    def drive_file(self, rel) -> Path:
        return self.drive / "RPi-Uploads" / rel

    # --- 시나리오 -------------------------------------------------------------
    async def test_full_flow(self):
        # 인증
        await self.api("GET", "/status", status=401, auth=False)
        await self.api("GET", "/health", status=200, auth=False)
        _, s = await self.api("GET", "/settings", status=200)
        self.assertIn("schema", s)
        _, err = await self.api("PATCH", "/settings", {"rclone_transfers": 99}, status=400)
        self.assertEqual(err["error"]["code"], "invalid_settings")

        # 1) 카드 삽입 → 자동 업로드
        self.insert()
        job = await self.wait_for("job_finished")
        self.assertEqual(job["status"], "done", job)
        cam = "2026/12/SONY ILCE-7M2"
        for rel in (f"{cam}/DSC00001.JPG", f"{cam}/DSC00001.ARW", f"{cam}/C0001.MP4", f"{cam}/C0001M01.XML",
                    "2026/11/SONY ILCE-7M2/DSC00001.JPG", "2026/10/_카메라없음/00000.MTS"):
            self.assertTrue(self.drive_file(rel).exists(), rel)
        self.assertFalse(self.drive_file("_기타").exists())
        self.assertEqual(job["files_done"], 6)
        await self.wait_idle()

        # 2) 같은 카드 다시 꽂기 → 올릴 게 없음
        self.remove()
        self.insert()
        plan = await self.wait_for("plan_ready")
        self.assertEqual(plan["summary"]["upload_files"], 0)
        self.assertEqual(plan["summary"]["exists"], 6)
        await self.wait_idle()

        # 3) 이름 충돌: Drive 에 다른 내용의 같은 이름 파일 → _1 로
        write(self.drive_file(f"{cam}/DSC09999.JPG"), b"different")
        make_jpeg(self.card / "DCIM/100MSDCF/DSC09999.JPG", datetime(2026, 12, 2, 8, 0, 0))
        _, p = await self.api("POST", "/devices/ABCD-1234/plan", {"overrides": {"media_types": ["photo"]}},
                              status=200)
        self.assertEqual(p["summary"]["upload_files"], 1)
        self.assertEqual(p["summary"]["renamed"], 1)
        await self.api("POST", "/jobs", {"device_id": "ABCD-1234", "overrides": {"media_types": ["photo"]}},
                       status=202)
        job = await self.wait_for("job_finished")
        self.assertEqual(job["status"], "done")
        self.assertTrue(self.drive_file(f"{cam}/DSC09999_1.JPG").exists())
        self.assertEqual(self.drive_file(f"{cam}/DSC09999.JPG").read_bytes(), b"different")
        await self.wait_idle()

        _, hist = await self.api("GET", "/jobs?limit=10", status=200)
        self.assertEqual(hist["total"], 2)
        _, files = await self.api("GET", f"/jobs/{job['id']}/files?status=done", status=200)
        self.assertEqual([f["dest"] for f in files["files"]], [f"RPi-Uploads/{cam}/DSC09999_1.JPG"])
        _, files = await self.api("GET", f"/jobs/{job['id']}/files?status=exists", status=200)
        self.assertEqual(files["total"], 3)

        # 4) 포맷 prepare: 기타 파일(notes.txt)이 Drive 에 없으므로 거부
        _, prep = await self.api("POST", "/devices/ABCD-1234/format/prepare", {}, status=200)
        self.assertFalse(prep["allowed"])
        self.assertEqual(prep["blocked_reason"], "unbacked_files")
        self.assertEqual(prep["backup_status"]["missing"], 1)
        self.assertIn("other", prep["backup_status"]["missing_by_type"])
        self.assertEqual(prep["backup_status"]["missing_sample"], ["notes.txt"])
        # 기타 파일은 업로드 설정에서 빠져 있으므로 "설정에서 빠진 없는 파일"로도 센다
        self.assertEqual(prep["backup_status"]["missing_excluded"], 1)
        self.assertEqual(prep["backup_status"]["missing_excluded_sample"], ["notes.txt"])
        # 홈·대시보드가 보는 기기 목록 요약에도 같이 실린다
        _, devs = await self.api("GET", "/devices", status=200)
        dev = next(d for d in devs["devices"] if d["id"] == "ABCD-1234")
        self.assertEqual(dev["backup_status"]["missing_excluded"], 1)
        self.assertIn("other", dev["backup_status"]["missing_by_type"])
        _, e = await self.api("POST", "/devices/ABCD-1234/format", {"confirm_token": prep["confirm_token"]})
        self.assertEqual(e["error"]["code"], "invalid_token")

        # 4-1) 무시 패턴에 넣으면 미백업으로 세지 않는다 (카메라 앱 로그 같은 것). 바꾸면 기존 결과는 stale
        await self.api("PATCH", "/settings", {"backup_ignore_globs": ["NOTES.TXT"]}, status=200)
        _, devs = await self.api("GET", "/devices", status=200)
        dev = next(d for d in devs["devices"] if d["id"] == "ABCD-1234")
        self.assertTrue(dev["backup_status"]["stale"])
        _, prep = await self.api("POST", "/devices/ABCD-1234/format/prepare", {}, status=200)
        self.assertTrue(prep["allowed"], prep)
        self.assertEqual(prep["backup_status"]["missing"], 0)
        self.assertEqual(prep["backup_status"]["ignored"], 1)
        self.assertTrue(any("무시" in n for n in prep["notes"]), prep["notes"])
        await self.api("PATCH", "/settings", {"backup_ignore_globs": []}, status=200)

        # 5) 원본 삭제 (사진만): 백업된 사진 지움, 소니 DB 백업 후 삭제 (백업은 별도 Drive 폴더로)
        await self.api("PATCH", "/settings", {"sonydb_backup_drive_dir": "/Photo/sd2drive/",
                                              "sony_db_after_delete": "delete"}, status=200)
        _, prep = await self.api("POST", "/devices/ABCD-1234/delete-originals/prepare",
                                 {"media_types": ["photo"]}, status=200)
        self.assertTrue(prep["allowed"])
        self.assertEqual(prep["delete_count"], 4)
        _, bad = await self.api("POST", "/devices/ABCD-1234/delete-originals", {"confirm_token": "c_wrong"})
        self.assertEqual(bad["error"]["code"], "invalid_token")
        await self.api("POST", "/devices/ABCD-1234/delete-originals", {"confirm_token": prep["confirm_token"]},
                       status=202)
        done = await self.wait_for("card_tool_finished")
        self.assertTrue(done["ok"], done)
        self.assertEqual(done["result"]["deleted"], 4)
        self.assertFalse((self.card / "DCIM/100MSDCF/DSC00001.ARW").exists())
        self.assertTrue((self.card / "DCIM/100MSDCF").is_dir())                 # 폴더는 남김
        self.assertTrue((self.card / "PRIVATE/M4ROOT/CLIP/C0001.MP4").exists())  # 영상은 그대로
        self.assertTrue((self.card / "notes.txt").exists())
        self.assertFalse((self.card / "AVF_INFO/AVIN0001.BNP").exists())        # DB 정리됨
        self.assertTrue((self.card / "PRIVATE/SONY/SONYCARD.IND").exists())

        # 6) 소니 DB 되돌리기
        _, bl = await self.api("GET", "/sony-db/backups?device_id=ABCD-1234", status=200)
        self.assertEqual(len(bl["backups"]), 1)
        self.assertTrue(bl["backups"][0]["drive_path"].startswith("Photo/sd2drive/A7M2_ABCD-1234/"))
        self.assertTrue((self.drive / bl["backups"][0]["drive_path"]).exists())
        _, prep = await self.api("POST", "/devices/ABCD-1234/sony-db/restore/prepare",
                                 {"backup_id": bl["backups"][0]["id"]}, status=200)
        self.assertTrue(prep["same_card"])
        await self.api("POST", "/devices/ABCD-1234/sony-db/restore", {"confirm_token": prep["confirm_token"]},
                       status=202)
        done = await self.wait_for("card_tool_finished")
        self.assertTrue(done["ok"], done)
        self.assertEqual((self.card / "AVF_INFO/AVIN0001.BNP").read_bytes(), b"bnp" * 10)

        # 7) 기타 파일도 올린 뒤 포맷 허용 → 포맷 → 계보 기록
        await self.api("PATCH", "/settings", {"other_files": "upload_unsorted"}, status=200)
        await self.api("POST", "/jobs", {"device_id": "ABCD-1234"}, status=202)
        job = await self.wait_for("job_finished")
        self.assertEqual(job["status"], "done", job)
        self.assertTrue(self.drive_file("_기타/2026/09/notes.txt").exists())
        await self.wait_idle()
        _, prep = await self.api("POST", "/devices/ABCD-1234/format/prepare", {"fs": "auto"}, status=200)
        self.assertTrue(prep["allowed"], prep)
        self.assertEqual(prep["backup_status"]["missing"], 0)
        self.assertEqual(prep["format"]["fs"], "exfat")
        _, busy = await self.api("POST", "/devices/ABCD-1234/format", {"confirm_token": prep["confirm_token"]},
                                 status=202)
        done = await self.wait_for("card_tool_finished")
        self.assertTrue(done["ok"], done)
        new_id = done["result"]["new_device_id"]
        self.assertEqual(list(self.card.iterdir()), [])
        self.assertIn("ABCD-1234", self.db.lineage(new_id))
        _, bl = await self.api("GET", f"/sony-db/backups?device_id={new_id}", status=200)
        self.assertGreaterEqual(len(bl["backups"]), 3)       # 포맷 전 이력이 이어진다

    async def test_delete_media(self):
        self.settings.patch({"auto_start": False})
        self.insert()
        await self.wait_for("plan_ready")
        await self.wait_idle()
        D = "/devices/ABCD-1234"
        # 아직 안 올린 파일: 알려 준다
        _, prep = await self.api("POST", f"{D}/media/delete/prepare",
                                 {"files": ["DCIM/101MSDCF/DSC00001.JPG"]}, status=200)
        self.assertTrue(prep["allowed"], prep)
        self.assertEqual((prep["delete_count"], prep["delete_not_uploaded"]), (1, 1))
        self.assertTrue(any("올린 기록이 없어요" in n for n in prep["notes"]), prep["notes"])
        # 카메라 관리 파일·카드 밖 경로는 거부
        await self.api("POST", f"{D}/media/delete/prepare", {"files": ["PRIVATE/M4ROOT/STATUS.BIN"]}, status=400)
        await self.api("POST", f"{D}/media/delete/prepare", {"files": ["../x"]}, status=400)
        await self.api("POST", f"{D}/media/delete", {"confirm_token": prep["confirm_token"]}, status=202)
        done = await self.wait_for("card_tool_finished")
        self.assertTrue(done["ok"], done)
        self.assertEqual((done["action"], done["result"]["deleted"]), ("delete_media", 1))
        self.assertFalse((self.card / "DCIM/101MSDCF/DSC00001.JPG").exists())
        self.assertTrue((self.card / "DCIM/100MSDCF/DSC00001.JPG").exists())
        await self.wait_idle()
        _, lst = await self.api("GET", f"{D}/media", status=200)
        self.assertNotIn("DCIM/101MSDCF/DSC00001.JPG", {i["path"] for i in lst["items"]})

    async def test_exif_edits_at_upload(self):
        from sd2drive import gallery
        if not gallery.exiftool_binary():
            self.skipTest("exiftool 이 없음")
        self.settings.patch({"auto_start": False})
        self.insert()
        await self.wait_for("plan_ready")
        await self.wait_idle()
        D = "/devices/ABCD-1234"
        rel = "DCIM/100MSDCF/DSC00001.JPG"
        cam = "SONY ILCE-7M2"
        card_file = self.card / rel
        before = card_file.read_bytes()

        async def run_job():
            await self.api("POST", "/jobs", {"device_id": "ABCD-1234"}, status=202)
            job = await self.wait_for("job_finished")
            self.assertEqual(job["status"], "done", job)
            await self.wait_idle()
            return job

        async def dto(path):
            out = await gallery.read_exif(str(path))
            return {t["name"]: t["value"] for g in out["groups"] for t in g["tags"]}.get("DateTimeOriginal")

        await run_job()
        self.assertTrue(self.drive_file(f"2026/12/{cam}/DSC00001.JPG").exists())

        # 잘못된 보정·사진 아닌 파일은 거부
        _, e = await self.api("POST", f"{D}/exif-edits", {"files": [rel], "exif": {"set": {"Make": "x"}}})
        self.assertEqual(e["error"]["code"], "bad_edit")
        await self.api("POST", f"{D}/exif-edits", {"files": ["PRIVATE/M4ROOT/CLIP/C0001.MP4"],
                                                   "exif": {"shift_sec": 60}}, status=400)

        # 1) 날짜를 통째로 바꾼다 → 고친 날짜 폴더로 올리고 예전 사본은 지운다. 카드는 그대로
        await self.api("POST", f"{D}/exif-edits",
                       {"files": [rel], "exif": {"set": {"DateTimeOriginal": "2025:05:05 12:00:00"}}}, status=200)
        _, lst = await self.api("GET", f"{D}/exif-edits", status=200)
        self.assertEqual([i["path"] for i in lst["items"]], [rel])
        _, ml = await self.api("GET", f"{D}/media", status=200)
        taken = {i["path"]: i.get("taken") for i in ml["items"]}
        self.assertEqual(taken[rel], "2025-05-05T12:00:00")                  # 갤러리 날짜도 고친 시각으로
        self.assertEqual(taken["DCIM/100MSDCF/DSC00001.ARW"], "2026-12-01T10:00:00")
        await run_job()
        self.assertEqual(card_file.read_bytes(), before)
        new = self.drive_file(f"2025/05/{cam}/DSC00001.JPG")
        self.assertTrue(new.exists())
        self.assertEqual(await dto(new), "2025:05:05 12:00:00")
        self.assertFalse(self.drive_file(f"2026/12/{cam}/DSC00001.JPG").exists())
        self.assertTrue(self.drive_file(f"2026/12/{cam}/DSC00001.ARW").exists())     # 보정 안 한 RAW 는 그대로

        # 백업 상태: 보정해 올린 사본도 백업으로 친다
        await self.api("POST", f"{D}/backup-status/refresh", status=202)
        bs = await self.wait_for("backup_status", lambda d: not d.get("running"))
        self.assertNotIn(rel, bs["result"]["missing_sample"], bs)
        self.assertEqual(bs["result"]["missing_sample"], ["notes.txt"], bs)
        await self.wait_idle()

        # 다시 올려도 그대로 (이름 _1 이 생기지 않음)
        await run_job()
        self.assertFalse(self.drive_file(f"2025/05/{cam}/DSC00001_1.JPG").exists())

        # 2) 보정을 바꾸면 (+1시간) 다시 옮긴다
        await self.api("POST", f"{D}/exif-edits", {"files": [rel], "exif": {"shift_sec": 3600}}, status=200)
        await run_job()
        moved = self.drive_file(f"2026/12/{cam}/DSC00001.JPG")
        self.assertEqual(await dto(moved), "2026:12:01 11:00:00")
        self.assertFalse(new.exists())
        self.assertFalse(self.drive_file(f"2026/12/{cam}/DSC00001_1.JPG").exists())

        # 3) 보정을 지우면 원본으로 되돌린다 (같은 이름을 덮어씀)
        await self.api("POST", f"{D}/exif-edits", {"files": [rel], "exif": {}}, status=200)
        _, lst = await self.api("GET", f"{D}/exif-edits", status=200)
        self.assertEqual(lst["items"], [])
        await run_job()
        self.assertEqual(moved.read_bytes(), before)
        self.assertFalse(self.drive_file(f"2026/12/{cam}/DSC00001_1.JPG").exists())

    async def test_gallery_and_select(self):
        import shutil as _sh
        from sd2drive import gallery
        self.settings.patch({"auto_start": False})
        self.insert()
        await self.wait_for("plan_ready")
        await self.wait_idle()
        D = "/devices/ABCD-1234"

        # 목록: 사진·영상만 (기타 파일·관리 파일 제외)
        _, lst = await self.api("GET", f"{D}/media", status=200)
        paths_ = {i["path"] for i in lst["items"]}
        self.assertIn("DCIM/100MSDCF/DSC00001.ARW", paths_)
        self.assertIn("PRIVATE/M4ROOT/CLIP/C0001.MP4", paths_)
        self.assertNotIn("notes.txt", paths_)
        self.assertNotIn("PRIVATE/M4ROOT/CLIP/C0001M01.XML", paths_)
        self.assertTrue(next(i for i in lst["items"] if i["path"].endswith(".ARW"))["raw"])

        # 썸네일: JPG·RAW 는 JPEG, 영상은 404, 카드 밖 경로는 400
        for rel in ("DCIM/100MSDCF/DSC00001.JPG", "DCIM/100MSDCF/DSC00001.ARW"):
            r = await self.client.get(f"/api/v1{D}/media/thumb", params={"path": rel, "size": "240"}, headers=self.H)
            self.assertEqual(r.status, 200, rel)
            self.assertEqual((await r.read())[:2], b"\xff\xd8")
        r = await self.client.get(f"/api/v1{D}/media/thumb", params={"path": "PRIVATE/M4ROOT/CLIP/C0001.MP4"}, headers=self.H)
        self.assertEqual(r.status, 404)    # 테스트 카드의 THMBNL 은 JPEG 가 아님 → 만들 수 없음
        r = await self.client.get(f"/api/v1{D}/media/thumb", params={"path": "../etc/passwd"}, headers=self.H)
        self.assertEqual(r.status, 400)

        # 원본: 영상은 Range 로 일부만
        mp4 = (self.card / "PRIVATE/M4ROOT/CLIP/C0001.MP4").read_bytes()
        r = await self.client.get(f"/api/v1{D}/media/file", params={"path": "PRIVATE/M4ROOT/CLIP/C0001.MP4"},
                                  headers={**self.H, "Range": "bytes=10-99"})
        self.assertEqual(r.status, 206)
        self.assertEqual(r.headers["Content-Type"], "video/mp4")
        self.assertEqual(await r.read(), mp4[10:100])
        r = await self.client.get(f"/api/v1{D}/media/file", params={"path": "DCIM/100MSDCF/DSC00001.JPG"}, headers=self.H)
        self.assertEqual(await r.read(), (self.card / "DCIM/100MSDCF/DSC00001.JPG").read_bytes())
        r = await self.client.get(f"/api/v1{D}/media/file", params={"path": "DCIM/100MSDCF/DSC00001.JPG"})
        self.assertEqual(r.status, 401)

        # 업로드 전 셀렉: 카드에서 올린다. 이름이 겹치면 _1
        sel = ["DCIM/100MSDCF/DSC00001.JPG", "DCIM/101MSDCF/DSC00001.JPG"]
        _, st = await self.api("POST", f"{D}/select-export", {"files": sel}, status=202)
        self.assertEqual(st["dest"], "RPi-Uploads/Select")
        fin = await self.wait_for("select_finished")
        self.assertTrue(fin["ok"], fin)
        self.assertEqual(fin["uploaded"], 2)
        self.assertTrue(self.drive_file("Select/DSC00001.JPG").exists())
        self.assertTrue(self.drive_file("Select/DSC00001_1.JPG").exists())
        await self.wait_idle()

        # 같은 걸 다시 보내면 건너뛴다
        await self.api("POST", f"{D}/select-export", {"files": sel[:1]}, status=202)
        fin = await self.wait_for("select_finished")
        self.assertEqual(fin["exists"], 1)
        await self.wait_idle()

        # 업로드한 뒤에는 Drive 안에서 복사한다. 폴더 이름은 설정을 켰을 때만 쓴다
        await self.api("POST", "/jobs", {"device_id": "ABCD-1234"}, status=202)
        job = await self.wait_for("job_finished")
        self.assertEqual(job["status"], "done")
        await self.wait_idle()
        await self.api("POST", f"{D}/select-export", {"files": ["DCIM/100MSDCF/DSC00001.ARW"], "folder": "제주"}, status=202)
        fin = await self.wait_for("select_finished")
        self.assertEqual(fin["dest"], "RPi-Uploads/Select")
        await self.wait_idle()
        await self.api("PATCH", "/settings", {"select_ask_folder": True}, status=200)
        await self.api("POST", f"{D}/select-export", {"files": ["DCIM/100MSDCF/DSC00001.ARW"], "folder": "제주"}, status=202)
        fin = await self.wait_for("select_finished")
        self.assertEqual((fin["dest"], fin["copied"]), ("RPi-Uploads/Select/제주", 1), fin)
        self.assertTrue(self.drive_file("Select/제주/DSC00001.ARW").exists())
        await self.wait_idle()
        _, e = await self.api("POST", f"{D}/select-export", {"files": sel, "folder": "../x"})
        self.assertEqual(e["error"]["code"], "bad_request")

        # 잘못된 EXIF 수정은 거부
        _, e = await self.api("POST", f"{D}/select-export", {"files": sel, "exif": {"set": {"Make": "x"}}})
        self.assertEqual(e["error"]["code"], "bad_edit")

        if not gallery.exiftool_binary():
            _, e = await self.api("GET", f"{D}/media/exif?path=DCIM/100MSDCF/DSC00001.JPG")
            self.assertEqual(e["error"]["code"], "exiftool_missing")
            return
        # EXIF 보기
        _, ex = await self.api("GET", f"{D}/media/exif?path=DCIM/100MSDCF/DSC00001.JPG", status=200)
        self.assertIn("Model", {s["key"] for s in ex["summary"]})
        # EXIF 수정: 사본만 바뀌고 카드 원본은 그대로
        card_file = self.card / "DCIM/100MSDCF/DSC00001.JPG"
        before = card_file.read_bytes()
        await self.api("POST", f"{D}/select-export",
                       {"files": ["DCIM/100MSDCF/DSC00001.JPG"], "folder": "edit",
                        "exif": {"shift_sec": 3600, "strip_gps": True, "set": {"Artist": "테스트"}}}, status=202)
        fin = await self.wait_for("select_finished")
        self.assertEqual(fin["uploaded"], 1, fin)
        self.assertEqual(card_file.read_bytes(), before)
        out = await gallery.read_exif(str(self.drive_file("Select/edit/DSC00001.JPG")))
        flat = {t["name"]: t["value"] for g in out["groups"] for t in g["tags"]}
        self.assertEqual(flat.get("Artist"), "테스트")
        self.assertEqual(flat.get("DateTimeOriginal"), "2026:12:01 11:00:00")

    async def test_delete_originals_updates_sony_db(self):
        """기본값(update): 소니 DB 를 백업하고 지운 사진 항목만 빼려 한다.
        테스트 카드의 DB 는 가짜라 고칠 수 없다 → DB 는 그대로, 복구 안내.
        업로드 뒤 '?' 항목 정리 옵션을 켜도, 읽을 수 없는 DB 는 건드리지 않고 업로드는 정상 끝난다."""
        self.settings.patch({"sony_db_cleanup_orphans": True})
        self.insert()
        await self.wait_for("plan_ready")
        await self.wait_idle()
        await self.api("POST", "/jobs", {"device_id": "ABCD-1234"}, status=202)
        job = await self.wait_for("job_finished")
        self.assertEqual(job["status"], "done")
        await self.wait_idle()
        _, prep = await self.api("POST", "/devices/ABCD-1234/delete-originals/prepare",
                                 {"media_types": ["photo"]}, status=200)
        self.assertTrue(any("고칠 수 없어서" in n for n in prep["notes"]), prep["notes"])
        bnp = (self.card / "AVF_INFO/AVIN0001.BNP").read_bytes()
        await self.api("POST", "/devices/ABCD-1234/delete-originals", {"confirm_token": prep["confirm_token"]},
                       status=202)
        done = await self.wait_for("card_tool_finished")
        self.assertTrue(done["ok"], done)
        self.assertEqual(done["result"]["deleted"], prep["delete_count"])
        self.assertEqual(done["result"]["sony_db_updated"], 0)
        self.assertEqual((self.card / "AVF_INFO/AVIN0001.BNP").read_bytes(), bnp)    # DB 는 그대로
        self.assertTrue(any("Recover Image DB" in n for n in done["result"]["notes"]), done["result"]["notes"])
        _, bl = await self.api("GET", "/sony-db/backups?device_id=ABCD-1234", status=200)
        self.assertEqual(len(bl["backups"]), 1)                                     # 고치기 전에 백업

    async def test_plan_while_planning_waits(self):
        """미리보기를 나갔다 바로 다시 들어와도(계획 중에 같은 요청) 409 가 아니라 결과를 받는다."""
        self.settings.patch({"auto_start": False})
        self.insert()
        await self.wait_for("plan_ready")
        await self.wait_idle()
        body = {"overrides": {"media_types": ["photo"]}}
        first = asyncio.ensure_future(self.api("POST", "/devices/ABCD-1234/plan", body))
        while "ABCD-1234" not in self.m._planning:
            await asyncio.sleep(0.005)
        (s2, p2), (s1, p1) = await asyncio.gather(self.api("POST", "/devices/ABCD-1234/plan", body), first)
        self.assertEqual((s1, s2), (200, 200), (p1, p2))
        self.assertEqual(p1["job_id"], p2["job_id"])
        # 옵션이 다르면 끝난 뒤 새로 계획
        first = asyncio.ensure_future(self.api("POST", "/devices/ABCD-1234/plan", body))
        while "ABCD-1234" not in self.m._planning:
            await asyncio.sleep(0.005)
        s3, p3 = await self.api("POST", "/devices/ABCD-1234/plan", {"overrides": {"media_types": ["video"]}})
        await first
        self.assertEqual(s3, 200, p3)
        self.assertEqual(p3["overrides"], {"media_types": ["video"]})

    async def test_busy_and_unknown_device(self):
        _, e = await self.api("POST", "/devices/NOPE/format/prepare", {}, status=404)
        self.assertEqual(e["error"]["code"], "device_not_found")
        self.settings.patch({"auto_start": False})
        self.insert()
        await self.wait_for("plan_ready")
        await self.wait_idle()
        self.assertEqual(self.m.state, "awaiting_start")
        _, st = await self.api("GET", "/status", status=200)
        self.assertEqual(st["devices"][0]["cameras"], ["SONY ILCE-7M2"])
        await self.m.op_lock.acquire()
        try:
            _, e = await self.api("POST", "/devices/ABCD-1234/format/prepare", {}, status=409)
            self.assertEqual(e["error"]["code"], "device_busy")
        finally:
            self.m.op_lock.release()

    async def test_sse_stream(self):
        r = await self.client.get("/api/v1/events", headers=self.H)
        self.assertEqual(r.status, 200)
        self.assertTrue(r.headers["Content-Type"].startswith("text/event-stream"))
        self.insert()
        seen = set()

        async def read():
            buf = ""
            while not {"state", "device_added", "plan_ready", "job_finished"} <= seen:
                chunk = await r.content.readany()
                buf += chunk.decode("utf-8")
                while "\n\n" in buf:
                    msg, buf = buf.split("\n\n", 1)
                    for line in msg.splitlines():
                        if line.startswith("event: "):
                            seen.add(line[7:])
                        if line.startswith("data: "):
                            json.loads(line[6:])        # 모든 data 는 JSON
        await asyncio.wait_for(read(), 60)
        r.close()

    async def test_card_removed_during_upload(self):
        self.settings.patch({"rclone_bwlimit": "1k", "rclone_transfers": 1})
        self.insert()
        await self.wait_for("progress", lambda d: d.get("phase") == "uploading")
        self.remove()
        job = await self.wait_for("job_finished")
        self.assertEqual(job["status"], "error")
        self.assertEqual(job["error"]["code"], "device_removed")
        await self.wait_idle()
        self.assertFalse(any((self.var / "staging").iterdir()))     # staging 정리됨

    async def test_cancel(self):
        self.settings.patch({"rclone_bwlimit": "1k", "rclone_transfers": 1})
        info = self.insert()
        await self.wait_for("progress", lambda d: d.get("phase") == "uploading")
        jid = self.m.current["job_id"]
        await self.api("POST", f"/jobs/{jid}/cancel", status=200)
        job = await self.wait_for("job_finished")
        self.assertEqual(job["status"], "cancelled")
        # 실패/남은 파일만 다시 → 완료
        await self.wait_idle()
        self.settings.patch({"rclone_bwlimit": None})
        r = await self.client.post(f"/api/v1/jobs/{jid}/retry", headers=self.H)
        # cancelled 작업의 pending 파일은 그대로 pending 이므로 retry 가능
        self.assertEqual(r.status, 202, await r.text())
        job2 = await self.wait_for("job_finished")
        self.assertEqual(job2["status"], "done", job2)
        self.assertEqual(job2["files_done"], job2["files_total"])

    async def test_raw_preview(self):
        await self.api("PATCH", "/settings", {"raw_preview": True, "raw_preview_drive_dir": "Photo/jpg"},
                       status=200)
        self.insert()
        job = await self.wait_for("job_finished")
        self.assertEqual(job["status"], "done", job)
        self.assertEqual(job["files_done"], 7)          # 원본 6 + 확인용 JPG 1
        pv = self.drive / "Photo/jpg/2026/12/SONY ILCE-7M2/DSC00001.JPG"
        self.assertTrue(pv.exists())
        self.assertEqual(pv.read_bytes()[:2], b"\xff\xd8")
        self.assertFalse(list((self.drive / "Photo/jpg").rglob("*.ARW")))
        self.assertFalse(list((self.var / "staging").rglob("*")))      # 생성한 JPG 는 남기지 않는다
        await self.wait_idle()
        # 다시 꽂으면 올릴 게 없다 (미리보기 포함)
        self.remove()
        self.insert()
        plan = await self.wait_for("plan_ready")
        self.assertEqual(plan["summary"]["upload_files"], 0)
        # 백업 상태는 카드 파일만 센다
        await self.wait_idle()
        _, prep = await self.api("POST", "/devices/ABCD-1234/format/prepare", {}, status=200)
        self.assertEqual(prep["backup_status"]["missing_sample"], ["notes.txt"])     # 기본 설정은 기타 파일 안 올림

    async def test_resume_interrupted(self):
        self.settings.patch({"auto_start": False})
        self.insert()
        plan = await self.wait_for("plan_ready")
        await self.wait_idle()
        # 전원이 꺼져 중단된 상황을 흉내
        self.db.update_job(plan["job_id"], status="interrupted")
        self.remove()
        self.settings.patch({"auto_start": False, "auto_resume": True})
        self.insert()
        job = await self.wait_for("job_finished")
        self.assertEqual(job["id"], plan["job_id"])
        self.assertEqual(job["status"], "done")

    async def test_offline_then_fail(self):
        # 존재하지 않는 remote → 설정 오류로 실패 처리
        self.settings.patch({"drive_remote": "nope", "offline_policy": "fail"})
        self.insert()
        job = await self.wait_for("job_finished")
        self.assertEqual(job["status"], "error")
        self.assertEqual(job["error"]["code"], "drive_not_configured")
        _, st = await self.api("GET", "/status", status=200)
        self.assertEqual(st["drive_issue"]["code"], "drive_not_configured")


if __name__ == "__main__":
    unittest.main()
