# 密语 / Miyu

**English** | [简体中文](README.zh-CN.md)

A self-hosted encrypted messenger. There's an Android app and a small relay; the
relay stores ciphertext and public keys, nothing else.

I wrote it because I wanted a chat app where the server is mine and the keys
aren't. The relay has been running on a NAS at home since late 2025.

## What it does

- One-to-one chats on the Signal protocol: PQXDH to set up a session, Double
  Ratchet for every message after that. Private keys stay on the phone.
- Groups of up to 16 people. Every member has their own sender key. When the
  roster changes, all the keys are rotated, so someone who was removed can't read
  what comes next.
- Photos, files and videos. Images get re-encoded before upload, a small
  thumbnail is sent first, and blobs are padded to fixed sizes.
- Adding a contact by QR code. The code carries the person's identity key, so the
  relay can't swap it later without the first message failing.
- No Google services. QR scanning uses CameraX and ZXing; message delivery uses a
  foreground service holding one SSE connection. It runs on de-Googled ROMs.
- Notifications don't show message text unless you turn that on. Per-chat mute and
  a quiet window are in the app.
- Other apps can share links and files into a chat.

## What the relay stores

| It keeps | It never has |
| --- | --- |
| ciphertext envelopes, all 4096 bytes | message contents |
| encrypted attachments | file keys, file names |
| a random device id per install | phone numbers, emails, contacts |
| who sent each message | group rosters |
| messages the recipient hasn't acked yet | anything after the ack |

So it can still tell who talks to whom, when, and how often. Any relay can. The
rest of the limits are listed in [SECURITY.md](SECURITY.md).

## Layout

```
server/    relay: Node 22, no npm dependencies, SQLite, SSE
client/    Android app: Kotlin, Compose, libsignal-android
deploy/    Docker, VPS with systemd + Caddy, nginx, Cloudflare Tunnel
```

Each folder has its own README.

## Running it

### Relay

```bash
git clone https://github.com/diaogit/miyu.git
cd miyu/server
cp .env.example .env
sudo docker compose up -d --build
curl -s localhost:9999/healthz
```

[Docker is one option.](deploy/README.md) The relay is a single Node process, so
a VPS with systemd and Caddy works fine too, and so does a Cloudflare Tunnel if
you have no public IP. In every case you need TLS in front of it: the relay itself
speaks plain HTTP on port 9999.

### Android app

```bash
cd miyu/client
export JAVA_HOME=/path/to/jdk17
gradle :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

A debug build installs without any signing setup. For a release build, copy
`keystore.properties.example` to `keystore.properties`, point it at your key, and
run `:app:assembleRelease`.

### Pairing two phones

1. On the first phone, enter your relay URL and tap 创建身份并连接.
2. Open 我的 → 我的二维码 on the first phone, and scan it from the second one via
   我的 → 添加联系人 → 扫码添加.
3. If you care about the relay not being able to sit in the middle, compare the
   safety number once. The chat header has a lock button for it.

## Attachment size

The app refuses files over 60 MiB. That number is `BuildConfig.MAX_UPLOAD_MB`, and
it exists for one reason: Cloudflare rejects proxied request bodies above 100 MB,
and most self-hosted setups put the relay behind a tunnel.

If your relay runs on a VPS with Caddy or nginx terminating TLS, there is no such
limit. Rebuild the app with a bigger cap and raise the relay's ceiling to match:

```bash
gradle :app:assembleRelease -PmaxUploadMb=500
```

```ini
ATTACHMENT_MAX_BYTES=524288000
```

Uploads are written to disk as they arrive, so memory isn't what limits you; disk
space and your uplink are. Attachments go up in one piece, no chunking, so an
interrupted upload starts again from zero.

## Two things worth knowing

**The relay can be the man in the middle.** Until you compare the safety number,
a malicious relay could hand both phones its own keys. Scanning a QR invite pins
the key at that moment; the safety number confirms it later. Skip both and you are
trusting whoever runs the server. That's how this protocol family works, and it's
true of Signal too.

**Background delivery depends on one foreground service.** There's no push
service, deliberately: no Google, no third party. If your phone's battery saver
kills the service, messages arrive next time you open the app. Doze does the same
thing while the screen is off for a long time.

## Status

Working but early. I've tested it on one physical phone and an emulator against a
relay on a NAS: registration, PQXDH handshake, attachments, groups with roster
changes, QR invites, profile sharing, share sheet, background delivery.
[client/README.md](client/README.md) has the list of what was and wasn't actually
verified.

Issues and pull requests are welcome.

## License

AGPL-3.0. The client links libsignal, which is AGPL-3.0, so the whole thing has to
be. In practice: if you modify the relay and host it for other people, you owe
them the modified source. See [LICENSE](LICENSE).
