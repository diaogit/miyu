# e2ee relay server

Ciphertext-only mailbox for the [Miyu](../README.md) E2EE messenger.

The relay stores fixed-size encrypted envelopes and public prekey material. It
has no plaintext, no phone numbers, no contacts, no group roster, and no message
archive — an acked message is deleted, not marked read.

Groups need nothing from the server: a group message is one ciphertext fanned out
to each member's mailbox, so the relay only ever sees envelopes addressed to
individual devices.

## Requirements

- Node.js >= 22.13 (`node:sqlite` is built in; no native build step)
- No npm dependencies at all

## Run

```bash
npm start            # or: node src/index.js
npm test             # 13 integration tests, real HTTP + real sqlite
```

## Wire sizes

Dictated by libsignal, enforced by the relay (a wrong length is a 400, not a
silent corruption):

| material | serialized bytes |
|---|---|
| Curve25519 public key | 33 (type tag `0x05` + 32) |
| signature (XEdDSA) | 64 |
| Kyber-1024 public key | 1569 (type tag + 1568) |
| envelope | exactly `ENVELOPE_BYTES` (4096) |

## API

All endpoints except `POST /v1/devices` and `GET /healthz` require
`Authorization: Bearer <authToken>`. Errors are `{"error":{"code","message"}}`.
Binary key material is standard base64.

### `POST /v1/devices`

```json
{
  "registrationId": 1234,
  "identityKey": "<33B>",
  "signedPreKey": { "id": 1, "publicKey": "<33B>", "signature": "<64B>" },
  "kyberPreKey": { "id": 1, "publicKey": "<1569B>", "signature": "<64B>" },
  "oneTimePreKeys": [{ "id": 1, "publicKey": "<33B>" }]
}
```

`201` → `{ deviceId, authToken, serverTime, envelopeBytes, preKeyLowWatermark }`

`authToken` is returned exactly once and stored only as a SHA-256 hash. There is
no recovery path: losing it means losing the identity. `kyberPreKey` is
mandatory because libsignal's `PreKeyBundle` refuses to build a non-PQ bundle,
so PQXDH is always on.

### `GET /v1/devices/{id}/bundle`

Consumes one one-time prekey atomically.

`200` → `{ deviceId, registrationId, identityKey, signedPreKey: {id, publicKey, signature}, kyberPreKey: {id, publicKey, signature}, oneTimePreKey: {id, publicKey} | null }`

### `PUT /v1/devices/me/prekeys`

`{ "oneTimePreKeys": [{ "id": 1, "publicKey": "<33B>" }] }` →
`{ stored, total, lowWatermark, needsReplenish }`

### `PUT /v1/devices/me/kyber-prekey`

`{ "kyberPreKey": { "id": 9, "publicKey": "<1569B>", "signature": "<64B>" } }` →
`{ kyberPreKeyId: 9 }`

### `POST /v1/messages`

```json
{ "to": "<deviceId>", "envelope": "<4096B base64>", "idempotencyKey": "optional" }
```

`201` → `{ messageId, serverTime, delivered }`
`200` → `{ messageId, duplicate: true }` when the idempotency key repeats.

### `GET /v1/messages` (SSE)

`text/event-stream`. Flushes all unacked envelopes on connect (≤200), then
streams live ones as `event: message` with a JSON body
`{ id, from, envelope, createdAt }`. Heartbeat comment every 25 s.

### `GET /v1/messages/pending`

JSON fallback for clients behind proxies that buffer SSE:
`{ messages: [{ id, from, envelope, createdAt }] }`

### `POST /v1/messages/{id}/ack`

`204`. Deletes the row. Only the recipient can ack.

### `POST /v1/attachments`

Raw ciphertext body, `application/octet-stream`. Size must be a positive
multiple of `ATTACHMENT_PAD_BYTES` (default 64 KiB) and ≤ `ATTACHMENT_MAX_BYTES`.
The client encrypts with a one-time AES-256-GCM key and zero pads *after*
encryption, so the blob length says nothing about the file.

The body is **streamed to disk** with a running byte count, so a large upload does
not have to fit in the relay's memory: raise `ATTACHMENT_MAX_BYTES` as far as your
disk and uplink allow. On a Cloudflare-proxied host the ceiling is Cloudflare's
100 MB per request, not this setting.

`201` → `{ blobId, size, expiresAt }`

### `GET /v1/attachments/{id}` / `DELETE /v1/attachments/{id}`

Fetch is open to any authenticated device that knows the 128-bit id (knowing it
is the capability). Delete is uploader-only.

### `GET /healthz`

`{ ok: true, time }` — used by the container healthcheck.

## What the server knows

| Kept | Not kept |
|---|---|
| ciphertext envelopes, fixed 4096 B | plaintext, attachment contents or keys |
| pseudonymous device ids | phone numbers, emails, display names |
| sender id of each message | contacts, address book, group membership |
| unacked messages (≤ TTL, then swept) | history after ack, deleted at once |
| public prekeys | private keys, session (ratchet) state |
| nothing about IPs in logs | IP addresses, geolocation |

It can still infer **who talks to whom, when, and how often**. That is inherent
to a relay and is documented as a known limitation, not a bug.

## Running it

Two supported shapes; both end with the relay listening on `PORT` (9999) over
plain HTTP, TLS terminated in front.

### Docker

```bash
cp .env.example .env          # adjust port / TTLs if you like
docker compose up -d --build
curl -s localhost:9999/healthz
```

`Dockerfile` installs nothing (`apk add su-exec` aside) because there are no npm
dependencies. The entrypoint starts as root, hands `/app/data` to the `node`
user, then drops privileges. `docker-compose.yml` ships with `restart: "no"` so a
crash stays visible; switch it to `unless-stopped` once it works.

### Bare metal / VPS

```bash
node --version                # must be >= 22.13
cp .env.example .env
node src/index.js             # or use deploy/vps/miyu-relay.service
```

Full recipes (systemd unit, Caddy and nginx reverse proxies, Cloudflare Tunnel)
live in [`../deploy/README.md`](../deploy/README.md).

Two proxy details matter for SSE and large uploads: do not buffer
`/v1/messages`, and allow the request body to take minutes, not seconds.

## Configuration

| env | default | meaning |
|---|---|---|
| `PORT` / `HOST` | 9999 / 0.0.0.0 | listen address (same port inside and outside the container) |
| `DB_PATH` | ./data/relay.db | sqlite file |
| `BLOB_DIR` | ./data/blobs | attachment directory |
| `ENVELOPE_BYTES` | 4096 | enforced envelope size |
| `MESSAGE_TTL_SECONDS` | 2592000 | unacked message retention |
| `ATTACHMENT_TTL_SECONDS` | 604800 | blob retention |
| `ATTACHMENT_PAD_BYTES` | 65536 | required blob size granularity |
| `ATTACHMENT_MAX_BYTES` | 16777216 | upload ceiling; `.env.example` ships 67108864 (64 MiB). Raise it on a non-Cloudflare deployment and rebuild the client with `-PmaxUploadMb` to match |
| `REQUEST_TIMEOUT_MS` | 600000 | time allowed to receive one whole request, body included; too small kills large uploads with a bare 408 |
| `PREKEY_LOW_WATERMARK` | 50 | client should top up below this |
| `RATE_DEVICE_PER_MINUTE` | 240 | per-device request budget |
| `RATE_IP_PER_MINUTE` | 600 | per-client budget (salted digest key) |
| `TRUST_PROXY` | 0 | trust `X-Forwarded-For` |
| `SSE_HEARTBEAT_MS` | 60000 | SSE keep-alive; must stay under Cloudflare's 100 s idle timeout |
| `LOG_LEVEL` | info | debug/info/warn/error |
