# 密语 / Miyu

**English** · [简体中文](README.zh-CN.md)

An end-to-end encrypted messenger you can host yourself: an Android client, and a
relay that only ever stores ciphertext.

No phone number, no email, no account. The identity is a key pair generated on
the device; the server knows nothing but a random device id.

```
   ┌──────────────┐        fixed 4096-byte envelopes        ┌──────────────┐
   │ Android app  │ ───────────────────────────────────────▶ │    relay     │
   │  PQXDH +     │ ◀───────────────── SSE ───────────────── │  Node + SQLite│
   │ DoubleRatchet│                                          │  (self-host) │
   └──────────────┘                                          └──────────────┘
        keys never leave the phone            stores ciphertext, public keys
```

## Features

- **1:1 chat** on the Signal protocol: PQXDH (X25519 + Kyber-1024) for session
  setup, Double Ratchet for every message — forward secrecy and post-compromise
  security, both real, not marketing.
- **Groups up to 16 people** built on Signal sender keys. Roster changes bump an
  epoch and rotate every member's key, so a removed member cannot read anything
  sent afterwards.
- **Photos, files, videos** with a 60 MB default ceiling (see below). Images are
  re-encoded before upload (a 23 MB photo becomes ~40 KB), a thumbnail goes first,
  and everything is padded to uniform sizes so the relay cannot tell a sticker
  from a video.
- **QR invites**: the invite carries the sender's identity key, so adding a
  contact pins their key out-of-band and the relay cannot swap it later.
- **No Google dependencies**: QR scanning uses CameraX + ZXing, delivery uses a
  foreground service holding one SSE connection. It works on de-Googled ROMs.
- **Quiet by design**: notifications are content-free by default, do-not-disturb
  has a per-chat mute and an overnight window, and the app never uses wake locks
  or alarms.
- **Share sheet**: links and media from other apps go straight into a chat.

## What the relay knows

| Kept | Never kept |
|---|---|
| ciphertext envelopes, all exactly 4096 bytes | message contents |
| encrypted attachment blobs | file keys, file names |
| pseudonymous device ids | phone numbers, emails, contacts |
| sender id per message | group membership |
| unacked messages until they are acked | history after ack, read state |

It can still see **who talks to whom, when, and how often** — that is inherent to
any relay, and it is listed in [`SECURITY.md`](SECURITY.md) rather than hidden.

## Repository layout

```
server/    relay: Node 22, zero npm dependencies, SSE, SQLite
client/    Android app: Kotlin, Compose, libsignal-android
deploy/    deployment recipes (Docker, VPS + systemd, nginx, Cloudflare Tunnel)
```

Each folder has its own README with the API contract or the build instructions.

## Quick start

### 1. Run a relay

```bash
git clone https://github.com/diaogit/miyu.git
cd miyu/server
cp .env.example .env
sudo docker compose up -d --build
curl -s localhost:9999/healthz      # {"ok":true,...}
```

Any of these works too — see [`deploy/README.md`](deploy/README.md) for the
full matrix:

- **VPS + systemd + Caddy** (no Docker), TLS handled by Caddy
- **VPS + nginx**, if you already run nginx
- **Behind Cloudflare Tunnel**, for hosts without a public IP

Whatever you choose, put TLS in front: the relay speaks plain HTTP on 9999.

#### About that 60 MB attachment limit

It is **not** a protocol limit, and it is **not** a hard limit for your own
deployment. The chain is:

| Layer | Default | Where it comes from |
|---|---|---|
| client | 60 MiB | `BuildConfig.MAX_UPLOAD_MB`, chosen so one upload stays under Cloudflare's 100 MB per-request proxy limit |
| relay | 64 MiB | `ATTACHMENT_MAX_BYTES` in `.env.example` |
| Cloudflare | 100 MB per request | only when the relay sits behind a Cloudflare Tunnel |

**Cloudflare's ceiling only applies if you put Cloudflare in front.** On a public
VPS with Caddy or nginx terminating TLS, there is no proxy cap — raise both
numbers and rebuild:

```bash
# client
gradle :app:assembleRelease -PmaxUploadMb=500      # 500 MiB
# relay
ATTACHMENT_MAX_BYTES=524288000
```

Uploads are streamed straight to disk, so the relay's RAM is not the limit; the
only real constraints are disk space and your uplink. The stored blob is the
ciphertext (plaintext + 16 byte GCM tag) rounded up to a multiple of 64 KiB, and
attachments are not chunked, so a dropped upload starts over.

### 2. Build the app

```bash
cd miyu/client
export JAVA_HOME=/path/to/jdk17
gradle :app:assembleDebug          # installable APK, no signing setup needed
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

For a release build, copy `keystore.properties.example` to
`keystore.properties`, point it at your key, and run `:app:assembleRelease`.

### 3. Pair two phones

1. On the first phone enter your relay URL and tap **创建身份并连接**.
2. Open **我的 → 我的二维码**, and let the other phone scan it
   (**我的 → 添加联系人 → 扫码添加**).
3. Compare the safety number once (**🔒 in the chat header**) if you care about
   the relay not being able to man-in-the-middle — see below.

## Security notes

The cryptography is libsignal, not something written for this project:

- X3DH/PQXDH session setup with one-time prekeys,
- Double Ratchet with per-message keys and skipped-key handling for out-of-order
  delivery,
- Sender Keys for groups,
- the local vault is AES-256-GCM sealed with a non-exportable Android Keystore key.

Two properties you should understand before trusting it:

1. **The relay can still substitute an identity key** unless you verify the safety
   number out of band. Scanning a QR invite pins the key at that moment; verifying
   the safety number confirms it later. This is true of every messenger built on
   this protocol family.
2. **Background delivery depends on the foreground service staying alive.** There
   is no push service, by design (no Google, no third party). Aggressive task
   killers will still stop it; Android Doze delays delivery until the device
   wakes.

Read [`SECURITY.md`](SECURITY.md) for the full threat model and the list of known
limitations.

## Status

Early but working. Verified end to end on a real Android runtime: registration,
PQXDH handshake, attachments with compression and thumbnails, groups with roster
changes, QR invites, profile sharing, share-sheet intake, background delivery.
The `client/README.md` keeps an honest "verified / not verified" list.

Contributions are welcome — issues and pull requests.

## License

**AGPL-3.0.** The client links `libsignal` (AGPL-3.0), so the combined work has to
be AGPL too. In practice: if you host a modified relay for others, you must offer
them the modified source. See [`LICENSE`](LICENSE).
