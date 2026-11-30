# CallMeow =^.^=

Minimal, self-hosted voice & video calls and chat. Your server, your rules.

## Install (Ubuntu 20.04+)

```bash
bash <(curl -fsSL https://raw.githubusercontent.com/sahand363/callmeow/main/install.sh)
```

After install the menu opens. Open it again any time with:

```bash
callmeow
```

The menu sets the panel login, gets an SSL certificate (port 80 is freed for about a minute, then restored), changes ports, backs up, updates and uninstalls.

## Parts
- `server/` Go server: REST API, WebSocket chat & call signaling, admin panel, SQLite.
- `scripts/callmeow` SSH menu.
- coturn TURN relay: calls go through your server by default.
- `android/` Android app (Kotlin, Jetpack Compose, WebRTC). Google-free.

## Ports
| Port | Use |
|---|---|
| 8443/tcp | app API + panel (changeable) |
| 3478 udp/tcp | TURN |
| 5349/tcp | TURN over TLS (after SSL) |
| 49160-49999/udp | media relay |

## Android app
- Google-free: no Firebase. A quiet background connection keeps calls ringing; on Xiaomi/Huawei also allow Autostart.
- First launch: server address (shown in the SSH menu), phone number, then a new password.
- Friends by phone number with requests, block, auto-block after repeated rejections.
- Chat with reply, edit and delete-for-everyone, read ticks and typing.
- Voice and video calls (WebRTC) relayed through your own TURN server by default.
- English and Persian (RTL).

## Release
1. Add two repository secrets once (Settings > Secrets and variables > Actions): `KEYSTORE_BASE64` and `KEYSTORE_PASSWORD`, so every APK is signed with the same key and updates install over the old one.
2. Publish a release with a new tag `vX.Y.Z`. GitHub Actions builds the server for amd64/arm64 and the APK and attaches them to the release, which the installer and the menu's Update use.
