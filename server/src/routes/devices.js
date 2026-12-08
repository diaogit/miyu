import { HttpError, notFound } from '../lib/errors.js';
import { newId, newToken, hashToken } from '../lib/ids.js';
import { sendJson, sendNoContent, readJson } from '../lib/http.js';
import { authenticate, arrayOf, b64Bytes, intInRange, objectOf } from '../lib/validate.js';

const MAX_BODY = 64 * 1024;

// Wire sizes are dictated by libsignal: Curve25519 keys are serialized as a
// one-byte type tag plus 32 key bytes, and KYBER_1024 public keys as a one-byte
// tag plus 1568 bytes. Enforcing them here keeps every client honest.
const EC_KEY_BYTES = 33;
const KYBER_KEY_BYTES = 1569;
const SIGNATURE_BYTES = 64;

function parsePreKeyList(raw, max) {
  return arrayOf(raw, max, 'oneTimePreKeys').map((entry, i) => {
    const obj = objectOf(entry, `oneTimePreKeys[${i}]`);
    return {
      id: intInRange(obj.id, 1, 0xffffff, `oneTimePreKeys[${i}].id`),
      publicKey: b64Bytes(obj.publicKey, EC_KEY_BYTES, `oneTimePreKeys[${i}].publicKey`),
    };
  });
}

export function registerDeviceRoutes(router, ctx) {
  const { stmts, db, config, limiter } = ctx;

  // POST /v1/devices — create an anonymous device identity.
  // No phone number, no email, no password: the client proves ownership of the
  // identity key later by decrypting with it, and this bearer token is the only
  // credential the server ever holds (hashed).
  router.post('/v1/devices', async (req, res) => {
    if (!limiter.register.take(ctx.ipKey(req))) {
      throw new HttpError(429, 'rate_limited', 'too many registrations');
    }
    const body = await readJson(req, MAX_BODY);

    const registrationId = intInRange(body.registrationId, 1, 0x3fff, 'registrationId');
    const identityKey = b64Bytes(body.identityKey, EC_KEY_BYTES, 'identityKey');
    const signedPreKey = objectOf(body.signedPreKey, 'signedPreKey');
    const spkId = intInRange(signedPreKey.id, 1, 0xffffff, 'signedPreKey.id');
    const spkPub = b64Bytes(signedPreKey.publicKey, EC_KEY_BYTES, 'signedPreKey.publicKey');
    const spkSig = b64Bytes(signedPreKey.signature, SIGNATURE_BYTES, 'signedPreKey.signature');
    const kyber = objectOf(body.kyberPreKey, 'kyberPreKey');
    const kyberId = intInRange(kyber.id, 1, 0xffffff, 'kyberPreKey.id');
    const kyberPub = b64Bytes(kyber.publicKey, KYBER_KEY_BYTES, 'kyberPreKey.publicKey');
    const kyberSig = b64Bytes(kyber.signature, SIGNATURE_BYTES, 'kyberPreKey.signature');
    const preKeys = parsePreKeyList(body.oneTimePreKeys ?? [], config.maxPreKeysPerDevice);

    const deviceId = newId();
    const authToken = newToken();
    const now = Date.now();

    db.exec('BEGIN IMMEDIATE');
    try {
      stmts.insertDevice.run(
        deviceId,
        registrationId,
        identityKey,
        spkId,
        spkPub,
        spkSig,
        kyberId,
        kyberPub,
        kyberSig,
        hashToken(authToken),
        now,
      );
      for (const pk of preKeys) {
        stmts.insertPreKey.run(deviceId, pk.id, pk.publicKey);
      }
      db.exec('COMMIT');
    } catch (err) {
      db.exec('ROLLBACK');
      throw err;
    }

    ctx.log.info('device.registered', {
      device: ctx.prefix(deviceId),
      preKeys: preKeys.length,
    });

    sendJson(res, 201, {
      deviceId,
      authToken,
      serverTime: now,
      envelopeBytes: config.envelopeBytes,
      preKeyLowWatermark: config.preKeyLowWatermark,
    });
  });

  // GET /v1/devices/{id}/bundle — hand out the material needed to start a
  // session. One one-time prekey is consumed per call, exactly once.
  router.get('/v1/devices/:id/bundle', async (req, res, params) => {
    authenticate(req, stmts);

    const device = stmts.bundleById.get(params.id);
    if (!device) throw notFound('unknown_device');

    db.exec('BEGIN IMMEDIATE');
    let oneTimePreKey = null;
    try {
      const available = stmts.takePreKey.get(params.id);
      if (available) {
        stmts.deletePreKey.run(params.id, available.prekey_id);
        oneTimePreKey = {
          id: available.prekey_id,
          publicKey: Buffer.from(available.prekey).toString('base64'),
        };
      }
      db.exec('COMMIT');
    } catch (err) {
      db.exec('ROLLBACK');
      throw err;
    }

    sendJson(res, 200, {
      deviceId: device.id,
      registrationId: device.registration_id,
      identityKey: Buffer.from(device.identity_key).toString('base64'),
      signedPreKey: {
        id: device.signed_prekey_id,
        publicKey: Buffer.from(device.signed_prekey).toString('base64'),
        signature: Buffer.from(device.signed_prekey_sig).toString('base64'),
      },
      // The long-lived Kyber prekey is the PQ half of PQXDH. It is reused
      // across sessions the same way a signed prekey is, on purpose: rotating
      // it would create a window where in-flight messages cannot be read.
      kyberPreKey: {
        id: device.kyber_prekey_id,
        publicKey: Buffer.from(device.kyber_prekey).toString('base64'),
        signature: Buffer.from(device.kyber_prekey_sig).toString('base64'),
      },
      oneTimePreKey,
    });
  });

  // PUT /v1/devices/me/prekeys — top the one-time prekey pool back up.
  router.put('/v1/devices/me/prekeys', async (req, res) => {
    const self = authenticate(req, stmts);
    const body = await readJson(req, MAX_BODY);
    const preKeys = parsePreKeyList(body.oneTimePreKeys ?? [], config.maxPreKeysPerDevice);

    let stored = 0;
    db.exec('BEGIN IMMEDIATE');
    try {
      const { n: current } = stmts.countPreKeys.get(self.id);
      const room = Math.max(0, config.maxPreKeysPerDevice - current);
      for (const pk of preKeys.slice(0, room)) {
        stmts.insertPreKey.run(self.id, pk.id, pk.publicKey);
        stored += 1;
      }
      db.exec('COMMIT');
    } catch (err) {
      db.exec('ROLLBACK');
      throw err;
    }

    const { n: total } = stmts.countPreKeys.get(self.id);
    sendJson(res, 200, {
      stored,
      total,
      lowWatermark: config.preKeyLowWatermark,
      needsReplenish: total < config.preKeyLowWatermark,
    });
  });

  // PUT /v1/devices/me/kyber-prekey — rotate the long-lived PQ prekey.
  router.put('/v1/devices/me/kyber-prekey', async (req, res) => {
    const self = authenticate(req, stmts);
    const body = await readJson(req, MAX_BODY);
    const kyber = objectOf(body.kyberPreKey, 'kyberPreKey');
    const id = intInRange(kyber.id, 1, 0xffffff, 'kyberPreKey.id');
    const publicKey = b64Bytes(kyber.publicKey, KYBER_KEY_BYTES, 'kyberPreKey.publicKey');
    const signature = b64Bytes(kyber.signature, SIGNATURE_BYTES, 'kyberPreKey.signature');
    stmts.updateKyberPreKey.run(id, publicKey, signature, self.id);
    sendJson(res, 200, { kyberPreKeyId: id });
  });

  // DELETE /v1/devices/me — account deletion wipes everything we hold.
  router.del('/v1/devices/me', async (req, res) => {
    const self = authenticate(req, stmts);
    const blobs = stmts.attachmentIdsByOwner.all(self.id).map((row) => row.id);

    db.exec('BEGIN IMMEDIATE');
    try {
      stmts.deleteMessagesForDevice.run(self.id, self.id);
      stmts.deleteAttachmentsByOwner.run(self.id);
      stmts.deleteDevice.run(self.id);
      db.exec('COMMIT');
    } catch (err) {
      db.exec('ROLLBACK');
      throw err;
    }

    for (const id of blobs) await ctx.blobs.remove(id);
    ctx.log.info('device.deleted', { device: ctx.prefix(self.id) });
    sendNoContent(res);
  });
}
