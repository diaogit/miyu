import { randomBytes, createHash } from 'node:crypto';

/** 128-bit random identifier, URL-safe. */
export function newId() {
  return randomBytes(16).toString('base64url');
}

/** 256-bit bearer token handed to a device exactly once at registration. */
export function newToken() {
  return randomBytes(32).toString('base64url');
}

/**
 * Tokens are stored hashed, so a database leak does not hand out working
 * credentials. SHA-256 is enough here: tokens are 256 bits of entropy and are
 * never user-chosen, so there is nothing to brute force.
 */
export function hashToken(token) {
  return createHash('sha256').update(token, 'utf8').digest('hex');
}

/**
 * We never persist or log client IPs. The rate limiter still needs a stable
 * key per client, so it uses a truncated salted digest instead.
 */
const IP_SALT = randomBytes(16);

export function ipDigest(ip) {
  return createHash('sha256').update(IP_SALT).update(ip ?? '').digest('base64url').slice(0, 16);
}
