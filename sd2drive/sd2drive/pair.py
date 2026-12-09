"""sd2drive-pair: 페어링 QR 출력 / 토큰 재발급 (명세 §9.9).

  sudo sd2drive-pair            QR 출력
  sudo sd2drive-pair --rotate   토큰 재발급 (기존 APK 연결 끊김) 후 QR 출력
"""

from __future__ import annotations

import argparse
import shutil
import socket
import subprocess
import sys
from urllib.parse import urlencode

from . import config, paths, system


def pair_url(name: str, host: str, port: int, token: str) -> str:
    return "sd2drive://pair?" + urlencode({"name": name, "host": host, "port": port, "token": token})


def main() -> int:
    ap = argparse.ArgumentParser(prog="sd2drive-pair")
    ap.add_argument("--rotate", action="store_true", help="토큰을 새로 발급 (기존 앱 연결이 끊김)")
    ap.add_argument("--host", help="QR 에 넣을 IP (기본: 자동)")
    args = ap.parse_args()

    tokens = config.TokenSource()
    token = tokens.get()
    if args.rotate or not token:
        token = config.generate_token()
        try:
            config.write_token(token)
        except PermissionError:
            print("토큰 파일을 쓸 권한이 없습니다. sudo 로 실행하세요.", file=sys.stderr)
            return 1
        print("새 토큰을 발급했습니다. 기존에 연결된 앱은 다시 페어링해야 합니다.\n")
    if not token:
        print(f"토큰을 읽을 수 없습니다: {paths.token_file()} (sudo 로 실행하세요)", file=sys.stderr)
        return 1

    server = config.load_server_config()
    name = server.get("name") or socket.gethostname()
    ips = [args.host] if args.host else system.ip_addresses()
    host = ips[0] if ips else f"{socket.gethostname()}.local"
    url = pair_url(name, host, int(server["port"]), token)

    if shutil.which("qrencode"):
        subprocess.run(["qrencode", "-t", "ansiutf8", url])
    else:
        print("(qrencode 가 없어 QR 을 그릴 수 없습니다: sudo apt install qrencode)")
    print(f"\n이름: {name}\n주소: {host}:{server['port']}")
    if len(ips) > 1:
        print(f"다른 IP: {', '.join(ips[1:])}")
    print(f"토큰: {token}\n\n앱에서 [QR 스캔]으로 위 코드를 찍거나, 수동 입력에 주소와 토큰을 넣으세요.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
