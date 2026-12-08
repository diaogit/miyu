import { HttpError, badRequest, notFound } from '../lib/errors.js';
import { newId } from '../lib/ids.js';
import { sendJson, readJson } from '../lib/http.js';
import { authenticate, optionalString } from '../lib/validate.js';

const MAX_BODY = 64 * 1024;
const MAX_PENDING_PER_FLUSH = 200;

function toWire(row) {
  return {
    id: row.id,
    from: row.sender_id,
    envelope: Buffer.from(row.envelope).toString('base64'),
    createdAt: row.created_at,
  };
}

export function registerMessageRoutes(router, ctx) {
  const { stmts, config, limiter } = ctx;

  // POST /v1/messages — accept one fixed-size ciphertext envelope.
  // The server cannot read it and does not need to: length is constant by
  // construction, so nothing about the content leaks through the wire format.
  router.post('/v1/messages', async (req, res) => {
    const self = authenticate(req, stmts);
    if (!limiter.device.take(self.id)) {
      throw new HttpError(429, 'rate_limited', 'too many messages');
    }

    const body = await readJson(req, MAX_BODY);

    if (typeof body.to !== 'string' || body.to.length === 0 || body.to.length > 64) {
      throw badRequest('invalid_field', 'to must be a device id');
    }
    if (typeof body.envelope !== 'string') {
      throw badRequest('invalid_field', 'envelope must be a base64 string');
    }
    const envelope = Buffer.from(body.envelope, 'base64');
    if (envelope.length !== config.envelopeBytes) {
      // Rejecting non-conforming lengths is what keeps every stored message
      // exactly `envelopeBytes` long.
      throw badRequest(
        'invalid_envelope_size',
        `envelope must be exactly ${config.envelopeBytes} bytes`,
      );
    }
    const idempotencyKey = optionalString(body.idempotencyKey, 64, 'idempotencyKey');

    if (!stmts.deviceById.get(body.to)) throw notFound('unknown_recipient');

    if (idempotencyKey) {
      const existing = stmts.messageByIdempotency.get(self.id, idempotencyKey);
      if (existing) {
        sendJson(res, 200, { messageId: existing.id, duplicate: true });
        return;
      }
    }

    const id = newId();
    const now = Date.now();
    const expiresAt = now + config.messageTtlSeconds * 1000;

    try {
      stmts.insertMessage.run(id, body.to, self.id, envelope, idempotencyKey, now, expiresAt);
    } catch (err) {
      // Concurrent retry with the same idempotency key: return the winner.
      const race = idempotencyKey && stmts.messageByIdempotency.get(self.id, idempotencyKey);
      if (!race) throw err;
      sendJson(res, 200, { messageId: race.id, duplicate: true });
      return;
    }

   const delivered = ctx.sse.publish(body.to, {
      id,
      from: self.id,
      envelope: envelope.toString('base64'),
      createdAt: now,
    });

    sendJson(res, 201, { messageId: id, serverTime: now, delivered });
  });

  // GET /v1/messages — live delivery stream (SSE). Pending envelopes are
  // flushed first so a reconnect never needs a separate backfill call.
  router.get('/v1/messages', async (req, res) => {
    const self = authenticate(req, stmts);
    const pending = stmts.pendingFor.all(self.id, MAX_PENDING_PER_FLUSH);

    ctx.sse.open(self.id, res);
    for (const row of pending) {
      res.write(`id: ${row.id}\nevent: message\ndata: ${JSON.stringify(toWire(row))}\n\n`);
    }
    ctx.log.debug('sse.open', {
      device: ctx.prefix(self.id),
      pending: pending.length,
      streams: ctx.sse.subscribers,
    });
  });

  // GET /v1/messages/pending — plain JSON fallback for clients that cannot
  // hold a stream (or are behind a proxy that buffers SSE).
  router.get('/v1/messages/pending', async (req, res) => {
    const self = authenticate(req, stmts);
    const rows = stmts.pendingFor.all(self.id, MAX_PENDING_PER_FLUSH);
    sendJson(res, 200, { messages: rows.map(toWire) });
  });

  // POST /v1/messages/{id}/ack — delete-on-read. After this the server holds
  // no copy anywhere except possibly a WAL page that the next checkpoint frees.
  router.post('/v1/messages/:id/ack', async (req, res, params) => {
    const self = authenticate(req, stmts);
    const result = stmts.deleteMessageFor.run(params.id, self.id);
    if (result.changes === 0) throw notFound('unknown_message');
    res.writeHead(204, { 'cache-control': 'no-store' });
    res.end();
  });
}
