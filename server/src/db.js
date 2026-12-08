import { DatabaseSync } from 'node:sqlite';
import { mkdirSync } from 'node:fs';
import { dirname } from 'node:path';

const SCHEMA = `
CREATE TABLE IF NOT EXISTS devices (
  id                 TEXT PRIMARY KEY,
  registration_id    INTEGER NOT NULL,
  identity_key       BLOB    NOT NULL,
  signed_prekey_id   INTEGER NOT NULL,
  signed_prekey      BLOB    NOT NULL,
  signed_prekey_sig  BLOB    NOT NULL,
  kyber_prekey_id    INTEGER NOT NULL,
  kyber_prekey       BLOB    NOT NULL,
  kyber_prekey_sig   BLOB    NOT NULL,
  auth_hash          TEXT    NOT NULL UNIQUE,
  created_at         INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS prekeys (
  device_id  TEXT    NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  prekey_id  INTEGER NOT NULL,
  prekey     BLOB    NOT NULL,
  PRIMARY KEY (device_id, prekey_id)
);
CREATE INDEX IF NOT EXISTS prekeys_by_device ON prekeys(device_id);

CREATE TABLE IF NOT EXISTS messages (
  id              TEXT PRIMARY KEY,
  recipient_id    TEXT    NOT NULL,
  sender_id       TEXT    NOT NULL,
  envelope        BLOB    NOT NULL,
  idempotency_key TEXT,
  created_at      INTEGER NOT NULL,
  expires_at      INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS messages_pending ON messages(recipient_id, created_at);
CREATE INDEX IF NOT EXISTS messages_expiry ON messages(expires_at);
CREATE UNIQUE INDEX IF NOT EXISTS messages_idempotency
  ON messages(sender_id, idempotency_key)
  WHERE idempotency_key IS NOT NULL;

CREATE TABLE IF NOT EXISTS attachments (
  id         TEXT PRIMARY KEY,
  owner_id   TEXT    NOT NULL,
  size       INTEGER NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS attachments_expiry ON attachments(expires_at);
`;

export function openDb(path) {
  if (path !== ':memory:') mkdirSync(dirname(path), { recursive: true });
  const db = new DatabaseSync(path);
  db.exec('PRAGMA journal_mode = WAL');
  db.exec('PRAGMA synchronous = NORMAL');
  db.exec('PRAGMA foreign_keys = ON');
  db.exec('PRAGMA busy_timeout = 5000');
  db.exec(SCHEMA);
  return db;
}

/** Prepared statements, built once per connection. */
export function statements(db) {
  return {
    insertDevice: db.prepare(
      `INSERT INTO devices
         (id, registration_id, identity_key, signed_prekey_id, signed_prekey,
          signed_prekey_sig, kyber_prekey_id, kyber_prekey, kyber_prekey_sig,
          auth_hash, created_at)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)`,
    ),
    updateKyberPreKey: db.prepare(
      'UPDATE devices SET kyber_prekey_id = ?, kyber_prekey = ?, kyber_prekey_sig = ? WHERE id = ?',
    ),
    deviceByAuth: db.prepare('SELECT * FROM devices WHERE auth_hash = ?'),
    deviceById: db.prepare('SELECT id FROM devices WHERE id = ?'),
    bundleById: db.prepare(
      `SELECT id, registration_id, identity_key, signed_prekey_id, signed_prekey,
              signed_prekey_sig, kyber_prekey_id, kyber_prekey, kyber_prekey_sig
         FROM devices WHERE id = ?`,
    ),
    deleteDevice: db.prepare('DELETE FROM devices WHERE id = ?'),
    deleteMessagesForDevice: db.prepare(
      'DELETE FROM messages WHERE recipient_id = ? OR sender_id = ?',
    ),
    deleteAttachmentsByOwner: db.prepare('DELETE FROM attachments WHERE owner_id = ?'),
    attachmentIdsByOwner: db.prepare('SELECT id FROM attachments WHERE owner_id = ?'),

    insertPreKey: db.prepare(
      'INSERT OR REPLACE INTO prekeys (device_id, prekey_id, prekey) VALUES (?, ?, ?)',
    ),
    countPreKeys: db.prepare('SELECT COUNT(*) AS n FROM prekeys WHERE device_id = ?'),
    takePreKey: db.prepare(
      `SELECT prekey_id, prekey FROM prekeys
        WHERE device_id = ?
        ORDER BY prekey_id
        LIMIT 1`,
    ),
    deletePreKey: db.prepare('DELETE FROM prekeys WHERE device_id = ? AND prekey_id = ?'),

    insertMessage: db.prepare(
      `INSERT INTO messages
         (id, recipient_id, sender_id, envelope, idempotency_key, created_at, expires_at)
       VALUES (?, ?, ?, ?, ?, ?, ?)`,
    ),
    messageById: db.prepare('SELECT * FROM messages WHERE id = ?'),
    messageByIdempotency: db.prepare(
      'SELECT id FROM messages WHERE sender_id = ? AND idempotency_key = ?',
    ),
    pendingFor: db.prepare(
      `SELECT id, sender_id, envelope, created_at FROM messages
        WHERE recipient_id = ?
        ORDER BY created_at
        LIMIT ?`,
    ),
    deleteMessageFor: db.prepare('DELETE FROM messages WHERE id = ? AND recipient_id = ?'),
    expiredMessages: db.prepare('SELECT id FROM messages WHERE expires_at <= ?'),
    deleteMessageById: db.prepare('DELETE FROM messages WHERE id = ?'),
    countMessagesFor: db.prepare('SELECT COUNT(*) AS n FROM messages WHERE recipient_id = ?'),

    insertAttachment: db.prepare(
      'INSERT INTO attachments (id, owner_id, size, created_at, expires_at) VALUES (?, ?, ?, ?, ?)',
    ),
    attachmentById: db.prepare('SELECT id, owner_id, size FROM attachments WHERE id = ?'),
    expiredAttachments: db.prepare('SELECT id FROM attachments WHERE expires_at <= ?'),
    deleteAttachment: db.prepare('DELETE FROM attachments WHERE id = ?'),
  };
}
