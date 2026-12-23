#!/usr/bin/env bash
# CallMeow relay installer — run on the relay server (another country), as root:
#   bash <(curl -fsSL https://raw.githubusercontent.com/sahand363/callmeow/main/relay.sh) TOKEN
# The TOKEN comes from the main server's panel → Relays → Add relay → Copy command.
# Users abroad connect to this server; it passes them through to the main server, which
# they never see. Calls with them meet on this server's own TURN (coturn).
set -euo pipefail

TOKEN="${1:-}"
REPO="${CALLMEOW_REPO:-sahand363/callmeow}"
DL="https://github.com/${REPO}/releases/latest/download"
ETC=/etc/callmeow-relay
BIN=/usr/local/bin/callmeow-relay
CONF="$ETC/relay.json"
TURNCONF="$ETC/turnserver.conf"

c_o=$'\e[38;5;215m'; c_g=$'\e[38;5;114m'; c_r=$'\e[38;5;203m'; c_d=$'\e[2m'; c_0=$'\e[0m'
say()  { echo -e "${c_o}=^.^=${c_0} $*"; }
ok()   { echo -e "  ${c_g}✓${c_0} $*"; }
die()  { echo -e "  ${c_r}✗ $*${c_0}"; exit 1; }

[[ $EUID -eq 0 ]] || die "Run as root (sudo -i)."
[[ -n "$TOKEN" ]] || die "Usage: relay.sh TOKEN   (copy the whole command from the panel → Relays)"
. /etc/os-release 2>/dev/null || true
[[ "${ID:-}" == "ubuntu" || "${ID_LIKE:-}" == *ubuntu* || "${ID:-}" == "debian" ]] || die "Ubuntu (20.04+) or Debian is required."
case "$(uname -m)" in
  x86_64|amd64) ARCH=amd64 ;;
  aarch64|arm64) ARCH=arm64 ;;
  *) die "Unsupported CPU: $(uname -m)" ;;
esac

echo
echo -e "${c_o}   /\\_/\\   ${c_0}"
echo -e "${c_o}  ( o.o )  CallMeow relay installer${c_0}"
echo -e "${c_o}   > ^ <   ${c_d}a cat door to your main server${c_0}"
echo

# --- port checks ---------------------------------------------------------------
# Our own services are stopped before checking, so anything still listening belongs to
# something else on this machine and its port is left alone.
port_owner() { # proto port -> process name or empty
  local flag=-ltnpH; [[ $1 == udp ]] && flag=-lunpH
  ss $flag "sport = :$2" 2>/dev/null | grep -o 'users:(("[^"]*' | head -1 | sed 's/users:(("//' || true
}
port_busy() { [[ -n "$(port_owner "$1" "$2")" ]]; }
pick_port() { # want protos... -> first free port
  local want=$1; shift
  local c p ok
  for c in "$want" 8443 2053 2083 2087 2096 8880 9443 10443 11443 12443 20443 30443 $(seq 40000 40100); do
    ok=1; for p in "$@"; do port_busy "$p" "$c" && ok=0; done
    [[ $ok == 1 ]] && { echo "$c"; return; }
  done
  echo ""
}
range_free() { # lo hi -> how many UDP ports in the range are taken
  ss -lunH 2>/dev/null | awk '{print $4}' | sed 's/.*://' | awk -v lo="$1" -v hi="$2" '$1>=lo && $1<=hi' | wc -l
}

say "Installing packages…"
export DEBIAN_FRONTEND=noninteractive
coturn_was_active=0
systemctl is-active --quiet coturn 2>/dev/null && coturn_was_active=1
apt-get update -qq || echo "  (some package sources failed to update; continuing)"
apt-get install -y -qq curl ca-certificates jq coturn iproute2 >/dev/null
# the packaged coturn.service would take port 3478 for itself; we run our own instance
if [[ $coturn_was_active == 0 ]]; then systemctl disable --now coturn >/dev/null 2>&1 || true; fi
ok "curl, jq, coturn"

say "Downloading CallMeow (${ARCH})…"
tmp=$(mktemp -d)
curl -fsSL "${DL}/callmeow-server-linux-${ARCH}" -o "$tmp/server" || die "Download failed. Is there a release on github.com/${REPO}?"
systemctl stop callmeow-relay callmeow-relay-turn 2>/dev/null || true
install -m 755 "$tmp/server" "$BIN"
rm -rf "$tmp"
ok "callmeow relay $("$BIN" version)"

say "Checking ports…"
cur() { [[ -f "$CONF" ]] && jq -r ".$1 // empty" "$CONF" || true; }
WANT_APP=$(cur listen | sed 's/.*://'); WANT_APP=${WANT_APP:-8443}
WANT_TURN=$(cur turn_port); WANT_TURN=${WANT_TURN:-3478}
APP_PORT=$(pick_port "$WANT_APP" tcp)
TURN_PORT=$(pick_port "$WANT_TURN" tcp udp)
[[ -n "$APP_PORT" && -n "$TURN_PORT" ]] || die "Couldn't find free ports. Free some ports and run again."
[[ "$APP_PORT" != "$TURN_PORT" ]] || TURN_PORT=$(pick_port 3479 tcp udp)
for pair in "app:$WANT_APP:$APP_PORT:tcp" "TURN:$WANT_TURN:$TURN_PORT:tcp"; do
  IFS=: read -r name want got proto <<<"$pair"
  if [[ "$want" != "$got" ]]; then
    echo -e "  ${c_o}!${c_0} $name port $want is used by $(port_owner $proto "$want"); using ${c_o}$got${c_0} instead"
  else
    ok "$name port $got is free"
  fi
done
MIN=49160; MAX=49999
for lo in 49160 50160 51160 52160 53160; do
  if [[ $(range_free $lo $((lo+839))) -eq 0 ]]; then MIN=$lo; MAX=$((lo+839)); break; fi
done
ok "call media ports UDP $MIN-$MAX"

say "Reading the token…"
out=$("$BIN" relay-init "$TOKEN" "$APP_PORT" "$TURN_PORT" "$CONF" 2>&1) || die "The token didn't work: $out"
SECRET=$(sed -n 1p <<<"$out"); RELAY_IP=$(sed -n 2p <<<"$out")
PUBIP=$(curl -fsS4 --max-time 5 https://api.ipify.org 2>/dev/null || curl -fsS4 --max-time 5 https://ifconfig.me 2>/dev/null || hostname -I | awk '{print $1}')
if [[ -n "$RELAY_IP" && -n "$PUBIP" && "$RELAY_IP" != "$PUBIP" ]]; then
  echo -e "  ${c_o}!${c_0} The panel has this relay as ${RELAY_IP}, but this server's public IP looks like ${PUBIP}."
  echo -e "    ${c_d}If that's wrong, remove the relay in the panel and add it again with the right IP.${c_0}"
fi
ok "Config at $CONF"

say "Configuring TURN (coturn)…"
PRIV=$(hostname -I | awk '{print $1}')
{
  echo "# generated by callmeow relay — edits are overwritten"
  echo "listening-port=$TURN_PORT"
  echo "no-tls"
  echo "no-dtls"
  if [[ -n "$PRIV" && "$PRIV" != "$RELAY_IP" ]]; then echo "external-ip=$RELAY_IP/$PRIV"; echo "relay-ip=$PRIV"
  else echo "external-ip=$RELAY_IP"; echo "relay-ip=$RELAY_IP"; fi
  echo "min-port=$MIN"
  echo "max-port=$MAX"
  echo "use-auth-secret"
  echo "static-auth-secret=$SECRET"
  echo "realm=callmeow"
  echo "fingerprint"
  echo "no-cli"
  echo "no-multicast-peers"
  echo "no-software-attribute"
  echo "stale-nonce=600"
  echo "user-quota=12"
  echo "total-quota=1200"
  for n in 0.0.0.0-0.255.255.255 10.0.0.0-10.255.255.255 100.64.0.0-100.127.255.255 127.0.0.0-127.255.255.255 \
           169.254.0.0-169.254.255.255 172.16.0.0-172.31.255.255 192.168.0.0-192.168.255.255; do
    echo "denied-peer-ip=$n"
  done
  echo "pidfile=/run/callmeow-relay-turn/turnserver.pid"
  echo "log-file=syslog"
  echo "simple-log"
} > "$TURNCONF"
chmod 640 "$TURNCONF"; chgrp turnserver "$TURNCONF" 2>/dev/null || true
# coturn runs as turnserver: it must be able to enter the folder (relay.json inside stays 600)
chmod 750 "$ETC"; chgrp turnserver "$ETC" 2>/dev/null || true
ok "coturn on $TURN_PORT (UDP/TCP)"

say "Creating services…"
cat > /etc/systemd/system/callmeow-relay-turn.service <<EOF
[Unit]
Description=CallMeow relay TURN (coturn)
After=network-online.target
Wants=network-online.target

[Service]
User=turnserver
Group=turnserver
RuntimeDirectory=callmeow-relay-turn
ExecStart=/usr/bin/turnserver -c $TURNCONF
Restart=always
RestartSec=2
LimitNOFILE=65535
AmbientCapabilities=CAP_NET_BIND_SERVICE

[Install]
WantedBy=multi-user.target
EOF
cat > /etc/systemd/system/callmeow-relay.service <<EOF
[Unit]
Description=CallMeow relay
After=network-online.target
Wants=network-online.target

[Service]
ExecStart=$BIN relay $CONF
Restart=always
RestartSec=2
LimitNOFILE=65535
AmbientCapabilities=CAP_NET_BIND_SERVICE

[Install]
WantedBy=multi-user.target
EOF
id turnserver >/dev/null 2>&1 || sed -i 's/^User=turnserver$/User=root/; s/^Group=turnserver$/Group=root/' /etc/systemd/system/callmeow-relay-turn.service
systemctl daemon-reload
systemctl enable --now callmeow-relay-turn callmeow-relay >/dev/null 2>&1
systemctl restart callmeow-relay-turn callmeow-relay
ok "callmeow-relay and callmeow-relay-turn running"

if command -v ufw >/dev/null && ufw status | grep -q "Status: active"; then
  ufw allow "$APP_PORT"/tcp >/dev/null; ufw allow "$TURN_PORT" >/dev/null; ufw allow "$MIN:$MAX"/udp >/dev/null
  ok "Firewall ports opened"
fi

say "Checking the way to the main server…"
if r=$("$BIN" relay-check "$CONF" 2>&1); then
  ok "Main server reachable"
else
  echo -e "  ${c_r}✗${c_0} The main server didn't answer ($r)."
  echo -e "    ${c_d}Check that the main server's app port is open to this IP. The relay keeps trying.${c_0}"
fi

echo
say "If your provider has its own firewall, open these ports there:"
echo -e "  ${c_d}TCP $APP_PORT (app), TCP+UDP $TURN_PORT (TURN), UDP $MIN-$MAX (call media)${c_0}"
echo
say "${c_g}Relay installed!${c_0} Give people abroad this server address in the app:"
echo -e "  ${c_o}${RELAY_IP:-$PUBIP}:${APP_PORT}${c_0}"
echo -e "  ${c_d}The panel shows it under Relays within a minute. Logs: journalctl -u callmeow-relay${c_0}"
