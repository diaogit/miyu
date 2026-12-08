import { badRequest, unauthorized } from './errors.js';
import { hashToken } from './ids.js';

export function b64Bytes(value, bytes, field) {
  if (typeof value !== 'string' || value.length === 0) {
    throw badRequest('invalid_field', `${field} must be a base64 string`);
  }
  if (!/^[A-Za-z0-9+/_-]+={0,2}$/.test(value)) {
    throw badRequest('invalid_field', `${field} must be base64`);
  }
  const buf = Buffer.from(value, value.includes('-') || value.includes('_') ? 'base64url' : 'base64');
  if (buf.length !== bytes) {
    throw badRequest('invalid_field', `${field} must be exactly ${bytes} bytes`);
  }
  return buf;
}

export function intInRange(value, min, max, field) {
  if (!Number.isInteger(value) || value < min || value > max) {
    throw badRequest('invalid_field', `${field} must be an integer in [${min}, ${max}]`);
  }
  return value;
}

export function arrayOf(value, maxLen, field) {
  if (!Array.isArray(value)) throw badRequest('invalid_field', `${field} must be an array`);
  if (value.length > maxLen) {
    throw badRequest('invalid_field', `${field} holds at most ${maxLen} items`);
  }
  return value;
}

export function objectOf(value, field) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)) {
    throw badRequest('invalid_field', `${field} must be an object`);
  }
  return value;
}

export function optionalString(value, maxLen, field) {
  if (value === undefined || value === null) return null;
  if (typeof value !== 'string' || value.length === 0 || value.length > maxLen) {
    throw badRequest('invalid_field', `${field} must be a string of 1..${maxLen} chars`);
  }
  return value;
}

/**
 * Resolves the caller from `Authorization: Bearer <token>`.
 * Only the hash is compared, and only the hash is stored.
 */
export function authenticate(req, stmts) {
  const header = req.headers.authorization ?? '';
  const match = /^Bearer ([A-Za-z0-9_-]{20,200})$/.exec(header);
  if (!match) throw unauthorized('missing bearer token');
  const row = stmts.deviceByAuth.get(hashToken(match[1]));
  if (!row) throw unauthorized('unknown token');
  return row;
}
