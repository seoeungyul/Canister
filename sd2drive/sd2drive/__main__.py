"""진입점: python3 -m sd2drive

개발 모드 (Pi 없이):
  SD2DRIVE_ETC=./dev/etc SD2DRIVE_VAR=./dev/var python -m sd2drive --fake-cards ./dev/cards
  ./dev/cards/<카드이름>/ 폴더를 만들면 카드가 꽂힌 것으로, 지우면 빠진 것으로 본다.
"""

from __future__ import annotations

import argparse
import asyncio
import logging
import signal
import sys

from aiohttp import web

from . import NAME, __version__, config, paths
from .api import Api
from .db import DB
from .detector import FakeDetector, UdevDetector
from .events import EventBus, RingLogHandler
from .jobs import JobManager
from .led import Led
from .mounter import FakeMounter, Mounter
from .profiles import Profiles
from .rclone import Rclone
from .safety import FakeProbe, SystemProbe

log = logging.getLogger(NAME)


def setup_logging(bus: EventBus, verbose: bool) -> RingLogHandler:
    root = logging.getLogger()
    root.setLevel(logging.DEBUG if verbose else logging.INFO)
    sh = logging.StreamHandler(sys.stdout)
    sh.setFormatter(logging.Formatter("%(levelname)s %(name)s: %(message)s"))
    root.addHandler(sh)
    ring = RingLogHandler(bus)
    root.addHandler(ring)
    logging.getLogger("aiohttp.access").setLevel(logging.WARNING)
    return ring


async def amain(args) -> None:
    bus = EventBus()
    bus.loop = asyncio.get_running_loop()
    ring = setup_logging(bus, args.verbose)
    paths.ensure_dirs()

    settings = config.Settings()
    server = config.load_server_config()
    tokens = config.TokenSource()
    if tokens.get() is None:
        log.warning("API 토큰이 없어 새로 만듭니다: %s (sudo sd2drive-pair 로 확인)", paths.token_file())
        config.write_token(config.generate_token())

    db = DB(paths.db_file())
    profiles = Profiles.load()
    if profiles.data.get("status") == "provisional":
        log.warning("sonydb_profiles.json 이 아직 실카드로 확정되지 않았습니다 (명세 §14)")
    rclone = Rclone(paths.rclone_conf())
    fake = args.fake_cards is not None
    mounter = FakeMounter() if fake else Mounter()
    probe = FakeProbe() if fake else SystemProbe()
    led = None if fake else Led(settings["led_enabled"])

    manager = JobManager(settings=settings, db=db, bus=bus, rclone=rclone, mounter=mounter, probe=probe,
                         profiles=profiles, led=led, staging_root=paths.staging_dir(),
                         sonydb_dir=paths.sonydb_backup_dir())
    manager.start()

    api = Api(manager, settings, bus, rclone, ring, tokens)
    api.rclone_version = await rclone.version()
    if not api.rclone_version:
        log.error("rclone 을 찾을 수 없습니다. install.sh 를 다시 실행하세요.")

    runner = web.AppRunner(api.app(), access_log=None)
    await runner.setup()
    bind = args.bind or server["bind"]
    port = args.port or server["port"]
    site = web.TCPSite(runner, bind, port)
    await site.start()
    log.info("%s %s 시작: http://%s:%s/api/v1 (%s)", NAME, __version__, bind, port,
             "가짜 카드 모드" if fake else "udev")

    loop = asyncio.get_running_loop()
    if fake:
        detector = FakeDetector(loop, manager.on_device_event, args.fake_cards)
    else:
        detector = UdevDetector(loop, manager.on_device_event)
    manager.detector = detector
    detector.start()

    stop = asyncio.Event()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop.set)
        except (NotImplementedError, RuntimeError):
            pass        # Windows 개발 환경
    try:
        await stop.wait()
    finally:
        log.info("종료 중…")
        detector.stop()
        await manager.stop()
        await runner.cleanup()
        db.close()


def main() -> None:
    ap = argparse.ArgumentParser(prog="sd2drive", description="SD 카드 → Google Drive 업로드 브릿지")
    ap.add_argument("--fake-cards", metavar="DIR", help="개발용: 이 폴더의 하위 폴더를 카드로 취급")
    ap.add_argument("--bind", help="바인딩 주소 (기본: server.json)")
    ap.add_argument("--port", type=int, help="포트 (기본: server.json, 8765)")
    ap.add_argument("-v", "--verbose", action="store_true")
    args = ap.parse_args()
    try:
        asyncio.run(amain(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
