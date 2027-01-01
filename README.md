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
- `server/webapp/` the chat UI, served by the server as the web app at `/app/` and wrapped by the Windows app (`desktop/`).

## Ports
| Port | Use |
|---|---|
| 8443/tcp | app API + panel + web app at `/app/` (changeable) |
| 8443/udp | group-call media (same number as the app port) |
| 3478 udp/tcp | TURN |
| 5349/tcp | TURN over TLS (after SSL) |
| 49160-49999/udp | media relay |

## Android app
- Google-free: no Firebase. A quiet background connection keeps calls ringing; on Xiaomi/Huawei also allow Autostart.
- First launch: server address (shown in the SSH menu), phone number, then a new password.
- Friends by phone number with requests, block, auto-block after repeated rejections.
- Chat with reply, edit and delete-for-everyone, read ticks and typing.
- Photos and files (Telegram-like): up to 100 MB each, 200 MB per user per week, kept 60 days.
- Voice and video calls (WebRTC) relayed through your own TURN server by default.
- Voice messages, BUZZ (doorbell chime), Saved Messages (200 MB of your own space by default), meow ringtones or your own (up to 30 s).
- English and Persian (RTL).

## Photos and files
- Stored on the server under `<data_dir>/files/` (default `/var/lib/callmeow/files/`), streamed to disk.
- Limits, changeable in the panel (Settings) or with `callmeow-server set max_file_mb|weekly_quota_mb|file_retention_days N`:
  100 MB per file, 200 MB uploaded per user per week (ISO week, Monday 00:00 in the server's time zone; deleting a file frees its quota), files deleted after 60 days (the message stays as "file expired").
- The weekly quota is in megabytes since 0.9.0 (it was `weekly_quota_gb`). On update an old value converts by itself: the old default 200 becomes 200 MB, any other N becomes N×1024 MB. `set weekly_quota_gb N` still works and sets N×1024 MB.
- Saved Messages is separate: each user has its own space there (`saved_quota_mb`, 200 MB by default) that doesn't count against the weekly quota and never expires.
- Delete for everyone deletes the file from disk too. The panel shows each user's storage and this week's usage.
- Plan disk space: the server does not reserve any. If you put CallMeow behind nginx, set `client_max_body_size 100m;` (or your limit) and `proxy_request_buffering off;`.
- Backups from the menu cover users and messages, not the files themselves.

## Relays (people abroad)
A relay is a small server in another country. People there use the relay's address as their server address in the app; it passes them through to your main server, whose IP and domain they never see. Calls with them meet on the relay's own TURN server, so neither side learns the other's or the main server's address. People in the main server's country keep connecting to it directly.

1. Panel → Relays → enter the relay server's IP (and a name) → Add relay → Copy command.
2. Run the command as root on the relay (Ubuntu 20.04+ or Debian):
   ```bash
   bash <(curl -fsSL https://raw.githubusercontent.com/sahand363/callmeow/main/relay.sh) TOKEN
   ```
   It installs `callmeow-relay` and its own coturn (`callmeow-relay-turn`), picks free ports (anything already listening is left alone), opens them in ufw and checks that the main server answers.
3. Within a minute the panel shows the relay online with the address to give people, e.g. `203.0.113.7:8443`.

Needs: the relay can reach the main server's app port; people in the main country can reach the relay's TURN port and UDP media ports for calls with people abroad. The panel is never reachable through a relay. Update the app on both sides: older apps can't meet on a relay.

The token holds the TURN secret: keep it private. Removing a relay in the panel cuts off everyone using its address.

### Calls through a relay (0.7.1)
Phones at home often can't reach a relay abroad, so they never connect to it: their TURN goes to the main server's app port (TCP), and the relay keeps a few connections open to the main server that carry it on to the relay's coturn. Calls still meet on the relay, so people abroad never see the main server's address. Update the relay too (run its install command again).

## Group calls
Up to 8 people by default (panel → Settings, 2 to 16). The server forwards everyone's voice and camera (an SFU), so each phone uploads once however many people are in the call, and no phone sees another's address. Start one from the group icon on Home, add people from inside the call; the call stays open while anyone is in it, so the creator or anyone invited can leave and join again from the banner on Home.

Media uses UDP on the app's port number (8443/udp by default): open it in your provider's firewall. Server bandwidth grows with the square of the people: 8 people on video is roughly 8 × 7 × 0.6 Mbit/s ≈ 34 Mbit/s out.

## Ringtones
Two built-in meows: the classic one and "Meow of a pleading cat" by Heismark (Wikimedia Commons, public domain).
The BUZZ sound is a two-note doorbell chime synthesized for CallMeow.
Users can also record their own ringtone or pick a sound file, up to 30 seconds.

## Web app (0.9.0)

The server itself serves CallMeow in the browser at `https://<your server>/app/` (the SSH menu and
the panel's App tab show the exact link). Nothing to install, nothing loaded from other sites.

- Sign in with the same phone number and password as on the phone (new accounts are made in the
  Android app). The server address is the page's own, so there is no address field.
- Everything the Windows app does: friends, Saved Messages, text, emoji, stickers, photos and
  files (button, drag and drop, paste), voice message playback, BUZZ, read ticks, typing.
- 1:1 voice and video calls with anyone on the Android app or the web app: incoming calls ring
  (meow) with accept and decline, mute, camera on/off, hang up and a call timer. Calls go through
  your TURN server exactly like the phone's. Browsers only allow the microphone and camera over
  HTTPS, so calls need SSL (menu → SSL); over plain http the web app still chats.
- Group calls: join them from the phone.
- Installable (PWA): "Install app" in Chrome or Edge on a PC, "Add to Home screen" on Android.
  Only the app's own files are cached; messages, files and calls always come from the server.
- Notifications while a CallMeow tab or the installed app is open. There is no Web Push on
  purpose: it would go through Google's or Mozilla's servers.
- Works on phones too (one column on narrow screens).
- The panel can turn it off (Settings → Web app enabled); `/app/` then answers "not found".
  From SSH: `callmeow-server set web_app false` and restart CallMeow.

### Several devices
You can be signed in on your phone, the web app and Windows at the same time. A call rings on
all of them; answer or decline on one and the others stop ringing. Reading a chat on one clears
its unread count on the others. In the web and Windows apps, menu (⋮) → Devices lists every
sign-in (device and date) and can sign out one device or all the others.

## Windows app (chat)

`desktop/` is a small Windows app (Tauri 2) for chatting from a PC: friends, Saved Messages,
text, emoji, stickers, photos and files (button, drag and drop, paste), voice message playback,
BUZZ, read ticks, typing and Windows notifications. Calls stay on the phone; an incoming call
shows a notice. Sign in with the same server address, phone number and password as on the phone
(new accounts are made in the Android app). Each release attaches `CallMeow-Windows-Setup.exe`.
Since 0.9.0 it uses the same UI files as the web app, from `server/webapp/` (see
`desktop/src-tauri/tauri.conf.json`, `frontendDist`).

## Release
1. Add two repository secrets once (Settings > Secrets and variables > Actions): `KEYSTORE_BASE64` and `KEYSTORE_PASSWORD`, so every APK is signed with the same key and updates install over the old one.
2. Publish a release with a new tag `vX.Y.Z`. GitHub Actions builds the server for amd64/arm64 and the APK and attaches them to the release, which the installer and the menu's Update use.
