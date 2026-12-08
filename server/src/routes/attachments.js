import { HttpError, notFound } from '../lib/errors.js';
import { newId } from '../lib/ids.js';
import { sendJson } from '../lib/http.js';
import { authenticate } from '../lib/validate.js';
import { Transform } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { rm } from 'node:fs/promises';

export function registerAttachmentRoutes(router, ctx) {
  const { stmts, config, limiter, blobs } = ctx;

  // POST /v1/attachments — upload ciphertext only.
  // Size must be a multiple of `attachmentPadBytes` so the server cannot tell a
  // 3 KB sticker from a 3 MB photo's first chunk by looking at storage.
  router.post('/v1/attachments', async (req, res) => {
    const self = authenticate(req, stmts);
    if (!limiter.device.take(self.id)) {
      throw new HttpError(429, 'rate_limited', 'too many uploads');
    }

    const declared = Number(req.headers['content-length'] ?? NaN);
    if (Number.isFinite(declared)) {
      if (declared > config.attachmentMaxBytes) {
        throw new HttpError(413, 'blob_too_large', `blob exceeds ${config.attachmentMaxBytes} bytes`);
      }
      if (declared % config.attachmentPadBytes !== 0) {
        throw new HttpError(
          400,
          'invalid_blob_size',
          `blob size must be a multiple of ${config.attachmentPadBytes}`,
        );
      }
    }

    const id = newId();
    const sink = await blobs.createSink(id);

    let received = 0;
    const meter = new Transform({
      transform(chunk, _encoding, callback) {
        received += chunk.byteLength;
        if (received > config.attachmentMaxBytes) {
          callback(new HttpError(413, 'blob_too_large', `blob exceeds ${config.attachmentMaxBytes} bytes`));
          return;
        }
        callback(null, chunk);
      },
    });

    try {
      await pipeline(req, meter, sink.stream);
    } catch (err) {
      await rm(sink.path, { force: true });
      throw err instanceof HttpError
        ? err
        : new HttpError(400, 'upload_failed', 'upload aborted');
    }

    if (received === 0 || received % config.attachmentPadBytes !== 0) {
      await rm(sink.path, { force: true });
      throw new HttpError(
        400,
        'invalid_blob_size',
        `blob size must be a positive multiple of ${config.attachmentPadBytes}`,
      );
    }

    const now = Date.now();
    const expiresAt = now + config.attachmentTtlSeconds * 1000;
    stmts.insertAttachment.run(id, self.id, received, now, expiresAt);

    sendJson(res, 201, { blobId: id, size: received, expiresAt });
  });

  // GET /v1/attachments/{id} — any authenticated device may fetch a blob it
  // knows the id of. Ids are 128-bit random and only ever travel inside an
  // E2EE envelope, so knowing one is the capability.
  router.get('/v1/attachments/:id', async (req, res, params) => {
    authenticate(req, stmts);
    const meta = stmts.attachmentById.get(params.id);
    if (!meta) throw notFound('unknown_blob');

    const size = await blobs.sizeOf(params.id);
    if (size === null) throw notFound('unknown_blob');

    res.writeHead(200, {
      'content-type': 'application/octet-stream',
      'content-length': size,
      'cache-control': 'no-store',
    });
    blobs.readStream(params.id).pipe(res);
  });

  // DELETE /v1/attachments/{id} — the uploader can free storage early.
  router.del('/v1/attachments/:id', async (req, res, params) => {
    const self = authenticate(req, stmts);
    const meta = stmts.attachmentById.get(params.id);
    if (!meta || meta.owner_id !== self.id) throw notFound('unknown_blob');
    stmts.deleteAttachment.run(params.id);
    await blobs.remove(params.id);
    res.writeHead(204, { 'cache-control': 'no-store' });
    res.end();
  });
}
