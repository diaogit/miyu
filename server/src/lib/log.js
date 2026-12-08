/**
 * Structured JSON-lines logging.
 *
 * Design rule: never log an IP, a bearer token, an envelope body, or a full
 * device id. Ids are truncated to a prefix that is only useful for correlating
 * a single request, not for building a social graph from logs.
 */
const LEVELS = { debug: 10, info: 20, warn: 30, error: 40 };
const threshold = LEVELS[process.env.LOG_LEVEL ?? 'info'] ?? LEVELS.info;

export function idPrefix(id) {
  return typeof id === 'string' ? id.slice(0, 8) : undefined;
}

function emit(level, msg, fields) {
  if (LEVELS[level] < threshold) return;
  const record = { ts: new Date().toISOString(), level, msg };
  if (fields) {
    for (const [key, value] of Object.entries(fields)) {
      if (value !== undefined) record[key] = value;
    }
  }
  process.stdout.write(`${JSON.stringify(record)}\n`);
}

export const log = {
  debug: (msg, fields) => emit('debug', msg, fields),
  info: (msg, fields) => emit('info', msg, fields),
  warn: (msg, fields) => emit('warn', msg, fields),
  error: (msg, fields) => emit('error', msg, fields),
};
