import { createServer } from 'node:http';
import { performance } from 'node:perf_hooks';
import { randomUUID } from 'node:crypto';

import { openDb, statements } from './db.js';
import { createBlobStore } from './blobs.js';
import { createSseHub } from './sse.js';
import { createRateLimiter } from './lib/ratelimit.js';
import { createRouter, sendJson } from './lib/http.js';
import { HttpError } from './lib/errors.js';
import { ipDigest } from './lib/ids.js';
import { idPrefix, log } from './lib/log.js';
import { registerDeviceRoutes } from './routes/devices.js';
import { registerMessageRoutes } from './routes/messages.js';
import { registerAttachmentRoutes } from './routes/attachments.js';

function clientIp(req) {
  // Only trust a proxy header when the operator says one is in front, otherwise
  // any client could spoof its own limiter bucket.
  if (process.env.TRUST_PROXY === '1') {
    const forwarded = req.headers['x-forwarded-for'];
    if (typeof forwarded === 'string' && forwarded.length > 0) {
      return forwarded.split(',')[0].trim();
    }
  }
  return req.socket.remoteAddress ?? '';
}

export function buildApp(overrides = {}) {
  const config = { ...overrides.config };

  const db = openDb(config.dbPath);
  const stmts = statements(db);
  const blobs = createBlobStore({ dir: config.blobDir });
  const sse = createSseHub({ heartbeatMs: config.sseHeartbeatMs });

  const ctx = {
    config,
    db,
    stmts,
    blobs,
    sse,
    log,
    prefix: idPrefix,
    ipKey: (req) => ipDigest(clientIp(req)),
    limiter: {
      register: createRateLimiter({ limit: config.rateLimit.registerPerIpHour, windowMs: 3600_000 }),
      device: createRateLimiter({ limit: config.rateLimit.devicePerMinute, windowMs: 60_000 }),
      ip: createRateLimiter({ limit: config.rateLimit.ipPerMinute, windowMs: 60_000 }),
    },
  };

  const router = createRouter();
  router.get('/healthz', async (_req, res) => {
    sendJson(res, 200, { ok: true, time: Date.now() });
  });
  registerDeviceRoutes(router, ctx);
  registerMessageRoutes(router, ctx);
  registerAttachmentRoutes(router, ctx);

  function fail(res, err, reqId) {
    const status = err instanceof HttpError ? err.status : 500;
    const code = err instanceof HttpError ? err.code : 'internal_error';
    if (status >= 500) log.error('request.failed', { reqId, err: String(err?.message ?? err) });
    if (res.headersSent) {
      res.end();
      return;
    }
    sendJson(res, status, { error: { code, message: status >= 500 ? code : err.message } });
  }

  const server = createServer(async (req, res) => {
    const reqId = randomUUID();
    const started = performance.now();
    res.setHeader('x-content-type-options', 'nosniff');
    res.setHeader('referrer-policy', 'no-referrer');

    let pathname = '/';
    try {
      const url = new URL(req.url ?? '/', 'http://localhost');
      pathname = url.pathname;

      if (!ctx.limiter.ip.take(ctx.ipKey(req))) {
        throw new HttpError(429, 'rate_limited', 'rate limited');
      }

      const { handler, params, pathMatched } = router.resolve(req.method, pathname);
      if (!handler) {
        throw pathMatched
          ? new HttpError(405, 'method_not_allowed', 'method not allowed')
          : new HttpError(404, 'not_found', 'not found');
      }
      await handler(req, res, params);
    } catch (err) {
      fail(res, err, reqId);
    } finally {
      const durationMs = Math.round(performance.now() - started);
      // No IP, no token, no body: logs must not become a metadata archive.
      log.debug('request', {
        reqId,
        method: req.method,
        path: pathname,
        status: res.statusCode,
        durationMs,
      });
    }
  });

  server.requestTimeout = config.requestTimeoutMs;
  server.headersTimeout = Math.min(config.requestTimeoutMs, 20_000);
  // SSE streams are long-lived; do not let keep-alive tear them down early.
  server.keepAliveTimeout = 65_000;

  let sweeper = null;
  function startSweeper() {
    sweeper = setInterval(() => {
      const now = Date.now();
      try {
        const expiredMessages = stmts.expiredMessages.all(now);
        for (const row of expiredMessages) stmts.deleteMessageById.run(row.id);

        const expiredBlobs = stmts.expiredAttachments.all(now);
        for (const row of expiredBlobs) {
          stmts.deleteAttachment.run(row.id);
          blobs.remove(row.id).catch(() => {});
        }

        ctx.limiter.ip.sweep();
        ctx.limiter.device.sweep();
        ctx.limiter.register.sweep();

        if (expiredMessages.length || expiredBlobs.length) {
          log.info('sweep', {
            messages: expiredMessages.length,
            attachments: expiredBlobs.length,
          });
        }
      } catch (err) {
        log.error('sweep.failed', { err: String(err?.message ?? err) });
      }
    }, config.sweepIntervalMs);
    sweeper.unref();
  }

  async function close() {
    if (sweeper) clearInterval(sweeper);
    sse.stop();
    await new Promise((resolve) => server.close(resolve));
    db.close();
  }

  return { server, ctx, startSweeper, close, config };
}
