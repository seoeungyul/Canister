#!/usr/bin/env bash
# sd2drive 설치/업데이트 (명세 §13). 다시 실행하면 업데이트된다 (멱등).
#   sudo ./install.sh
set -euo pipefail

if [[ $EUID -ne 0 ]]; then
    echo "root 로 실행하세요: sudo $0" >&2
    exit 1
fi

SRC="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST=/opt/sd2drive
ETC=/etc/sd2drive
VAR=/var/lib/sd2drive

echo "== 1/6 apt 패키지"
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq python3 python3-aiohttp python3-pyudev python3-pil libimage-exiftool-perl \
    exfatprogs dosfstools util-linux avahi-daemon qrencode git curl unzip

echo "== 2/6 rclone (공식 설치 스크립트, armhf = linux-arm-v7)"
if command -v rclone >/dev/null 2>&1; then
    echo "rclone 있음: $(rclone version | head -n1) — 최신으로 갱신 시도"
fi
# 이미 최신이면 install.sh 가 exit 3 을 낸다
curl -fsSL https://rclone.org/install.sh | bash || [[ $? -eq 3 ]]

echo "== 3/6 코드 배치 → $DEST"
if [[ -d "$SRC/.git" ]]; then
    git -C "$SRC" submodule update --init --recursive
fi
if [[ ! -f "$SRC/vendor/epc/epc.py" ]]; then
    echo "vendor/epc/epc.py 가 없습니다. git submodule update --init 을 확인하세요." >&2
    exit 1
fi
mkdir -p "$DEST"
# 코드만 복사 (설정/데이터는 /etc, /var 에 있으므로 덮어써도 안전)
rm -rf "$DEST/sd2drive" "$DEST/vendor"
cp -r "$SRC/sd2drive" "$DEST/"
mkdir -p "$DEST/vendor/epc"
cp "$SRC/vendor/epc/epc.py" "$SRC/vendor/epc/LICENSE" "$DEST/vendor/epc/" 2>/dev/null || cp "$SRC/vendor/epc/epc.py" "$DEST/vendor/epc/"
find "$DEST" -name '__pycache__' -type d -prune -exec rm -rf {} +
VERSION=$(python3 -c "import sys; sys.path.insert(0,'$DEST'); import sd2drive; print(sd2drive.__version__)")

echo "== 4/6 설정 / 토큰 / 디렉터리"
install -d -m 700 "$ETC"
install -d -m 755 "$VAR" "$VAR/staging" "$VAR/sonydb-backups" /media/sd2drive
if [[ ! -s "$ETC/token" ]]; then
    python3 -c "import secrets; print(secrets.token_urlsafe(32))" > "$ETC/token"
fi
chmod 600 "$ETC/token"
if [[ ! -f "$ETC/server.json" ]]; then
    echo '{ "bind": "0.0.0.0", "port": 8765 }' > "$ETC/server.json"
fi
touch "$ETC/rclone.conf"
chmod 600 "$ETC/rclone.conf"
PORT=$(python3 -c "import json; print(json.load(open('$ETC/server.json')).get('port', 8765))")

echo "== 5/6 systemd / avahi"
install -m 644 "$SRC/systemd/sd2drive.service" /etc/systemd/system/sd2drive.service
sed -e "s/@PORT@/$PORT/" -e "s/@NAME@/$(hostname)/" -e "s/@VERSION@/$VERSION/" \
    "$SRC/avahi/sd2drive.service" > /etc/avahi/services/sd2drive.service
cat > /usr/local/bin/sd2drive-pair <<EOF
#!/bin/sh
cd $DEST && exec /usr/bin/python3 -m sd2drive.pair "\$@"
EOF
chmod 755 /usr/local/bin/sd2drive-pair
systemctl daemon-reload
systemctl enable --now avahi-daemon
systemctl reload avahi-daemon 2>/dev/null || true
systemctl enable sd2drive
systemctl restart sd2drive

echo "== 6/6 완료 (sd2drive $VERSION)"
echo
/usr/local/bin/sd2drive-pair
cat <<'EOF'

----------------------------------------------------------------
Google Drive 연결 (둘 중 하나):
  A) 브라우저가 있는 PC 에서:  rclone authorize "drive"
     → 출력된 JSON 토큰을 앱의 [설정 → Drive → 토큰 등록]에 붙여넣기
     (본인 Google Cloud OAuth client ID 사용 권장:
      rclone authorize "drive" "<client_id>" "<client_secret>" 후 앱에서 client id/secret 도 입력)
  B) SSH 로:  sudo rclone config --config /etc/sd2drive/rclone.conf
     → remote 이름 gdrive, 종류 drive
상태 확인:  journalctl -u sd2drive -f
----------------------------------------------------------------
EOF
