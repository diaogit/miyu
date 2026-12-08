# 密语 (Miyu) — Android client

1:1 end-to-end encrypted chat. The relay only ever sees fixed-size ciphertext.

- Session setup: **PQXDH** (X25519 + Kyber-1024) via `libsignal-android`
- Messages: **Double Ratchet** — forward secrecy and post-compromise security
- Local vault: AES-256-GCM sealed with a non-exportable Android Keystore key
- Server knowledge: ciphertext, pseudonymous device ids, message counters

## Build

Toolchain: **JDK 17**, Android SDK with **platform 36** and build-tools 36.1.0,
**NDK 27.2.12479018**, Gradle 8.10+ (AGP 8.10.1), Kotlin 2.1.21.

```bash
cd client
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk

gradle :app:assembleDebug            # locally installable, no signing needed
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

There is no Gradle wrapper committed, so either use your own `gradle` or run
`gradle wrapper` once to generate one.

Release builds (≈24 MB, `arm64-v8a` + `x86_64`) need a signing key:

```bash
cp keystore.properties.example keystore.properties   # edit it
keytool -genkeypair -v -keystore release.jks -alias miyu \
        -keyalg RSA -keysize 2048 -validity 10950
gradle :app:assembleRelease
```

`keystore.properties` and `*.jks` are git-ignored on purpose. **Keep the same key
for every update**, otherwise Android refuses to install over the previous build.

The libsignal native libraries ship stripped by the NDK; without it the APK grows
to ~200 MB, so the ABI filters and `jniLibs.excludes` in `app/build.gradle.kts`
are load-bearing.

## Usage

1. First launch: enter your relay URL, e.g. `https://chat.example.com`
   (whatever hostname terminates TLS in front of the relay — the app needs plain
   HTTPS, not a pinned certificate).
2. Tap **创建身份并连接**. The app generates the identity, signed prekey, Kyber
   prekey and 100 one-time prekeys, registers anonymously, and prints a device id.
3. Send that id to the other person through any channel, and add each other by
   pasting the id.
4. Optionally verify the **安全码** (safety number) out of band. Without this step
   the relay could in principle substitute a public key and sit in the middle.

Losing the phone means losing the identity: no phone number, no email, no
recovery, no server-side backup. That is the point.

## Sharing into 密语

The app registers as a share target, so it shows up in the system share sheet of
browsers, X, Bilibili, gallery apps and so on:

| Intent | MIME | Use |
|---|---|---|
| `ACTION_SEND` | `text/plain` | links and text (e.g. `https://b23.tv/...`) |
| `ACTION_SEND` | `image/*`, `video/*`, `application/pdf` | a single file |
| `ACTION_SEND_MULTIPLE` | `image/*`, `video/*` | up to 10 files |

Flow: share → 密语 → a "发送到" picker lists every conversation (groups first) →
tap one and the content is sent, then that chat opens. Text and files can arrive
together; a shared file is first copied into our own cache (the sender's read
grant dies with their activity) and then goes through the normal compress →
encrypt → upload pipeline.

### Links in messages

Bare URLs are underlined and tappable (tapping opens the system `ACTION_VIEW`, so
Bilibili or a browser handles it), and a long press on any text bubble copies the
whole message to the clipboard.

Hit testing is done manually rather than with Compose's `LinkAnnotation`: that
annotation installs its own pointer input which swallows the bubble's long-press,
and copying matters as much as tapping. A missing browser shows a toast instead
of crashing.

## Groups

Telegram-shaped groups, capped at **16 members**, built on Signal sender keys
with the relay unchanged:

- `+` moved into **我的**: 添加联系人 and 发起群聊 live there, the conversation
  list is clean and the "会话" title is gone.
- Creating a group picks contacts (max 15 + you) and generates a random 16-byte
  group id.
- Each member has their own sender key per group. The distribution message rides
  over the existing 1:1 ratchet (`t:"group"`), and every group message is
  encrypted once and then fanned out to each member's mailbox (`t:"gmsg"`).
- The relay still sees only 4096-byte envelopes addressed to individual devices:
  it cannot tell a group exists, how big it is, or who is in it.
- A roster change rotates the sender key under a **new** distribution id, so
  messages sent before the change stay decryptable.
- Every bubble shows an avatar: the peer's picture in 1:1 chats, and in groups
  the sender's own picture (initials placeholder when they never shared one).
- Tapping the group title opens 群聊信息: picture, members with the 群主 badge,
  添加成员, 移除, 改名, 退出群聊.
- Attachments work in groups too: the blob is uploaded once and the same
  ciphertext is fanned out, so a 16-member group costs one upload and 16 tiny
  envelopes.
- **Owner**: the creator. Only the owner can rename the group, change the group
  picture (uploaded as an E2EE blob and re-broadcast), and remove members;
  anyone can add members or leave.
- **Roster changes bump an epoch.** Every member rotates their sender key under a
  *new* distribution id on the next roster update, so a removed member cannot
  read anything sent afterwards while older messages stay decryptable. Messages
  from someone no longer in the roster are dropped.
- Leaving deletes the group and its history locally and hands ownership to the
  first remaining member.

## Background delivery (and why it is cheap)

A `remoteMessaging` foreground service holds one SSE connection while the app is
in the background. That type is **not** subject to the 6 h/day quota Android 15
puts on `dataSync`, so it survives.

Deliberate choices to keep it from being a battery hog:

| Behaviour | Detail |
|---|---|
| No polling loop | While the stream is up the server pushes; on connect it flushes whatever queued. A poll only runs when the stream cannot be established. |
| Backoff | Reconnect 3 s → 6 → 12 → 30 → 60 s with jitter, reset on a healthy connect. No tight reconnect loop on a flaky network. |
| No wake locks, no alarms | Nothing keeps the CPU awake; the service just owns a socket. |
| Silent foreground notification | Channel importance MIN, no sound, no vibration, no badge. |
| Server heartbeat 60 s | Halves the radio wakeups versus 25 s and still beats Cloudflare's 100 s idle timeout. |
| Doze is not fought | When Android dozes, the socket sleeps with it; messages arrive on wake. Nothing wakes the device on purpose. |
| Power-saver mode | Turns the service off entirely and drains the queue with a 15 minute WorkManager job. Lowest energy, delayed delivery. |

Notifications: one per conversation (grouped by conversation id), body is
"发来一条消息" unless 通知显示消息内容 is enabled; tapping opens that chat. Nothing
is posted while the app is on screen.

Do Not Disturb has three independent layers, all local — the relay is never told:

1. per-conversation mute (1 h / 8 h / forever, long-press a conversation),
2. global quiet window (e.g. 23:00–08:00, overnight supported),
3. while the app is in the foreground.

## Profile and adding contacts

The identity card is gone from the conversation list. Everything about "me" lives
behind the **我的** tab:

- avatar (gallery or camera, center-cropped to a 512x512 JPEG)
- nickname (max 32 chars)
- **my QR code**, which encodes an invite:

  ```
  e2ee:add/1?d=<deviceId>&k=<identityKey base64>&n=<nickname>
  ```

  Tap it once to reveal the same string as text; tapping the text only copies it
  and never toggles back.

### Profile sharing

Nickname and avatar are sent to contacts as a third message type on the same
ratchet, never as plain metadata:

```json
{"v":1,"t":"profile","n":"<nickname>","blob":"<id>","key":"<32B>","iv":"<12B>","size":2294}
```

The avatar travels as an encrypted blob (one-time AES-256-GCM key, 64 KiB padded),
so the relay sees the same thing it sees for any attachment. It is pushed when:

- the nickname or avatar changes (broadcast to every contact),
- a contact is added,
- the first message to a contact is sent.

`profile` messages never create a chat bubble; they only update the contact's name
and avatar. Peers without a photo fall back to a deterministic avatar (colour from
the device-id hash, glyph from the name), so the list never shows an empty slot.

Re-scanning an invite whose identity key differs from the one already pinned is
**refused** with an explanation, so an invite cannot silently undo the pin.
Long-press a conversation to delete the contact and start over.

The invite carries the sender's **identity public key**. Scanning it (or pasting
the text) pins that key on the receiver, so from then on libsignal refuses any
session whose bundle carries a different key — the relay can no longer swap a key
in the middle without the first message failing. It also means adding a contact
no longer consumes one of their one-time prekeys.

The **+** button asks which way you want to add a contact:

- **扫码添加** — opens the camera (CameraX + ZXing core, no Google Play services)
- **手动输入** — paste a device id or the text form of an invite

There is no remark field: the contact shows *their own* nickname, which arrives
with their profile message. Until then the display name is the first 8 characters
of their device id.

## Wire protocol

Envelope, exactly 4096 bytes (the relay rejects any other length):

```
byte 0        type   2 = SignalMessage, 3 = PreKeySignalMessage
bytes 1..4    length big endian, ciphertext length
bytes 5..     ciphertext (libsignal)
rest          zero padding
```

Key sizes are dictated by libsignal and enforced by the relay:

| material | bytes |
|---|---|
| Curve25519 public key (serialized) | 33 |
| signature | 64 |
| Kyber-1024 public key (serialized) | 1569 |

Plaintext payload is JSON so the format can grow without a protocol version bump:

```json
{"v":1,"t":"text","b":"hello"}
{"v":1,"t":"file","blob":"<128-bit id>","key":"<32B>","iv":"<12B>","name":"x.png","mime":"image/png","size":3819}
```

## Sending photos fast

Raw camera files are the reason photo sharing felt slow: a 23 MB JPEG over a phone
uplink is tens of seconds. Three things fix that, all on the sending side because
E2EE means the relay can never transcode:

1. **Re-encode by default** — longest edge 2048 px, JPEG q82. A 23 MB 48 MP photo
   becomes ~40 KB. The input row has a `压缩 / 原图` toggle for when you really want
   the original bytes.
2. **Size guard** — if re-encoding makes the file *bigger* (a flat PNG screenshot
   does), the original bytes are kept and the name/mime are left alone.
3. **Thumbnail first** — a 320 px preview is uploaded before the full file and
   travels in the same payload (`thumbBlob/thumbKey/thumbIv/thumbSize`), so the
   other side sees the picture immediately and the full one swaps in when it lands.
4. **Progress** — uploads report bytes written, shown as `上传中 42%`; progress lives
   in its own StateFlow so the sealed vault is not rewritten on every callback.

## Attachments

Each file is encrypted with its own one-time AES-256-GCM key:

1. pick a file → copy it into the app's private `attachments/` dir
2. encrypt with a fresh 32-byte key + 12-byte IV
3. zero pad the **ciphertext** to a 64 KiB multiple (a GCM tag lives at the end,
   so the padding must be cut off before decryption on the receiving side)
4. `POST /v1/attachments` → `blobId`
5. send a normal ratchet message carrying `blobId` + `key` + `iv`

The receiver acks the message first, then downloads the blob, truncates it to
`size + 16`, decrypts, and wipes the key from the vault. Failed downloads are
retried on the next app start, not on every poll.

Images render as a downsampled thumbnail (max 720 px, decoded with
`inSampleSize` so a 50 MP photo does not land in memory). Tapping a bubble
opens the file through `FileProvider` in whatever app handles its MIME type.

### Attachment size

The client refuses files above `BuildConfig.MAX_UPLOAD_MB`, 60 MiB by default.
That number exists to stay under Cloudflare's 100 MB per-request ceiling when the
relay is behind a tunnel — it is not a property of the protocol.

On a relay that is **not** behind Cloudflare, raise the client ceiling at build
time and match `ATTACHMENT_MAX_BYTES` on the relay:

```bash
gradle :app:assembleRelease -PmaxUploadMb=500
```

The blob that goes over the wire is the ciphertext (plaintext + 16 byte GCM tag)
rounded up to a multiple of 64 KiB. Attachments are single-part — there is no
chunking or resume, so an interrupted upload restarts from zero.

## Layout

```
app/src/main/java/app/e2ee/chat/
├── MainActivity.kt      FLAG_SECURE, notification permission, service lifecycle
├── ChatService.kt       remoteMessaging FGS holding the SSE stream
├── Notifications.kt     three channels, per-conversation notifications
├── PollWorker.kt        15 min drain used by power-saver mode
├── EngineProvider.kt    one Engine per process (Activity + service share it)
├── ChatViewModel.kt     holds the Engine across config changes
├── Engine.kt            registration, send/receive, SSE + poll loop, manager of the lock
├── SignalStore.kt       SignalProtocolStore backed by the vault
├── Vault.kt             sealed JSON state (identity, sessions, messages)
├── Sealing.kt           Android Keystore AES-GCM wrapper
├── Keys.kt              key generation, envelope padding, bundle parsing
├── FileCrypto.kt        attachment AES-GCM, padding, size formatting
├── Invite.kt            invite URI build/parse (pure Kotlin, unit-testable)
├── Qr.kt                ZXing QR rendering
├── RelayClient.kt       OkHttp REST + SSE client
└── ui/App.kt            Compose screens: setup, conversations, chat, safety number
```

## Verified

- Release APK builds, signs, installs and launches on Android 16 (x86_64 emulator).
- Registration against the real relay; 120 one-time prekeys present server-side.
- App → JVM peer: PQXDH first message (`type=3`) decrypted correctly by libsignal.
- JVM peer → app: `type=2` reply decrypted and displayed as 已解密.
- Ack deletes the row: relay holds 0 messages afterwards.
- Vault survives process death: identity, contacts, history and connection state all
  restore after `force-stop`.
- Safety number renders (60 digits, groups of 5).
- Screenshots blocked (`FLAG_SECURE`), no crash in logcat.
- Message status flips to 已加密发送 within ~2 s of sending (state revision fix).
- App → peer attachment: 3.8 KB PNG uploaded as a 64 KiB padded blob; the peer
  decrypted it with the key from the envelope and got byte-identical output.
- Peer → app attachment: 1 KB PNG arrived, was downloaded, decrypted to
  `attachments/<blobId>.png` (1054 bytes, valid 320x200 PNG) and rendered.
- Attachments survive a failed download: retried on next start.
- 我的 tab renders the profile, QR and info rows; tapping the QR flips to text
  and tapping the text copies it (verified by reading the accessibility tree,
  since FLAG_SECURE makes screenshots black).
- Nickname edit reaches the invite (`n=Tester`).
- Avatar picked through the system photo picker: stored as a 512x512 JPEG at
  `files/profile/avatar.jpg` (2294 bytes) and rendered.
- Invite pasted into "添加联系人" adds the peer, and the first message still
  establishes a session — the QR-pinned key matches the server's bundle.
- Pasting your own invite is rejected with 这是你自己的二维码.
- QR pixel mapping checked on the JVM: ZXing encode -> same raster loop as
  `Qr.bitmap` -> decode returns the identical string.
- Scanner screen binds the camera after the permission prompt, no crash.
- Profile round trip both ways: the app sent `{"t":"profile","n":"TesterTester2",...}`
  carrying its 2294-byte avatar and the peer decrypted it byte-exact; the peer's
  own profile with a 1054-byte PNG landed in `files/avatars/<deviceId>.jpg` and
  the conversation row switched from the initial placeholder to that image.
- Contacts without a shared avatar keep the deterministic placeholder.
- Group round trip against a JVM peer: the app created `PandaTeam`, the peer
  joined (`GROUP_JOIN`), decrypted `hi`, and its own greeting showed up in the
  app as "HarnessPeer: hello from group member" with the header reading
  `2 人 · 端到端加密`.
- Group settings render with the 群主 badge, member rows and owner-only actions.
- Group picture set by the owner lands in `files/groups/<groupId>.jpg` (2294 B).
- Group text and a 3.8 KB PNG both reached two members (`GROUP_RX ... "t":"file"`).
- Removing a member: the remaining peer received the next message, the removed
  one received nothing after the removal.
- 1:1 bubbles now render the peer's avatar (content-desc = their name).
- Service runs as `types=0x200` (remoteMessaging) with `isForeground=true`.
- Background delivery: app on the launcher, peer sent ticks — a `channel=messages`
  notification appeared without the app being open.
- Quiet window 00:00–23:59: six more ticks arrived, notification timestamp
  unchanged (suppressed).
- Per-conversation 永久静音: five more ticks, still no new notification, and the
  conversation row shows 静音.
- Notification deep link opens the right chat (`am start -e conversation ...`).
- Share target registered: `cmd package query-activities -a ACTION_SEND -t text/plain`
  lists `app.e2ee.chat.MainActivity`.
- Shared a Bilibili-style link: picker appeared, message reached the other side
  (`TEXT_RX body=https://b23.tv/ABC123 ...`) and the chat opened.
- Shared a PNG: sent as a file, receiver decrypted it byte-exact, and the message
  kept the original file name (`share-test.png`).
- Tapping a link in a bubble started `ACTION_VIEW` for exactly that URL
  (WebViewBrowserActivity came to the front).
- Long-pressing a text bubble fired the copy handler (toast window appeared).
- App renamed to 密语 and the adaptive panda/lock icon replaced the old one
  (foreground kept inside the 66dp safe zone so launcher masks do not clip it).
- Photo pipeline: a 23,172,661-byte JPEG was sent as a 40,828-byte blob (568x
  smaller) and decrypted byte-exact by the peer, together with a 3,057-byte
  thumbnail that also decrypted correctly.
- A 3,819-byte PNG stayed at 3,819 bytes (`mime: image/png`, name unchanged)
  because its JPEG re-encode was larger; its 3,121-byte thumbnail still shipped.
- The + button opens the two-way chooser; the manual dialog has exactly one
  field (no remark field) and a freshly added contact shows the id prefix
  `jC9vAjYO` with its initial placeholder until a profile arrives.
- 扫码添加 from the chooser still opens the camera preview.

## Not verified / not implemented

- Files above `MAX_UPLOAD_MB` (60 MiB by default, see above), no chunking, no
  resumable upload.
- Videos are not transcoded; they are sent as-is up to the build-time cap.
- Thumbnail-first and the upload percentage were exercised on localhost, so the
  "preview appears while the full file is still moving" behaviour was not
  observed end-to-end on a slow link.
- Group picture propagation to other members was not observed end-to-end (one
  device only); the code path is the same blob download used for avatars.
- QR **scanning** was only exercised up to "camera preview runs": the emulator
  has no second screen to point at, so a real decode needs a physical device.
- Avatars are not shown next to messages and are not sent to peers.
- No push service (FCM/ntfy): delivery depends on the foreground service staying
  alive. Aggressive OEM task killers can still stop it; Doze delays delivery.
- Multi-device, group chat, backup, message search.
- Only `arm64-v8a` and `x86_64` ABIs are packaged.
- No independent security review. `libsignal` is AGPL-3.0 — fine for personal use,
  check the licence before distributing.

## Known sharp edges

- The vault is rewritten in full on every mutation. Fine at this size; it would
  need a real database for long histories.
- One `Engine` per process: running two instances (e.g. app + a test harness)
  against the same vault file will corrupt ratchet state.
- Messages are dropped (and acked) if they cannot be decrypted. A lost one-time
  prekey is therefore unrecoverable rather than endlessly retried.
