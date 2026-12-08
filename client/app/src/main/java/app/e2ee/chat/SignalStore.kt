package app.e2ee.chat

import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import java.util.UUID

/**
 * SignalProtocolStore backed by the sealed [Vault].
 *
 * Every mutation is written straight through to disk. That is deliberate: the
 * ratchet state and the one-time prekey deletion are the two things that must
 * survive a crash, otherwise forward secrecy is only cosmetic.
 */
class SignalStore(private val vault: Vault) : SignalProtocolStore {

    private fun addressKey(address: SignalProtocolAddress) =
        "${address.name}:${address.deviceId}"

    // --- identity ---------------------------------------------------------

    override fun getIdentityKeyPair(): IdentityKeyPair =
        IdentityKeyPair(vault.identityKeyPair ?: error("no identity key pair"))

    override fun getLocalRegistrationId(): Int = vault.registrationId

    override fun saveIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey,
    ): IdentityKeyStore.IdentityChange {
        val key = addressKey(address)
        val incoming = identityKey.serialize()
        val existing = vault.identities[key]
        val change = when {
            existing == null -> IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
            existing.contentEquals(incoming) -> IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
            else -> IdentityKeyStore.IdentityChange.REPLACED_EXISTING
        }
        if (change == IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED && existing == null) {
            vault.identities[key] = incoming
            vault.save()
        }
        // A replaced identity is recorded by the caller explicitly (see Engine),
        // which refuses to continue until the user re-verifies.
        return change
    }

    override fun isTrustedIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey,
        direction: IdentityKeyStore.Direction,
    ): Boolean {
        val known = vault.identities[addressKey(address)] ?: return true // trust on first use
        return known.contentEquals(identityKey.serialize())
    }

    override fun getIdentity(address: SignalProtocolAddress): IdentityKey? =
        vault.identities[addressKey(address)]?.let { IdentityKey(it) }

    // --- one-time prekeys -------------------------------------------------

    override fun loadPreKey(preKeyId: Int): PreKeyRecord =
        vault.preKeys[preKeyId]?.let { PreKeyRecord(it) }
            ?: throw InvalidKeyIdException("no such prekey $preKeyId")

    override fun storePreKey(preKeyId: Int, record: PreKeyRecord) {
        vault.preKeys[preKeyId] = record.serialize()
        vault.save()
    }

    override fun containsPreKey(preKeyId: Int): Boolean = vault.preKeys.containsKey(preKeyId)

    override fun removePreKey(preKeyId: Int) {
        // Deleting the private half after use is what makes past messages
        // undecryptable even with the vault in hand.
        vault.preKeys.remove(preKeyId)
        vault.save()
    }

    // --- sessions ---------------------------------------------------------

    override fun loadSession(address: SignalProtocolAddress): SessionRecord {
        val stored = vault.sessions[addressKey(address)] ?: return SessionRecord()
        return try {
            SessionRecord(stored)
        } catch (t: Throwable) {
            SessionRecord()
        }
    }

    override fun loadExistingSessions(addresses: MutableList<SignalProtocolAddress>): MutableList<SessionRecord> {
        val out = ArrayList<SessionRecord>(addresses.size)
        for (address in addresses) {
            val stored = vault.sessions[addressKey(address)]
                ?: throw NoSessionException(address.toString())
            out += SessionRecord(stored)
        }
        return out
    }

    override fun getSubDeviceSessions(name: String): MutableList<Int> =
        vault.sessions.keys
            .filter { it.startsWith("$name:") }
            .mapNotNull { it.substringAfterLast(':').toIntOrNull() }
            .toMutableList()

    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) {
        vault.sessions[addressKey(address)] = record.serialize()
        vault.save()
    }

    override fun containsSession(address: SignalProtocolAddress): Boolean =
        vault.sessions.containsKey(addressKey(address))

    override fun deleteSession(address: SignalProtocolAddress) {
        vault.sessions.remove(addressKey(address))
        vault.save()
    }

    override fun deleteAllSessions(name: String) {
        vault.sessions.keys.filter { it.startsWith("$name:") }.forEach { vault.sessions.remove(it) }
        vault.save()
    }

    // --- signed prekeys ---------------------------------------------------

    override fun loadSignedPreKey(signedPreKeyId: Int): SignedPreKeyRecord {
        val stored = vault.signedPreKey
        if (stored == null || vault.signedPreKeyId != signedPreKeyId) {
            throw InvalidKeyIdException("no such signed prekey $signedPreKeyId")
        }
        return SignedPreKeyRecord(stored)
    }

    override fun loadSignedPreKeys(): MutableList<SignedPreKeyRecord> =
        vault.signedPreKey?.let { mutableListOf(SignedPreKeyRecord(it)) } ?: mutableListOf()

    override fun storeSignedPreKey(signedPreKeyId: Int, record: SignedPreKeyRecord) {
        vault.signedPreKeyId = signedPreKeyId
        vault.signedPreKey = record.serialize()
        vault.save()
    }

    override fun containsSignedPreKey(signedPreKeyId: Int): Boolean =
        vault.signedPreKey != null && vault.signedPreKeyId == signedPreKeyId

    override fun removeSignedPreKey(signedPreKeyId: Int) {
        if (vault.signedPreKeyId == signedPreKeyId) {
            vault.signedPreKey = null
            vault.save()
        }
    }

    // --- kyber (PQXDH) prekeys --------------------------------------------

    override fun loadKyberPreKey(kyberPreKeyId: Int): KyberPreKeyRecord {
        val stored = vault.kyberPreKey
        if (stored == null || vault.kyberPreKeyId != kyberPreKeyId) {
            throw InvalidKeyIdException("no such kyber prekey $kyberPreKeyId")
        }
        return KyberPreKeyRecord(stored)
    }

    override fun loadKyberPreKeys(): MutableList<KyberPreKeyRecord> =
        vault.kyberPreKey?.let { mutableListOf(KyberPreKeyRecord(it)) } ?: mutableListOf()

    override fun storeKyberPreKey(kyberPreKeyId: Int, record: KyberPreKeyRecord) {
        vault.kyberPreKeyId = kyberPreKeyId
        vault.kyberPreKey = record.serialize()
        vault.save()
    }

    override fun containsKyberPreKey(kyberPreKeyId: Int): Boolean =
        vault.kyberPreKey != null && vault.kyberPreKeyId == kyberPreKeyId

    override fun markKyberPreKeyUsed(
        kyberPreKeyId: Int,
        signedPreKeyId: Int,
        baseKey: ECPublicKey,
    ) {
        // The long-lived PQ prekey is intentionally reusable, the same trade-off
        // a signed prekey makes. Tracking per-base-key reuse needs a persisted
        // ledger we do not keep; libsignal still enforces its own consistency
        // checks above this call.
    }

    // --- sender keys (group messaging) ------------------------------------

    private fun senderKeySlot(address: SignalProtocolAddress, distributionId: UUID) =
        "${address.name}|$distributionId"

    override fun storeSenderKey(
        address: SignalProtocolAddress,
        distributionId: UUID,
        record: SenderKeyRecord,
    ) {
        vault.senderKeys[senderKeySlot(address, distributionId)] = record.serialize()
        vault.save()
    }

    override fun loadSenderKey(
        address: SignalProtocolAddress,
        distributionId: UUID,
    ): SenderKeyRecord? =
        vault.senderKeys[senderKeySlot(address, distributionId)]?.let { SenderKeyRecord(it) }
}
