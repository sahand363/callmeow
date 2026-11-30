#!/usr/bin/env bash
# CallMeow installer — https://github.com/sahand363/callmeow
# bash <(curl -fsSL https://raw.githubusercontent.com/sahand363/callmeow/main/install.sh)
set -euo pipefail

REPO="${CALLMEOW_REPO:-sahand363/callmeow}"
DL="https://github.com/${REPO}/releases/latest/download"
ETC=/etc/callmeow
DATA=/var/lib/callmeow
BIN=/usr/local/bin/callmeow-server
MENU=/usr/local/bin/callmeow

c_o=$'\e[38;5;215m'; c_g=$'\e[38;5;114m'; c_r=$'\e[38;5;203m'; c_d=$'\e[2m'; c_0=$'\e[0m'
say()  { echo -e "${c_o}=^.^=${c_0} $*"; }
ok()   { echo -e "  ${c_g}✓${c_0} $*"; }
die()  { echo -e "  ${c_r}✗ $*${c_0}"; exit 1; }

[[ $EUID -eq 0 ]] || die "Run as root (sudo -i)."
. /etc/os-release 2>/dev/null || true
[[ "${ID:-}" == "ubuntu" || "${ID_LIKE:-}" == *ubuntu* || "${ID:-}" == "debian" ]] || die "Ubuntu (20.04+) is required."

case "$(uname -m)" in
  x86_64|amd64) ARCH=amd64 ;;
  aarch64|arm64) ARCH=arm64 ;;
  *) die "Unsupported CPU: $(uname -m)" ;;
esac

echo
echo -e "${c_o}   /\\_/\\   ${c_0}"
echo -e "${c_o}  ( o.o )  CallMeow installer${c_0}"
echo -e "${c_o}   > ^ <   ${c_d}self-hosted calls, purr-fectly simple${c_0}"
echo

say "Installing packages…"
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq curl ca-certificates jq socat cron coturn sqlite3 iproute2 >/dev/null
systemctl stop coturn 2>/dev/null || true
ok "curl, jq, socat, coturn"

say "Downloading CallMeow (${ARCH})…"
tmp=$(mktemp -d)
curl -fsSL "${DL}/callmeow-server-linux-${ARCH}" -o "$tmp/server" || die "Download failed. Is there a release on github.com/${REPO}?"
curl -fsSL "${DL}/callmeow" -o "$tmp/menu" || die "Menu download failed."
install -m 755 "$tmp/server" "$BIN"
install -m 755 "$tmp/menu" "$MENU"
mkdir -p "$ETC" "$DATA/apk" "$DATA/backups"
chmod 700 "$ETC"
if curl -fsSL "${DL}/callmeow.apk" -o "$tmp/app.apk" 2>/dev/null; then
  install -m 644 "$tmp/app.apk" "$DATA/apk/callmeow.apk"
  curl -fsSL "${DL}/apk-version" -o "$DATA/apk/version" 2>/dev/null || true
  ok "Android APK"
fi
echo "$REPO" > "$ETC/repo"
rm -rf "$tmp"
ok "callmeow-server $("$BIN" version)"

PUBIP=$(curl -fsS4 --max-time 5 https://api.ipify.org 2>/dev/null || curl -fsS4 --max-time 5 https://ifconfig.me 2>/dev/null || hostname -I | awk '{print $1}')

FIRST=0
if [[ ! -f "$ETC/config.json" ]]; then
  FIRST=1
  "$BIN" version >/dev/null
  "$BIN" set public_ip "$PUBIP" >/dev/null   # creates config with random panel path + TURN secret
  ADMIN_PASS=$(tr -dc 'A-Za-z0-9' </dev/urandom | head -c 12)
  "$BIN" set-admin admin "$ADMIN_PASS" >/dev/null
  echo "$ADMIN_PASS" > "$ETC/.initial_password"; chmod 600 "$ETC/.initial_password"
else
  "$BIN" set public_ip "$PUBIP" >/dev/null
fi
ok "Config at $ETC/config.json"

say "Configuring TURN relay (coturn)…"
"$MENU" write-turn-config
sed -i 's/^#\?TURNSERVER_ENABLED=.*/TURNSERVER_ENABLED=1/' /etc/default/coturn 2>/dev/null || echo "TURNSERVER_ENABLED=1" >> /etc/default/coturn
systemctl enable --now coturn >/dev/null 2>&1 && systemctl restart coturn
ok "coturn on 3478 (UDP/TCP), relay ports 49160-49999"

say "Creating service…"
cat > /etc/systemd/system/callmeow.service <<EOF
[Unit]
Description=CallMeow server
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=$BIN serve
Restart=always
RestartSec=2
LimitNOFILE=65535
AmbientCapabilities=CAP_NET_BIND_SERVICE

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable --now callmeow >/dev/null 2>&1
systemctl restart callmeow
ok "callmeow.service running"

PORT=$(jq -r '.listen' "$ETC/config.json" | sed 's/.*://')
if command -v ufw >/dev/null && ufw status | grep -q "Status: active"; then
  ufw allow "$PORT"/tcp >/dev/null; ufw allow 3478 >/dev/null; ufw allow 5349/tcp >/dev/null; ufw allow 49160:49999/udp >/dev/null
  ok "Firewall ports opened"
fi

echo
say "${c_g}Installed!${c_0} Open the menu any time with: ${c_o}callmeow${c_0}"
sleep 1
exec "$MENU"
