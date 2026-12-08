package app.e2ee.chat

import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.util.KeyHelper
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.kem.KEMPublicKey
import java.nio.ByteBuffer
import java.util.Base64

/**
 * Key generation and the fixed-size envelope format.
 *
 * Envelope layout (exactly [ENVELOPE_BYTES] on the wire):
 *
 *   0        type      1 byte   (2 = SignalMessage, 3 = PreKeySignalMessage)
 *   1..4     length    4 bytes  big endian, length of the ciphertext
 *   5..      ciphertext         libsignal output
 *   ...      zero padding
 *
 * The relay rejects any other length, so the server cannot tell a one-word reply
 * from a 1.5 KB PQXDH handshake by looking at the stored rows.
 */
object Keys {
    const val ENVELOPE_BYTES = 4096
    const val TYPE_WHISPER = 2
    const val TYPE_PREKEY = 3

    private const val HEADER_BYTES = 5

    fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun unb64(text: String): ByteArray = Base64.getDecoder().decode(text)

    fun registrationId(): Int = KeyHelper.generateRegistrationId(false)

    fun newIdentity(): IdentityKeyPair = IdentityKeyPair.generate()

    fun newSignedPreKey(identity: IdentityKeyPair, id: Int): SignedPreKeyRecord {
        val pair = ECKeyPair.generate()
        val signature = identity.privateKey.calculateSignature(pair.publicKey.serialize())
        return SignedPreKeyRecord(id, System.currentTimeMillis(), pair, signature)
    }

    fun newKyberPreKey(identity: IdentityKeyPair, id: Int): KyberPreKeyRecord {
        val pair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val signature = identity.privateKey.calculateSignature(pair.publicKey.serialize())
        return KyberPreKeyRecord(id, System.currentTimeMillis(), pair, signature)
    }

    fun newPreKey(id: Int): PreKeyRecord = PreKeyRecord(id, ECKeyPair.generate())

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { java.security.SecureRandom().nextBytes(it) }

    /** Random identifier, URL-safe (no padding). */
    fun randomId(size: Int): String =
        java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes(size))

    fun randomInt(): Int = org.signal.libsignal.protocol.util.KeyHelper.generateRegistrationId(false) + 1

    fun pad(type: Int, ciphertext: ByteArray): ByteArray {
        require(type == TYPE_WHISPER || type == TYPE_PREKEY) { "unknown ciphertext type $type" }
        require(ciphertext.size <= ENVELOPE_BYTES - HEADER_BYTES) {
            "ciphertext of ${ciphertext.size} bytes does not fit the envelope"
        }
        val out = ByteArray(ENVELOPE_BYTES)
        out[0] = type.toByte()
        ByteBuffer.wrap(out, 1, 4).putInt(ciphertext.size)
        ciphertext.copyInto(out, HEADER_BYTES)
        return out
    }

    fun unpad(envelope: ByteArray): Pair<Int, ByteArray> {
        require(envelope.size == ENVELOPE_BYTES) { "envelope must be $ENVELOPE_BYTES bytes" }
        val type = envelope[0].toInt() and 0xff
        val length = ByteBuffer.wrap(envelope, 1, 4).int
        require(length in 1..(ENVELOPE_BYTES - HEADER_BYTES)) { "corrupt envelope length $length" }
        return type to envelope.copyOfRange(HEADER_BYTES, HEADER_BYTES + length)
    }

    /** Builds the libsignal bundle from the relay's JSON payload. */
    fun bundleFrom(json: RelayClient.BundleJson): PreKeyBundle {
        val preKeyId = json.oneTimePreKeyId ?: PreKeyBundle.NULL_PRE_KEY_ID
        val preKey = json.oneTimePreKey?.let { ECPublicKey(unb64(it)) }
        return PreKeyBundle(
            json.registrationId,
            1,
            preKeyId,
            preKey,
            json.signedPreKeyId,
            ECPublicKey(unb64(json.signedPreKeyPublic)),
            unb64(json.signedPreKeySignature),
            IdentityKey(unb64(json.identityKey)),
            json.kyberPreKeyId,
            KEMPublicKey(unb64(json.kyberPreKeyPublic)),
            unb64(json.kyberPreKeySignature),
        )
    }
}
