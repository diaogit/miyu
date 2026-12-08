# Security

## Reporting

Open a GitHub issue for anything that is not exploitable, and use a private
security advisory (Security → Advisories → New draft) for anything that is. Please
include the version/commit, the platform, and the shortest reproduction you can.

This is a personal-scale project with no bug bounty. Expect a best-effort reply.

## Threat model

**In scope — the attacker we defend against**

- A passive network observer, including whoever runs the relay's hosting.
- The relay operator reading their own database, backups, or logs.
- Someone who compromises the relay later ("harvest now, decrypt later" is why
  PQXDH with Kyber-1024 is mandatory rather than optional).
- A former group member trying to read messages sent after they were removed.

**Out of scope**

- A compromised phone (malware with root, or a hostile keyboard IME reading the
  screen). The vault is sealed with a Keystore key, but the app itself must decrypt
  to display anything.
- Traffic analysis that correlates timing and volume. The relay sees when messages
  are posted and to which device id.
- Coercion, or a relay operator who is legally compelled to keep serving (nothing
  is recoverable from the database, but availability is another matter).

## What the relay can and cannot see

| Kept | Never kept |
|---|---|
| ciphertext envelopes, all exactly `ENVELOPE_BYTES` (4096) | message contents |
| encrypted attachment blobs, padded to 64 KiB multiples | file keys, file names, MIME types |
| pseudonymous 128-bit device ids | phone numbers, emails, display names |
| sender device id per message | contacts, address books, group rosters |
| public prekeys (identity, signed, Kyber, one-time) | private keys, ratchet state |
| unacked messages until the recipient acks them | history after ack, read receipts |

Inference the design does **not** prevent: who talks to whom, when, how often, and
roughly how large a message is (all messages are the same size, but attachment
count is visible).

## Known limitations, stated plainly

1. **MITM is possible without out-of-band verification.** The relay hands out
   identity keys. Scanning a QR invite pins the key at that moment and the safety
   number can confirm it later, but if you skip both, a malicious relay can sit in
   the middle. This is a property of the protocol family, not a bug here.
2. **No push service.** Background delivery relies on a `remoteMessaging`
   foreground service holding one SSE connection. Task killers and Doze can stop or
   delay it. This is a deliberate trade: no FCM, no third-party push.
3. **Single device per identity.** Multi-device fan-out is not implemented; one
   key pair is one account.
4. **Group membership is trust-on-first-use.** Any member can add someone; only
   the owner can remove or rename. A member who is removed cannot read future
   messages, but they already saw everything before that.
5. **Attachments are single-part and the client defaults to a 60 MiB ceiling**
   (build-time `-PmaxUploadMb`, chosen for Cloudflare-proxied relays). Raise it on
   a direct VPS deployment; they are still not chunked, so an interrupted upload
   restarts from zero.
6. **The relay has no authentication beyond a bearer token**, issued once at
   registration and stored only as a SHA-256 hash. Rotating it means re-registering
   (new identity).
7. **Local vault is a single sealed file.** Ratchet state and history are rewritten
   on each change; that is fine at this size but is not a database.
8. **libsignal is AGPL-3.0**, which is why this project is too. Do not ship it
   under a different license.

## Cryptographic inventory

| Purpose | Primitive |
|---|---|
| session setup | X3DH / PQXDH (Curve25519 + Kyber-1024) via libsignal |
| messages | Double Ratchet (AES-256-CBC + HMAC-SHA256 per chain) |
| groups | Sender Keys (per member, per group, per epoch) |
| attachments | AES-256-GCM, one key per file, key travels inside the envelope |
| avatar / profile | same attachment path |
| local vault | AES-256-GCM with a non-exportable Android Keystore key |
| device id | 128 bits from `SecureRandom` |
| bearer token | 256 bits, stored as SHA-256 |
