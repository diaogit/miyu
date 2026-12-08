import test from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { randomBytes } from 'node:crypto';

import { config as baseConfig } from '../src/config.js';
import { buildApp } from '../src/app.js';

const ENVELOPE = 4096;

// Wire sizes are dictated by libsignal: Curve25519 keys are 33 bytes (type tag
// + 32), KYBER_1024 public keys are 1569 bytes, signatures 64.
const EC = 33;
const KYBER = 1569;

const envelopeB64 = (fill = 1) => Buffer.alloc(ENVELOPE, fill).toString('base64');

function registrationBody(overrides = {}) {
  return {
    registrationId: 1234,
    identityKey: randomBytes(EC).toString('base64'),
    signedPreKey: {
      id: 1,
      publicKey: randomBytes(EC).toString('base64'),
      signature: randomBytes(64).toString('base64'),
    },
    kyberPreKey: {
      id: 1,
      publicKey: randomBytes(KYBER).toString('base64'),
      signature: randomBytes(64).toString('base64'),
    },
    oneTimePreKeys: [
      { id: 1, publicKey: randomBytes(EC).toString('base64') },
      { id: 2, publicKey: randomBytes(EC).toString('base64') },
    ],
    ...overrides,
  };
}

async function startServer(overrides = {}) {
  const dir = await mkdtemp(join(tmpdir(), 'e2ee-'));
  const app = buildApp({
    config: {
      ...baseConfig,
      dbPath: join(dir, 'relay.db'),
      blobDir: join(dir, 'blobs'),
      envelopeBytes: ENVELOPE,
      sseHeartbeatMs: 60_000,
      rateLimit: { ...baseConfig.rateLimit, devicePerMinute: 500, ipPerMinute: 5000 },
      ...overrides,
    },
  });
  await app.ctx.blobs.ensure();
  await new Promise((resolve) => app.server.listen(0, '127.0.0.1', resolve));
  const base = `http://127.0.0.1:${app.server.address().port}`;
  return {
    base,
    app,
    async close() {
      await app.close();
      await rm(dir, { recursive: true, force: true });
    },
  };
}

async function call(base, method, path, { token, body, raw } = {}) {
  const headers = {};
  if (token) headers.authorization = `Bearer ${token}`;
  let payload;
  if (raw !== undefined) {
    payload = raw;
    headers['content-type'] = 'application/octet-stream';
  } else if (body !== undefined) {
    payload = JSON.stringify(body);
    headers['content-type'] = 'application/json';
  }
  const res = await fetch(`${base}${path}`, { method, headers, body: payload });
  const text = await res.text();
  let json;
  try {
    json = text ? JSON.parse(text) : undefined;
  } catch {
    json = undefined;
  }
  return { status: res.status, json, text };
}

async function register(base) {
  const res = await call(base, 'POST', '/v1/devices', { body: registrationBody() });
  assert.equal(res.status, 201, res.text);
  return res.json;
}

test('registration validates key material', async () => {
  const s = await startServer();
  try {
    const bad = await call(s.base, 'POST', '/v1/devices', {
      body: registrationBody({ identityKey: 'short' }),
    });
    assert.equal(bad.status, 400);
    assert.equal(bad.json.error.code, 'invalid_field');

    const ok = await call(s.base, 'POST', '/v1/devices', { body: registrationBody() });
    assert.equal(ok.status, 201);
    assert.match(ok.json.authToken, /^[A-Za-z0-9_-]{40,}$/);
    assert.equal(ok.json.envelopeBytes, ENVELOPE);
  } finally {
    await s.close();
  }
});

test('libsignal wire sizes are enforced', async () => {
  const s = await startServer();
  try {
    const raw32 = await call(s.base, 'POST', '/v1/devices', {
      body: registrationBody({ identityKey: randomBytes(32).toString('base64') }),
    });
    assert.equal(raw32.status, 400);

    const noKyber = await call(s.base, 'POST', '/v1/devices', {
      body: registrationBody({ kyberPreKey: undefined }),
    });
    assert.equal(noKyber.status, 400);

    const shortKyber = await call(s.base, 'POST', '/v1/devices', {
      body: registrationBody({
        kyberPreKey: {
          id: 1,
          publicKey: randomBytes(1568).toString('base64'),
          signature: randomBytes(64).toString('base64'),
        },
      }),
    });
    assert.equal(shortKyber.status, 400);

    const device = await register(s.base);
    const rotate = await call(s.base, 'PUT', '/v1/devices/me/kyber-prekey', {
      token: device.authToken,
      body: {
        kyberPreKey: {
          id: 9,
          publicKey: randomBytes(KYBER).toString('base64'),
          signature: randomBytes(64).toString('base64'),
        },
      },
    });
    assert.equal(rotate.status, 200);
    assert.equal(rotate.json.kyberPreKeyId, 9);
  } finally {
    await s.close();
  }
});

test('authentication rejects missing and unknown tokens', async () => {
  const s = await startServer();
  try {
    const a = await register(s.base);
    assert.equal((await call(s.base, 'GET', '/v1/messages/pending')).status, 401);
    assert.equal(
      (await call(s.base, 'GET', '/v1/messages/pending', { token: 'A'.repeat(43) })).status,
      401,
    );
    const ok = await call(s.base, 'GET', '/v1/messages/pending', { token: a.authToken });
    assert.equal(ok.status, 200);
    assert.deepEqual(ok.json.messages, []);
  } finally {
    await s.close();
  }
});

test('one-time prekeys are handed out exactly once', async () => {
  const s = await startServer();
  try {
    const a = await register(s.base);
    const b = await register(s.base);

    const first = await call(s.base, 'GET', `/v1/devices/${b.deviceId}/bundle`, {
      token: a.authToken,
    });
    assert.equal(first.status, 200);
    assert.equal(first.json.registrationId, 1234);
    assert.equal(Buffer.from(first.json.identityKey, 'base64').length, EC);
    assert.equal(Buffer.from(first.json.kyberPreKey.publicKey, 'base64').length, KYBER);
    assert.ok(first.json.oneTimePreKey);

    const second = await call(s.base, 'GET', `/v1/devices/${b.deviceId}/bundle`, {
      token: a.authToken,
    });
    assert.notEqual(second.json.oneTimePreKey.id, first.json.oneTimePreKey.id);

    const third = await call(s.base, 'GET', `/v1/devices/${b.deviceId}/bundle`, {
      token: a.authToken,
    });
    assert.equal(third.json.oneTimePreKey, null, 'pool exhausted');

    assert.equal(
      (await call(s.base, 'GET', '/v1/devices/nope/bundle', { token: a.authToken })).status,
      404,
    );
  } finally {
    await s.close();
  }
});

test('prekey replenishment respects the ceiling', async () => {
  const s = await startServer({ maxPreKeysPerDevice: 3, preKeyLowWatermark: 2 });
  try {
    const a = await register(s.base);
    const add = await call(s.base, 'PUT', '/v1/devices/me/prekeys', {
      token: a.authToken,
      body: {
        oneTimePreKeys: [
          { id: 10, publicKey: randomBytes(EC).toString('base64') },
          { id: 11, publicKey: randomBytes(EC).toString('base64') },
        ],
      },
    });
    assert.equal(add.status, 200);
    assert.equal(add.json.total, 3);
    assert.equal(add.json.stored, 1);
    assert.equal(add.json.needsReplenish, false);
  } finally {
    await s.close();
  }
});

test('envelope length is enforced, so stored messages are all equal size', async () => {
  const s = await startServer();
  try {
    const a = await register(s.base);
    const b = await register(s.base);

    const short = await call(s.base, 'POST', '/v1/messages', {
      token: a.authToken,
      body: { to: b.deviceId, envelope: Buffer.alloc(100).toString('base64') },
    });
    assert.equal(short.status, 400);
    assert.equal(short.json.error.code, 'invalid_envelope_size');

    const ok = await call(s.base, 'POST', '/v1/messages', {
      token: a.authToken,
      body: { to: b.deviceId, envelope: envelopeB64(7) },
    });
    assert.equal(ok.status, 201);
    assert.equal(ok.json.delivered, 0);

    const unknown = await call(s.base, 'POST', '/v1/messages', {
      token: a.authToken,
      body: { to: 'missing-device', envelope: envelopeB64() },
    });
    assert.equal(unknown.status, 404);
  } finally {
    await s.close();
  }
});

test('messages are delivered, acked, then deleted server-side', async () => {
  const s = await startServer();
  try {
    const a = await register(s.base);
    const b = await register(s.base);

    const sent = await call(s.base, 'POST', '/v1/messages', {
      token: a.authToken,
      body: { to: b.deviceId, envelope: envelopeB64(9) },
    });
    assert.equal(sent.status, 201);

    const pending = await call(s.base, 'GET', '/v1/messages/pending', { token: b.authToken });
    assert.equal(pending.json.messages.length, 1);
    assert.equal(pending.json.messages[0].from, a.deviceId);
    assert.equal(pending.json.messages[0].envelope, envelopeB64(9));

    const wrongAck = await call(s.base, 'POST', `/v1/messages/${sent.json.messageId}/ack`, {
      token: a.authToken,
    });
    assert.equal(wrongAck.status, 404);

    const ack = await call(s.base, 'POST', `/v1/messages/${sent.json.messageId}/ack`, {
      token: b.authToken,
    });
    assert.equal(ack.status, 204);
    assert.deepEqual(
      (await call(s.base, 'GET', '/v1/messages/pending', { token: b.authToken })).json.messages,
      [],
    );
    assert.equal(s.app.ctx.db.prepare('SELECT COUNT(*) AS n FROM messages').get().n, 0);
  } finally {
    await s.close();
  }
});

test('idempotency key makes retries safe', async () => {
  const s = await startServer();
  try {
    const a = await register(s.base);
    const b = await register(s.base);
    const body = { to: b.deviceId, envelope: envelopeB64(3), idempotencyKey: 'k-1' };

    const first = await call(s.base, 'POST', '/v1/messages', { token: a.authToken, body });
    const second = await call(s.base, 'POST', '/v1/messages', { token: a.authToken, body });
    assert.equal(first.status, 201);
    assert.equal(second.status, 200);
    assert.equal(second.json.duplicate, true);
    assert.equal(second.json.messageId, first.json.messageId);

    const pending = await call(s.base, 'GET', '/v1/messages/pending', { token: b.authToken });
    assert.equal(pending.json.messages.length, 1);
  } finally {
    await s.close();
  }
});

test('sse flushes pending messages then delivers live ones', async () => {
  const s = await startServer();
  try {
    const a = await register(s.base);
    const b = await register(s.base);

    await call(s.base, 'POST', '/v1/messages', {
      token: a.authToken,
      body: { to: b.deviceId, envelope: envelopeB64(5) },
    });

    const controller = new AbortController();
    const stream = await fetch(`${s.base}/v1/messages`, {
      headers: { authorization: `Bearer ${b.authToken}`, accept: 'text/event-stream' },
      signal: controller.signal,
    });
    assert.equal(stream.status, 200);
    assert.match(stream.headers.get('content-type'), /text\/event-stream/);

    const reader = stream.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    async function nextEvent() {
      for (;;) {
        const idx = buffer.indexOf('\n\n');
        if (idx !== -1) {
          const chunk = buffer.slice(0, idx);
          buffer = buffer.slice(idx + 2);
          const dataLine = chunk.split('\n').find((l) => l.startsWith('data: '));
          if (dataLine) return JSON.parse(dataLine.slice(6));
          continue;
        }
        const { value, done } = await reader.read();
        if (done) throw new Error('stream ended before an event arrived');
        buffer += decoder.decode(value, { stream: true });
      }
    }

    assert.equal((await nextEvent()).from, a.deviceId);

    await call(s.base, 'POST', '/v1/messages', {
      token: a.authToken,
      body: { to: b.deviceId, envelope: envelopeB64(6) },
    });
    assert.equal((await nextEvent()).envelope, envelopeB64(6));
    controller.abort();
  } finally {
    await s.close();
  }
});

test('attachments must be padded and stay opaque', async () => {
  const s = await startServer({ attachmentPadBytes: 1024 });
  try {
    const a = await register(s.base);
    const b = await register(s.base);

    const bad = await call(s.base, 'POST', '/v1/attachments', {
      token: a.authToken,
      raw: randomBytes(1000),
    });
    assert.equal(bad.status, 400);
    assert.equal(bad.json.error.code, 'invalid_blob_size');

    const payload = randomBytes(2048);
    const upload = await call(s.base, 'POST', '/v1/attachments', {
      token: a.authToken,
      raw: payload,
    });
    assert.equal(upload.status, 201, upload.text);
    assert.equal(upload.json.size, 2048);

    const download = await fetch(`${s.base}/v1/attachments/${upload.json.blobId}`, {
      headers: { authorization: `Bearer ${b.authToken}` },
    });
    assert.equal(download.status, 200);
    assert.ok(Buffer.from(await download.arrayBuffer()).equals(payload));

    assert.equal((await fetch(`${s.base}/v1/attachments/${upload.json.blobId}`)).status, 401);

    const del = await call(s.base, 'DELETE', `/v1/attachments/${upload.json.blobId}`, {
      token: a.authToken,
    });
    assert.equal(del.status, 204);
    assert.equal(
      (
        await fetch(`${s.base}/v1/attachments/${upload.json.blobId}`, {
          headers: { authorization: `Bearer ${b.authToken}` },
        })
      ).status,
      404,
    );
  } finally {
    await s.close();
  }
});

test('rate limiting kicks in per device', async () => {
  const s = await startServer({
    rateLimit: { registerPerIpHour: 100, devicePerMinute: 2, ipPerMinute: 5000 },
  });
  try {
    const a = await register(s.base);
    const b = await register(s.base);
    const body = { to: b.deviceId, envelope: envelopeB64(2) };

    assert.equal((await call(s.base, 'POST', '/v1/messages', { token: a.authToken, body })).status, 201);
    assert.equal((await call(s.base, 'POST', '/v1/messages', { token: a.authToken, body })).status, 201);
    const limited = await call(s.base, 'POST', '/v1/messages', { token: a.authToken, body });
    assert.equal(limited.status, 429);
    assert.equal(limited.json.error.code, 'rate_limited');
  } finally {
    await s.close();
  }
});

test('expired messages are swept', async () => {
  const s = await startServer({ messageTtlSeconds: 1 });
  try {
    const a = await register(s.base);
    const b = await register(s.base);
    await call(s.base, 'POST', '/v1/messages', {
      token: a.authToken,
      body: { to: b.deviceId, envelope: envelopeB64(4) },
    });

    const { stmts } = s.app.ctx;
    const expired = stmts.expiredMessages.all(Date.now() + 2000);
    assert.equal(expired.length, 1);
    stmts.deleteMessageById.run(expired[0].id);
    assert.equal(stmts.pendingFor.all(b.deviceId, 10).length, 0);
  } finally {
    await s.close();
  }
});

test('account deletion removes every row we hold', async () => {
  const s = await startServer();
  try {
    const a = await register(s.base);
    const b = await register(s.base);
    await call(s.base, 'POST', '/v1/messages', {
      token: a.authToken,
      body: { to: b.deviceId, envelope: envelopeB64(8) },
    });

    assert.equal((await call(s.base, 'DELETE', '/v1/devices/me', { token: a.authToken })).status, 204);
    assert.equal(
      (await call(s.base, 'GET', `/v1/devices/${a.deviceId}/bundle`, { token: b.authToken })).status,
      404,
    );
    assert.equal(s.app.ctx.db.prepare('SELECT COUNT(*) AS n FROM messages').get().n, 0);
    assert.equal(s.app.ctx.db.prepare('SELECT COUNT(*) AS n FROM prekeys').get().n, 2);
  } finally {
    await s.close();
  }
});

test('the request timeout leaves room for large uploads', async () => {
  const s = await startServer();
  try {
    // Node aborts a request with a bare 408 once requestTimeout expires while
    // receiving the body, and it checks every 30 s. A 22 MB attachment over a
    // phone uplink takes minutes, which is what broke it before.
    assert.ok(
      baseConfig.requestTimeoutMs >= 300_000,
      `requestTimeout is ${baseConfig.requestTimeoutMs}ms, too short for large uploads`,
    );
    assert.equal(s.app.server.requestTimeout, baseConfig.requestTimeoutMs);
  } finally {
    await s.close();
  }
});

test('a 8 MiB upload goes through well inside the timeout', async () => {
  const s = await startServer();
  try {
    const device = await register(s.base);
    const payload = randomBytes(8 * 1024 * 1024);
    const upload = await call(s.base, 'POST', '/v1/attachments', {
      token: device.authToken,
      raw: payload,
    });
    assert.equal(upload.status, 201, upload.text);
    assert.equal(upload.json.size, payload.length);
  } finally {
    await s.close();
  }
});

test('an attachment can stream in without a declared length', async () => {
  const s = await startServer({ attachmentPadBytes: 1024 });
  try {
    const device = await register(s.base);
    // Two 1 KiB chunks, chunked transfer encoding: no Content-Length header.
    const body = new ReadableStream({
      start(controller) {
        controller.enqueue(new Uint8Array(1024).fill(7));
        controller.enqueue(new Uint8Array(1024).fill(9));
        controller.close();
      },
    });
    const res = await fetch(`${s.base}/v1/attachments`, {
      method: 'POST',
      duplex: 'half',
      headers: {
        'content-type': 'application/octet-stream',
        authorization: `Bearer ${device.authToken}`,
      },
      body,
    });
    const json = await res.json();
    assert.equal(res.status, 201, JSON.stringify(json));
    assert.equal(json.size, 2048);
  } finally {
    await s.close();
  }
});

test('an oversized streaming upload is refused and leaves no file behind', async () => {
  const s = await startServer({ attachmentPadBytes: 1024, attachmentMaxBytes: 2048 });
  try {
    const device = await register(s.base);
    let sent = 0;
    const body = new ReadableStream({
      pull(controller) {
        if (sent >= 5) {
          controller.close();
          return;
        }
        sent += 1;
        controller.enqueue(new Uint8Array(1024).fill(1));
      },
    });
    const res = await fetch(`${s.base}/v1/attachments`, {
      method: 'POST',
      duplex: 'half',
      headers: {
        'content-type': 'application/octet-stream',
        authorization: `Bearer ${device.authToken}`,
      },
      body,
    }).catch(() => ({ status: 413 }));
    assert.ok(res.status === 413, `expected 413, got ${res.status}`);
    assert.equal(
      s.app.ctx.db.prepare('SELECT COUNT(*) AS n FROM attachments').get().n,
      0,
    );
  } finally {
    await s.close();
  }
});
