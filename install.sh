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

# --- port checks -------------------------------------------------------------
# A port counts as busy when something other than CallMeow/coturn listens on it.
port_owner() { # proto port -> process name or empty
  local flag=-ltnpH; [[ $1 == udp ]] && flag=-lunpH
  ss $flag "sport = :$2" 2>/dev/null | grep -o 'users:(("[^"]*' | head -1 | sed 's/users:(("//' || true
}
port_busy() { # proto port
  local o; o=$(port_owner "$1" "$2")
  [[ -n "$o" && "$o" != callmeow-server && "$o" != turnserver ]]
}
pick_port() { # want protos... -> first free port starting at want, tried across a candidate list
  local want=$1; shift
  local c p ok
  for c in "$want" 8443 2053 2083 2087 2096 8880 9443 10443 11443 12443 20443 30443; do
    ok=1; for p in "$@"; do port_busy "$p" "$c" && ok=0; done
    [[ $ok == 1 ]] && { echo "$c"; return; }
  done
  for c in $(seq 40000 40100); do
    ok=1; for p in "$@"; do port_busy "$p" "$c" && ok=0; done
    [[ $ok == 1 ]] && { echo "$c"; return; }
  done
  echo ""
}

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
if ! apt-get update -qq; then
  echo "  (some package sources failed to update, e.g. a blocked third-party repo; continuing)"
fi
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

say "Checking ports…"
cur() { [[ -f "$ETC/config.json" ]] && jq -r ".$1 // empty" "$ETC/config.json" || true; }
WANT_PANEL=$(cur listen | sed 's/.*://'); WANT_PANEL=${WANT_PANEL:-8443}
WANT_TURN=$(cur turn_port); WANT_TURN=${WANT_TURN:-3478}
WANT_TLS=$(cur turn_tls_port); WANT_TLS=${WANT_TLS:-5349}
PANEL_PORT=$(pick_port "$WANT_PANEL" tcp udp)   # UDP of the same number: group-call media
TURN_PORT=$(pick_port "$WANT_TURN" tcp udp)
TLS_PORT=$WANT_TLS
if [[ "$TLS_PORT" != 0 ]]; then TLS_PORT=$(pick_port "$WANT_TLS" tcp); fi
[[ -n "$PANEL_PORT" && -n "$TURN_PORT" && -n "$TLS_PORT" ]] || die "Couldn't find free ports. Free some ports and run again."
for pair in "panel/app (TCP+UDP):$WANT_PANEL:$PANEL_PORT:tcp" "TURN:$WANT_TURN:$TURN_PORT:tcp" "TURN-TLS:$WANT_TLS:$TLS_PORT:tcp"; do
  IFS=: read -r name want got proto <<<"$pair"
  if [[ "$want" != "$got" ]]; then
    echo -e "  ${c_o}!${c_0} $name port $want is used by $(port_owner $proto "$want"); using ${c_o}$got${c_0} instead"
  else
    ok "$name port $got is free"
  fi
done
busy_relay=$(ss -lunH 2>/dev/null | awk '{print $4}' | sed 's/.*://' | awk '$1>=49160 && $1<=49999' | wc -l)
if [[ $busy_relay -gt 50 ]]; then echo -e "  ${c_o}!${c_0} $busy_relay of the relay ports 49160-49999 are in use; calls may fail under load"; fi
for p in 443 80; do if port_busy tcp $p; then echo -e "  ${c_d}  port $p is used by $(port_owner tcp $p) (fine: CallMeow doesn't need it; SSL borrows 80 for ~1 min)${c_0}"; fi; done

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
"$BIN" set listen ":$PANEL_PORT" >/dev/null
"$BIN" set turn_port "$TURN_PORT" >/dev/null
"$BIN" set turn_tls_port "$TLS_PORT" >/dev/null
ok "Config at $ETC/config.json"

say "Configuring TURN relay (coturn)…"
"$MENU" write-turn-config
sed -i 's/^#\?TURNSERVER_ENABLED=.*/TURNSERVER_ENABLED=1/' /etc/default/coturn 2>/dev/null || echo "TURNSERVER_ENABLED=1" >> /etc/default/coturn
systemctl enable --now coturn >/dev/null 2>&1 && systemctl restart coturn
ok "coturn on $TURN_PORT (UDP/TCP), relay ports 49160-49999"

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
  ufw allow "$PORT" >/dev/null; ufw allow "$TURN_PORT" >/dev/null; ufw allow "$TLS_PORT"/tcp >/dev/null; ufw allow 49160:49999/udp >/dev/null
  ok "Firewall ports opened"
fi

echo
say "If your provider has its own firewall, open these ports there:"
echo -e "  ${c_d}TCP $PORT (panel/app), UDP $PORT (group calls), TCP+UDP $TURN_PORT (TURN), TCP $TLS_PORT (TURN-TLS), UDP 49160-49999 (call media)${c_0}"
echo
say "${c_g}Installed!${c_0} Open the menu any time with: ${c_o}callmeow${c_0}"
sleep 1
exec "$MENU"
