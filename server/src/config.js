import { resolve } from 'node:path';

const MB = 1024 * 1024;

function int(name, fallback) {
  const raw = process.env[name];
  if (raw === undefined || raw === '') return fallback;
  const n = Number(raw);
  if (!Number.isInteger(n) || n <= 0) {
    throw new Error(`env ${name} must be a positive integer, got ${raw}`);
  }
  return n;
}

export const config = {
  port: int('PORT', 8080),
  host: process.env.HOST ?? '0.0.0.0',

  // Relative paths are resolved from the process working directory.
  dbPath: resolve(process.env.DB_PATH ?? './data/relay.db'),
  blobDir: resolve(process.env.BLOB_DIR ?? './data/blobs'),

  // Every stored envelope must be exactly this size. The client pads the
  // ratchet output to this constant, so the wire reveals nothing about length.
  envelopeBytes: int('ENVELOPE_BYTES', 4096),

  // Retention for anything the recipient has not acked.
  messageTtlSeconds: int('MESSAGE_TTL_SECONDS', 30 * 24 * 3600),
  attachmentTtlSeconds: int('ATTACHMENT_TTL_SECONDS', 7 * 24 * 3600),

  // Attachments must be padded by the client to a multiple of `attachmentPadBytes`.
  attachmentPadBytes: int('ATTACHMENT_PAD_BYTES', 64 * 1024),
  attachmentMaxBytes: int('ATTACHMENT_MAX_BYTES', 16 * MB),

  maxPreKeysPerDevice: int('MAX_PREKEYS_PER_DEVICE', 400),
  preKeyLowWatermark: int('PREKEY_LOW_WATERMARK', 50),

  // Every heartbeat wakes the phone's radio. 60 s keeps the stream under
  // Cloudflare's 100 s idle timeout while halving the wakeups versus 25 s.
  sseHeartbeatMs: int('SSE_HEARTBEAT_MS', 60000),
  // Node's requestTimeout covers receiving the *whole* request, body included,
  // and aborts with a bare 408 when it expires. A 22 MB attachment over a phone
  // uplink takes well over 30 s, so keep this generous.
  requestTimeoutMs: int('REQUEST_TIMEOUT_MS', 600000),

  rateLimit: {
    registerPerIpHour: int('RATE_REGISTER_PER_IP_HOUR', 30),
    devicePerMinute: int('RATE_DEVICE_PER_MINUTE', 240),
    ipPerMinute: int('RATE_IP_PER_MINUTE', 600),
  },

  sweepIntervalMs: int('SWEEP_INTERVAL_MS', 60000),
};
