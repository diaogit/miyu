import { mkdir, rm, writeFile } from 'node:fs/promises';
import { dirname } from 'node:path';

import { config as defaultConfig } from './config.js';
import { buildApp } from './app.js';
import { log } from './lib/log.js';

/**
 * Fail with one actionable line instead of a stack trace.
 *
 * A bind-mounted ./data directory arrives owned by root, while this process
 * runs as uid 1000, so the very first sqlite open throws. In a container with
 * `restart: unless-stopped` that turns into an endless restart loop with a
 * cryptic log, which is worse than a clear refusal to start.
 */
async function assertWritable(dir, label) {
  try {
    await mkdir(dir, { recursive: true });
    const probe = `${dir}/.write-probe`;
    await writeFile(probe, 'ok');
    await rm(probe);
  } catch (err) {
    const uid = process.getuid?.();
    const gid = process.getgid?.();
    log.error('data.not_writable', {
      which: label,
      dir,
      code: err.code,
      err: err.message,
      uid,
      gid,
      hint: `on the host: sudo chown -R ${uid}:${gid} <the host directory you bind-mounted to /app/data>`,
    });
    process.exit(1);
  }
}

await assertWritable(dirname(defaultConfig.dbPath), 'db');
await assertWritable(defaultConfig.blobDir, 'blobs');

const { server, ctx, startSweeper, close } = buildApp({ config: defaultConfig });

startSweeper();

server.listen(defaultConfig.port, defaultConfig.host, () => {
  log.info('server.listening', {
    host: defaultConfig.host,
    port: defaultConfig.port,
    envelopeBytes: defaultConfig.envelopeBytes,
    dbPath: defaultConfig.dbPath,
  });
});

let shuttingDown = false;
async function shutdown(signal) {
  if (shuttingDown) return;
  shuttingDown = true;
  log.info('server.shutdown', { signal });
  try {
    await close();
  } finally {
    process.exit(0);
  }
}

process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('SIGINT', () => shutdown('SIGINT'));
process.on('unhandledRejection', (err) => {
  log.error('unhandledRejection', { err: String(err?.message ?? err) });
});
