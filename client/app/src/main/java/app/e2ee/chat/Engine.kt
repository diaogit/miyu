package app.e2ee.chat

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.sse.EventSource
import org.json.JSONArray
import org.json.JSONObject
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.groups.GroupCipher
import org.signal.libsignal.protocol.groups.GroupSessionBuilder
import org.signal.libsignal.protocol.message.SenderKeyDistributionMessage
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SignalMessage
import java.util.UUID

data class PeerRow(val peer: Peer, val preview: String, val lastTs: Long)

data class GroupRow(val group: Group, val preview: String, val lastTs: Long)

data class UiSnapshot(
    val registered: Boolean = false,
    val serverUrl: String = "",
    val deviceId: String? = null,
    val peers: List<PeerRow> = emptyList(),
    val groups: List<GroupRow> = emptyList(),
    val connected: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    /** Bumped on every refresh so per-message state changes reach the UI. */
    val revision: Long = 0,
    val profileName: String = "",
    val avatarPath: String? = null,
    /** QR payload for "my code"; null until the identity exists. */
    val invite: String? = null,
    val serviceEnabled: Boolean = true,
    val powerSaver: Boolean = false,
    val notifyContent: Boolean = false,
    val dndEnabled: Boolean = false,
    val dndFromMinute: Int = 23 * 60,
    val dndToMinute: Int = 8 * 60,
    val mutedConversations: Set<String> = emptySet(),
    val quietNow: Boolean = false,
)

/**
 * Orchestrates identity, sessions and the receive loop.
 *
 * All ratchet work happens under [lock]: libsignal session state is not
 * concurrent, and a lost update there corrupts the session permanently.
 */
class Engine(private val app: Application) {

    companion object {
        /** Serializes every vault / ratchet mutation in the process. */
        val lock = Any()

        const val MAX_GROUP_MEMBERS = 16

        private const val INITIAL_PREKEYS = 100
        private const val REPLENISH_COUNT = 20
    }

    private val sealing = Sealing()
    val vault = Vault(app, sealing).apply { load() }
    private val store = SignalStore(vault)
    private val client = RelayClient(vault.serverUrl)

    private val revision = java.util.concurrent.atomic.AtomicLong(0)

    /** messageId -> upload percentage, kept out of the vault (too chatty to seal). */
    private val _uploads = MutableStateFlow<Map<String, Int>>(emptyMap())
    val uploads: StateFlow<Map<String, Int>> = _uploads.asStateFlow()

    private fun setProgress(messageId: String, fraction: Float) {
        val percent = (fraction.coerceIn(0f, 1f) * 100).toInt()
        val current = _uploads.value
        if (current[messageId] == percent) return
        _uploads.value = current + (messageId to percent)
    }

    private fun clearProgress(messageId: String) {
        val current = _uploads.value
        if (current.containsKey(messageId)) _uploads.value = current - messageId
    }
    private val _state = MutableStateFlow(snapshot())
    val state: StateFlow<UiSnapshot> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val sendLock = Mutex()
    @Volatile private var running = false
    @Volatile private var connected = false
    private var stream: EventSource? = null
    private var lastError: String? = null

    // --- snapshots --------------------------------------------------------

    private fun snapshot(): UiSnapshot = synchronized(lock) {
        UiSnapshot(
            registered = vault.isRegistered,
            serverUrl = vault.serverUrl,
            deviceId = vault.deviceId,
            groups = vault.groups.values.map { group ->
                val last = vault.lastMessageWith(group.id)
                GroupRow(group, last?.body ?: "", last?.ts ?: 0L)
            }.sortedByDescending { it.lastTs },
            peers = vault.peers.values.map { peer ->
                val last = vault.lastMessageWith(peer.deviceId)
                PeerRow(peer, last?.body ?: "", last?.ts ?: 0L)
            }.sortedByDescending { it.lastTs },
            connected = connected,
            busy = false,
            error = lastError,
            revision = revision.get(),
            profileName = vault.profileName,
            avatarPath = vault.avatarPath,
            invite = inviteLocked(),
            serviceEnabled = vault.serviceEnabled,
            powerSaver = vault.powerSaver,
            notifyContent = vault.notifyContent,
            dndEnabled = vault.dndEnabled,
            dndFromMinute = vault.dndFromMinute,
            dndToMinute = vault.dndToMinute,
            mutedConversations = vault.mutes.filterValues {
                it == 0L || System.currentTimeMillis() < it
            }.keys,
            quietNow = inQuietHours(),
        )
    }

    /** Caller must hold [lock]. */
    private fun inviteLocked(): String? {
        val deviceId = vault.deviceId ?: return null
        val identity = vault.identityKeyPair ?: return null
        val publicKey = runCatching { IdentityKeyPair(identity).publicKey.serialize() }.getOrNull()
            ?: return null
        val name = vault.profileName.ifBlank { deviceId.take(8) }
        return Invite.build(deviceId, Keys.b64(publicKey), name)
    }

    private fun refresh() {
        // UiSnapshot only carries conversation-level data, so a message going
        // from "sending" to "sent" would compare equal and produce no emission.
        // Bumping the revision forces the collector (and the message list) to
        // re-read on every real change.
        revision.incrementAndGet()
        _state.value = snapshot()
    }

    fun clearError() {
        lastError = null
        refresh()
    }

    // --- identity ---------------------------------------------------------

    fun register(url: String, onDone: (Boolean) -> Unit = {}) {
        scope.launch {
            try {
                val base = RelayClient(url).normalizeBase()
                val candidate = RelayClient(base)
                if (!candidate.checkHealth()) {
                    throw RelayException(0, "unreachable", "连不上服务端：$base")
                }

                val identity = Keys.newIdentity()
                val registrationId = Keys.registrationId()
                val signed = Keys.newSignedPreKey(identity, 1)
                val kyber = Keys.newKyberPreKey(identity, 1)

                val preKeys = LinkedHashMap<Int, ByteArray>()
                for (id in 1..INITIAL_PREKEYS) preKeys[id] = Keys.newPreKey(id).serialize()

                val response = candidate.register(
                    identityKey = identity.publicKey.serialize(),
                    registrationId = registrationId,
                    signedPreKey = signed.serialize(),
                    kyberPreKey = kyber.serialize(),
                    preKeys = preKeys,
                )

                synchronized(lock) {
                    vault.serverUrl = base
                    vault.deviceId = response.getString("deviceId")
                    vault.authToken = response.getString("authToken")
                    vault.registrationId = registrationId
                    vault.identityKeyPair = identity.serialize()
                    vault.signedPreKeyId = signed.id
                    vault.signedPreKey = signed.serialize()
                    vault.kyberPreKeyId = kyber.id
                    vault.kyberPreKey = kyber.serialize()
                    vault.preKeys.clear()
                    vault.preKeys.putAll(preKeys)
                    vault.nextPreKeyId = INITIAL_PREKEYS + 1
                    vault.save()
                }
                client.baseUrl = base
                lastError = null
                refresh()
                start()
                onDone(true)
            } catch (t: Throwable) {
                lastError = t.message ?: t.toString()
                refresh()
                onDone(false)
            }
        }
    }

    /** Irreversibly destroys the identity. Everything we held becomes unreadable. */
    fun wipe(onDone: () -> Unit = {}) {
        scope.launch {
            running = false
            stream?.cancel()
            stream = null
            connected = false
            synchronized(lock) {
                vault.serverUrl = ""
                vault.deviceId = null
                vault.authToken = null
                vault.registrationId = 0
                vault.identityKeyPair = null
                vault.signedPreKey = null
                vault.kyberPreKey = null
                vault.preKeys.clear()
                vault.sessions.clear()
                vault.identities.clear()
                vault.peers.clear()
                vault.messages.clear()
                vault.seen.clear()
                vault.nextPreKeyId = 1
                vault.save()
            }
            lastError = null
            refresh()
            onDone()
        }
    }

    // --- peers ------------------------------------------------------------

    /**
     * Adds a contact by device id. The display name starts as an id prefix and
     * is replaced by the peer's own nickname as soon as their profile message
     * arrives (it is pushed when they add us or send the first message).
     */
    fun addPeer(rawId: String, onResult: (String?) -> Unit) {
        val id = rawId.trim()
        scope.launch {
            val error = try {
                if (id.length < 8) throw IllegalArgumentException("设备 ID 看起来不完整")
                val token = vault.authToken ?: throw IllegalStateException("还没有初始化身份")
                if (id == vault.deviceId) throw IllegalArgumentException("不能添加自己")
                val bundle = client.fetchBundle(token, id)
                synchronized(lock) {
                    val existing = vault.peers[id]
                    vault.peers[id] = Peer(
                        id,
                        existing?.name ?: id.take(8),
                        existing?.avatarPath,
                    )
                    vault.identities["$id:1"] = Keys.unb64(bundle.identityKey)
                    vault.save()
                }
                refresh()
                pushProfileTo(id)
                null
            } catch (t: Throwable) {
                when (t) {
                    is RelayException -> t.message
                    is java.net.UnknownHostException -> "解析不了服务端域名"
                    else -> t.message ?: t.toString()
                }
            }
            onResult(error)
        }
    }

    fun removePeer(peerId: String) {
        scope.launch {
            synchronized(lock) {
                vault.peers.remove(peerId)
                vault.sessions.remove("$peerId:1")
                vault.identities.remove("$peerId:1")
                vault.messages.removeAll { it.peerId == peerId }
                vault.save()
            }
            refresh()
        }
    }

    fun safetyNumber(peerId: String): String? = synchronized(lock) {
        val identityBytes = vault.identityKeyPair ?: return null
        val localId = vault.deviceId ?: return null
        val remoteBytes = vault.identities["$peerId:1"] ?: return null
        return try {
            val generator = NumericFingerprintGenerator(5200)
            val fingerprint = generator.createFor(
                2,
                localId.toByteArray(Charsets.UTF_8),
                IdentityKeyPair(identityBytes).publicKey,
                peerId.toByteArray(Charsets.UTF_8),
                IdentityKey(remoteBytes),
            )
            fingerprint.displayableFingerprint.displayText
        } catch (t: Throwable) {
            null
        }
    }

    fun messagesFor(peerId: String): List<ChatMessage> = synchronized(lock) {
        vault.messagesWith(peerId)
    }

    // --- profile ----------------------------------------------------------

    fun setName(name: String) {
        synchronized(lock) {
            vault.profileName = name.trim().take(32)
            vault.save()
        }
        refresh()
        scope.launch { pushProfileToAll() }
    }

    /** Stores a square, downscaled JPEG; the original never leaves the picker. */
    fun setAvatar(uri: Uri, onResult: (String?) -> Unit = {}) {
        scope.launch {
            val failure = try {
                val bitmap = decodeAvatar(uri) ?: error("无法读取所选图片")
                val dir = File(app.filesDir, "profile").apply { mkdirs() }
                val target = File(dir, "avatar.jpg")
                target.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it) }
                bitmap.recycle()
                synchronized(lock) {
                    vault.avatarPath = target.absolutePath
                    vault.save()
                }
                refresh()
                pushProfileToAll()
                null
            } catch (t: Throwable) {
                t.message ?: t.toString()
            }
            onResult(failure)
        }
    }

    fun clearAvatar() {
        synchronized(lock) {
            vault.avatarPath?.let { runCatching { File(it).delete() } }
            vault.avatarPath = null
            vault.save()
        }
        refresh()
        scope.launch { pushProfileToAll() }
    }

    private fun openStream(uri: Uri): java.io.InputStream? = runCatching {
        if (uri.scheme == "file") {
            java.io.FileInputStream(File(uri.path ?: return@runCatching null))
        } else {
            app.contentResolver.openInputStream(uri)
        }
    }.getOrNull()

    private fun decodeAvatar(uri: Uri, maxPx: Int = 512): android.graphics.Bitmap? {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / sample > maxPx * 2 || bounds.outHeight / sample > maxPx * 2) sample *= 2
        val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = openStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, options) }
            ?: return null

        val side = minOf(decoded.width, decoded.height)
        val square = android.graphics.Bitmap.createBitmap(
            decoded,
            (decoded.width - side) / 2,
            (decoded.height - side) / 2,
            side,
            side,
        )
        val scaled = android.graphics.Bitmap.createScaledBitmap(square, maxPx, maxPx, true)
        if (square !== decoded) square.recycle()
        if (scaled !== decoded) decoded.recycle()
        return scaled
    }

    // --- invites ----------------------------------------------------------

    /**
     * Adds a peer straight from a scanned QR. The identity key comes over an
     * out-of-band channel, so it is stored immediately: from then on libsignal
     * refuses a session whose bundle carries a different key.
     */
    fun addPeerFromInvite(raw: String, onResult: (String?) -> Unit = {}) {
        scope.launch {
            val payload = Invite.parse(raw)
            if (payload == null) {
                onResult("这不是本应用的邀请二维码")
                return@launch
            }
            if (payload.deviceId == vault.deviceId) {
                onResult("这是你自己的二维码")
                return@launch
            }
            val future = Keys.unb64(payload.identityKey)
            val pinned = synchronized(lock) { vault.identities["${payload.deviceId}:1"] }
            if (pinned != null && !pinned.contentEquals(future)) {
                // Overwriting a pinned key would silently undo the only defence
                // we have against a swapped key, so refuse and let the user
                // decide by removing the contact first.
                onResult("该设备的身份密钥与已保存的不一致（对方重装过 App，或有人在替换公钥）。长按联系人可删除后重新添加。")
                return@launch
            }
            val failure = try {
                synchronized(lock) {
                    val existing = vault.peers[payload.deviceId]
                    vault.peers[payload.deviceId] = Peer(
                        payload.deviceId,
                        payload.name.ifBlank { existing?.name ?: payload.deviceId.take(8) },
                        existing?.avatarPath,
                    )
                    vault.identities["${payload.deviceId}:1"] = future
                    vault.save()
                }
                null
            } catch (t: Throwable) {
                t.message ?: t.toString()
            }
            lastError = failure
            refresh()
            if (failure == null) pushProfileTo(payload.deviceId)
            onResult(failure)
        }
    }

    // --- profile sharing --------------------------------------------------

    /**
     * Sends our nickname and avatar to every contact, as a `profile` message on
     * the normal ratchet. The avatar travels as an encrypted attachment with a
     * one-time key, so the relay learns nothing about it.
     */
    private suspend fun pushProfileToAll() {
        val token = vault.authToken ?: return
        val payload = runCatching { profilePayload(token) }.getOrNull() ?: return
        val peers = synchronized(lock) { vault.peers.keys.toList() }
        for (peerId in peers) sendProfileEnvelope(peerId, payload, token)
        synchronized(lock) {
            vault.profileSentTo.clear()
            vault.profileSentTo.addAll(peers)
            vault.save()
        }
        refresh()
    }

    private suspend fun pushProfileTo(peerId: String) {
        val token = vault.authToken ?: return
        if (synchronized(lock) { vault.profileSentTo.contains(peerId) }) return
        val payload = runCatching { profilePayload(token) }.getOrNull() ?: return
        if (sendProfileEnvelope(peerId, payload, token)) {
            synchronized(lock) {
                vault.profileSentTo += peerId
                vault.save()
            }
        }
    }

    private suspend fun sendProfileEnvelope(
        peerId: String,
        payload: JSONObject,
        token: String,
    ): Boolean = try {
        val envelope = synchronized(lock) {
            val address = SignalProtocolAddress(peerId, 1)
            if (!store.containsSession(address)) {
                val bundle = client.fetchBundle(token, peerId)
                SessionBuilder(store, address).process(Keys.bundleFrom(bundle))
            }
            val ciphertext = SessionCipher(store, address)
                .encrypt(payload.toString().toByteArray(Charsets.UTF_8))
            Keys.pad(ciphertext.type, ciphertext.serialize())
        }
        client.sendMessage(token, peerId, envelope, UUID.randomUUID().toString())
        true
    } catch (t: Throwable) {
        // Best effort: the next message to this peer carries the profile again.
        false
    }

    /** Builds the profile payload, uploading the avatar once if there is one. */
    private suspend fun profilePayload(token: String): JSONObject {
        val json = JSONObject()
            .put("v", 1)
            .put("t", "profile")
            .put("n", synchronized(lock) { vault.profileName }.ifBlank { vault.deviceId?.take(8) ?: "" })

        val path = synchronized(lock) { vault.avatarPath } ?: return json
        val source = File(path)
        if (!source.exists()) return json

        val key = FileCrypto.newKey()
        val iv = FileCrypto.newIv()
        val dir = FileCrypto.dir(app)
        val temp = File(dir, "profile-${UUID.randomUUID()}.ct")
        try {
            val size = FileCrypto.encrypt(source, temp, key, iv)
            FileCrypto.padToBlock(temp)
            val blobId = client.uploadBlob(token, temp)
            json.put("blob", blobId)
                .put("key", Keys.b64(key))
                .put("iv", Keys.b64(iv))
                .put("size", size)
        } finally {
            temp.delete()
        }
        return json
    }

    private suspend fun fetchProfileAvatar(peerId: String, payload: Payload) {
        val blobId = payload.blobId ?: return
        val key = payload.key ?: return
        val iv = payload.iv ?: return
        val token = vault.authToken ?: return

        val dir = File(app.filesDir, "avatars").apply { mkdirs() }
        val cipherFile = File(dir, "$peerId.ct")
        val target = File(dir, "$peerId.jpg")
        try {
            client.downloadBlob(token, blobId, cipherFile)
            FileCrypto.decrypt(cipherFile, target, key, iv, payload.size)
            cipherFile.delete()
            synchronized(lock) {
                vault.peers[peerId]?.let { peer ->
                    vault.peers[peerId] = peer.copy(avatarPath = target.absolutePath)
                }
                vault.save()
            }
        } catch (t: Throwable) {
            cipherFile.delete()
            target.delete()
        }
        refresh()
    }

    // --- groups -----------------------------------------------------------

    /**
     * Telegram-shaped group on top of Signal sender keys: one key per member per
     * group, distributed over the existing 1:1 ratchets, every message fanned out
     * to each member's mailbox. The relay only ever sees fixed-size envelopes
     * addressed to individual devices.
     *
     * Roster changes bump an epoch; every member rotates their sender key for the
     * new epoch, so a removed member cannot read anything sent afterwards while
     * older messages stay decryptable.
     */
    fun createGroup(
        name: String,
        memberIds: List<String>,
        onResult: (error: String?, groupId: String?) -> Unit = { _, _ -> },
    ) {
        val title = name.trim().take(40).ifBlank { "群聊" }
        val me = vault.deviceId
        if (me == null) {
            onResult("还没有初始化身份", null)
            return
        }
        val others = memberIds.filter { it != me }.distinct()
        if (others.isEmpty()) {
            onResult("至少选择一位联系人", null)
            return
        }
        if (others.size > MAX_GROUP_MEMBERS - 1) {
            onResult("群成员上限 $MAX_GROUP_MEMBERS 人", null)
            return
        }

        scope.launch {
            val groupId = Keys.randomId(16)
            val group = Group(
                id = groupId,
                name = title,
                members = others,
                createdAt = System.currentTimeMillis(),
                epoch = 1,
                ownEpoch = -1,
                owner = me,
            )
            synchronized(lock) {
                vault.groups[groupId] = group
                vault.save()
            }
            refresh()

            val token = vault.authToken
            val failure = if (token == null) {
                "没有身份"
            } else {
                runCatching { broadcastRoster(group, token) }.exceptionOrNull()?.message
            }
            lastError = failure
            refresh()
            onResult(failure, if (failure == null) groupId else null)
        }
    }

    fun groupFor(groupId: String): Group? = synchronized(lock) { vault.groups[groupId] }

    private fun mutateGroup(
        groupId: String,
        onResult: (String?) -> Unit,
        transform: (Group) -> Group?,
    ) {
        scope.launch {
            val updated = synchronized(lock) {
                val group = vault.groups[groupId]
                if (group == null) {
                    null
                } else {
                    transform(group)?.also {
                        vault.groups[groupId] = it
                        vault.save()
                    }
                }
            }
            if (updated == null) {
                onResult("群不存在")
                return@launch
            }
            refresh()
            val token = vault.authToken
            val failure = if (token == null) {
                "没有身份"
            } else {
                runCatching { broadcastRoster(updated, token) }.exceptionOrNull()?.message
            }
            lastError = failure
            refresh()
            onResult(failure)
        }
    }

    fun addGroupMember(groupId: String, deviceId: String, onResult: (String?) -> Unit = {}) {
        mutateGroup(groupId, onResult) { group ->
            when {
                deviceId == vault.deviceId || group.members.contains(deviceId) -> null
                group.members.size + 1 >= MAX_GROUP_MEMBERS -> null
                else -> group.copy(members = group.members + deviceId, epoch = group.epoch + 1)
            }
        }
    }

    fun removeGroupMember(groupId: String, deviceId: String, onResult: (String?) -> Unit = {}) {
        mutateGroup(groupId, onResult) { group ->
            if (!group.members.contains(deviceId)) null
            else group.copy(members = group.members - deviceId, epoch = group.epoch + 1)
        }
    }

    fun renameGroup(groupId: String, name: String, onResult: (String?) -> Unit = {}) {
        val title = name.trim().take(40)
        if (title.isEmpty()) {
            onResult("群名称不能为空")
            return
        }
        mutateGroup(groupId, onResult) { it.copy(name = title) }
    }

    /** Only the owner may change the picture; the blob is E2EE like any other. */
    fun setGroupAvatar(groupId: String, uri: Uri, onResult: (String?) -> Unit = {}) {
        scope.launch {
            val me = vault.deviceId
            val group = synchronized(lock) { vault.groups[groupId] }
            if (me == null || group == null) {
                onResult("群不存在")
                return@launch
            }
            if (group.owner != me) {
                onResult("只有群主可以修改群头像")
                return@launch
            }
            val token = vault.authToken ?: run {
                onResult("没有身份")
                return@launch
            }

            val failure = runCatching {
                val bitmap = decodeAvatar(uri) ?: error("无法读取所选图片")
                val dir = File(app.filesDir, "groups").apply { mkdirs() }
                val local = File(dir, "$groupId.jpg")
                local.outputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 86, it)
                }
                bitmap.recycle()

                val key = FileCrypto.newKey()
                val iv = FileCrypto.newIv()
                val temp = File(FileCrypto.dir(app), "group-$groupId.ct")
                val size = FileCrypto.encrypt(local, temp, key, iv)
                FileCrypto.padToBlock(temp)
                val blobId = try {
                    client.uploadBlob(token, temp)
                } finally {
                    temp.delete()
                }

                val updated = synchronized(lock) {
                    val current = vault.groups[groupId] ?: return@runCatching
                    current.copy(
                        avatarPath = local.absolutePath,
                        avatarBlob = blobId,
                        avatarKey = Keys.b64(key),
                        avatarIv = Keys.b64(iv),
                        avatarSize = size,
                    ).also {
                        vault.groups[groupId] = it
                        vault.save()
                    }
                }
                broadcastRoster(updated, token)
            }.exceptionOrNull()?.message

            lastError = failure
            refresh()
            onResult(failure)
        }
    }

    fun leaveGroup(groupId: String, onResult: (String?) -> Unit = {}) {
        scope.launch {
            val me = vault.deviceId
            val updated = synchronized(lock) {
                val group = vault.groups[groupId] ?: return@launch onResult("群不存在")
                val remaining = group.members - me.orEmpty()
                val nextOwner = if (group.owner == me) remaining.firstOrNull() ?: me else group.owner
                group.copy(
                    members = remaining,
                    epoch = group.epoch + 1,
                    ownEpoch = -1,
                    owner = nextOwner ?: me,
                ).also {
                    vault.groups[groupId] = it
                    vault.save()
                }
            }
            runCatching {
                val token = vault.authToken ?: return@runCatching
                broadcastRoster(updated, token)
            }
            synchronized(lock) {
                vault.groups.remove(groupId)
                vault.messages.removeAll { it.peerId == groupId }
                vault.groupSendIds.remove(groupId)
                vault.save()
            }
            refresh()
            onResult(null)
        }
    }

    /** Rotates our sender key for the current epoch and returns its distribution message. */
    private fun rotateOwnSenderKey(group: Group): SenderKeyDistributionMessage? {
        val me = vault.deviceId ?: return null
        val uuid = UUID.randomUUID()
        vault.groupSendIds[group.id] = uuid.toString()
        val skdm = GroupSessionBuilder(store).create(SignalProtocolAddress(me, 1), uuid)
        vault.groups[group.id] = group.copy(ownEpoch = group.epoch)
        vault.save()
        return skdm
    }

    private fun ensureOwnSenderKey(group: Group): SenderKeyDistributionMessage? {
        val current = vault.groups[group.id] ?: return null
        if (current.ownEpoch >= current.epoch) return null
        return rotateOwnSenderKey(current)
    }

    private suspend fun broadcastRoster(group: Group, token: String) {
        val me = vault.deviceId ?: return
        val skdm = synchronized(lock) { ensureOwnSenderKey(group) }
        val current = synchronized(lock) { vault.groups[group.id] } ?: group
        val payload = JSONObject()
            .put("v", 1)
            .put("t", "group")
            .put("g", current.id)
            .put("n", current.name)
            .put("e", current.epoch)
            .put("o", current.owner ?: me)
            .put("m", JSONArray().apply {
                put(me)
                current.members.forEach { put(it) }
            })
        if (skdm != null) payload.put("s", Keys.b64(skdm.serialize()))
        if (current.avatarBlob != null) {
            payload.put("av", current.avatarBlob)
                .put("ak", current.avatarKey)
                .put("ai", current.avatarIv)
                .put("as", current.avatarSize)
        }

        for (target in current.members.filter { it != me }) {
            sendPayloadTo(target, payload, UUID.randomUUID().toString(), token)
        }
    }

    /** Applies a roster/epoch/avatar update from another member. */
    private fun applyGroupControl(from: String, payload: Payload) {
        val groupId = payload.groupId ?: return
        val incomingMembers = payload.members.filter { it != vault.deviceId }
        val existing = vault.groups[groupId]
        val incomingEpoch = payload.epoch
        val newerEpoch = existing == null || incomingEpoch > existing.epoch

        val group = Group(
            id = groupId,
            // Only the first invitation names the group.
            name = existing?.name ?: payload.text.ifBlank { "群聊" },
            members = when {
                existing != null && !newerEpoch -> existing.members
                incomingMembers.isEmpty() -> existing?.members ?: listOf(from)
                else -> incomingMembers
            },
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
            epoch = if (newerEpoch) maxOf(incomingEpoch, existing?.epoch ?: 1) else existing!!.epoch,
            ownEpoch = existing?.ownEpoch ?: -1,
            owner = payload.owner ?: existing?.owner ?: from,
            avatarBlob = if (payload.avatarBlob != null) payload.avatarBlob else existing?.avatarBlob,
            avatarKey = payload.avatarKey ?: existing?.avatarKey,
            avatarIv = payload.avatarIv ?: existing?.avatarIv,
            avatarSize = if (payload.avatarSize > 0) payload.avatarSize else existing?.avatarSize ?: 0L,
            avatarPath = existing?.avatarPath,
        )
        vault.groups[groupId] = group

        payload.senderKey?.let { key ->
            runCatching {
                GroupSessionBuilder(store).process(
                    SignalProtocolAddress(from, 1),
                    SenderKeyDistributionMessage(key),
                )
            }
        }
        vault.save()

        val avatarChanged = payload.avatarBlob != null && payload.avatarBlob != existing?.avatarBlob
        if (avatarChanged) {
            scope.launch { fetchGroupAvatar(groupId, payload) }
        }

        // A newer epoch means our own key must be replaced as well, otherwise a
        // member who just left could keep reading what we send.
        if (newerEpoch) {
            scope.launch {
                val token = vault.authToken ?: return@launch
                val fresh = synchronized(lock) { ensureOwnSenderKey(vault.groups[groupId] ?: return@launch) }
                if (fresh != null) {
                    val updated = synchronized(lock) { vault.groups[groupId] } ?: return@launch
                    val me = vault.deviceId ?: return@launch
                    val body = JSONObject()
                        .put("v", 1)
                        .put("t", "group")
                        .put("g", updated.id)
                        .put("n", updated.name)
                        .put("e", updated.epoch)
                        .put("o", updated.owner ?: me)
                        .put("m", JSONArray().apply {
                            put(me)
                            updated.members.forEach { put(it) }
                        })
                        .put("s", Keys.b64(fresh.serialize()))
                    for (target in updated.members.filter { it != me }) {
                        sendPayloadTo(target, body, UUID.randomUUID().toString(), token)
                    }
                    refresh()
                }
            }
        }
    }

    private suspend fun fetchGroupAvatar(groupId: String, payload: Payload) {
        val blobId = payload.avatarBlob ?: return
        val key = payload.avatarKey?.let(Keys::unb64) ?: return
        val iv = payload.avatarIv?.let(Keys::unb64) ?: return
        val token = vault.authToken ?: return
        val dir = File(app.filesDir, "groups").apply { mkdirs() }
        val cipherFile = File(dir, "$groupId.ct")
        val target = File(dir, "$groupId.jpg")
        try {
            client.downloadBlob(token, blobId, cipherFile)
            FileCrypto.decrypt(cipherFile, target, key, iv, payload.avatarSize)
            cipherFile.delete()
            synchronized(lock) {
                vault.groups[groupId]?.let { group ->
                    vault.groups[groupId] = group.copy(avatarPath = target.absolutePath)
                }
                vault.save()
            }
        } catch (t: Throwable) {
            cipherFile.delete()
            target.delete()
        }
        refresh()
    }

    fun sendToGroup(groupId: String, text: String, onResult: (String?) -> Unit = {}) {
        val body = text.trim()
        if (body.isEmpty()) return
        scope.launch {
            sendLock.withLock {
                val messageId = UUID.randomUUID().toString()
                val token = vault.authToken ?: run {
                    onResult("没有身份")
                    return@withLock
                }
                val group = synchronized(lock) { vault.groups[groupId] } ?: run {
                    onResult("群不存在")
                    return@withLock
                }
                synchronized(lock) {
                    vault.messages += ChatMessage(
                        id = messageId,
                        peerId = groupId,
                        outgoing = true,
                        body = body,
                        ts = System.currentTimeMillis(),
                        state = "sending",
                        senderId = vault.deviceId,
                    )
                    vault.save()
                }
                refresh()

                val failure = try {
                    val inner = payload(body)
                    sendGroupCiphertext(group, inner, messageId, token)
                    synchronized(lock) {
                        updateMessage(messageId) { it.copy(state = "sent") }
                        vault.save()
                    }
                    null
                } catch (t: Throwable) {
                    synchronized(lock) {
                        updateMessage(messageId) { it.copy(state = "failed") }
                        vault.save()
                    }
                    t.message ?: t.toString()
                }
                lastError = failure
                refresh()
                onResult(failure)
            }
        }
    }

    /** Encrypts once with our sender key, then delivers the same blob to every member. */
    private suspend fun sendGroupCiphertext(
        group: Group,
        inner: JSONObject,
        messageId: String,
        token: String,
    ) {
        val cipherBytes = synchronized(lock) {
            val me = vault.deviceId ?: error("没有身份")
            val uuid = vault.groupSendIds[group.id]?.let { UUID.fromString(it) }
                ?: error("群密钥还没建立")
            GroupCipher(store, SignalProtocolAddress(me, 1))
                .encrypt(uuid, inner.toString().toByteArray(Charsets.UTF_8))
                .serialize()
        }
        val envelope = JSONObject()
            .put("v", 1)
            .put("t", "gmsg")
            .put("g", group.id)
            .put("d", Keys.b64(cipherBytes))
        for (member in group.members) {
            sendPayloadTo(member, envelope, "$messageId-${member.take(4)}", token)
        }
    }

    private suspend fun sendPayloadTo(
        peerId: String,
        payload: JSONObject,
        idempotencyKey: String,
        token: String,
    ): Boolean = try {
        val envelope = synchronized(lock) {
            val address = SignalProtocolAddress(peerId, 1)
            if (!store.containsSession(address)) {
                val bundle = client.fetchBundle(token, peerId)
                SessionBuilder(store, address).process(Keys.bundleFrom(bundle))
            }
            val ciphertext = SessionCipher(store, address)
                .encrypt(payload.toString().toByteArray(Charsets.UTF_8))
            Keys.pad(ciphertext.type, ciphertext.serialize())
        }
        client.sendMessage(token, peerId, envelope, idempotencyKey)
        true
    } catch (t: Throwable) {
        false
    }



    // --- notification preferences -----------------------------------------

    fun setServiceEnabled(enabled: Boolean) {
        synchronized(lock) {
            vault.serviceEnabled = enabled
            vault.save()
        }
        refresh()
    }

    fun setPowerSaver(enabled: Boolean) {
        synchronized(lock) {
            vault.powerSaver = enabled
            vault.save()
        }
        refresh()
    }

    fun setNotifyContent(enabled: Boolean) {
        synchronized(lock) {
            vault.notifyContent = enabled
            vault.save()
        }
        refresh()
    }

    fun setDnd(enabled: Boolean, fromMinute: Int? = null, toMinute: Int? = null) {
        synchronized(lock) {
            vault.dndEnabled = enabled
            if (fromMinute != null) vault.dndFromMinute = fromMinute.coerceIn(0, 1439)
            if (toMinute != null) vault.dndToMinute = toMinute.coerceIn(0, 1439)
            vault.save()
        }
        refresh()
    }

    /** [untilMillis] 0 means "until I unmute it". */
    fun muteConversation(conversationId: String, untilMillis: Long) {
        synchronized(lock) {
            vault.mutes[conversationId] = untilMillis
            vault.save()
        }
        refresh()
    }

    fun unmuteConversation(conversationId: String) {
        synchronized(lock) {
            vault.mutes.remove(conversationId)
            vault.save()
        }
        refresh()
    }

    fun muteUntil(conversationId: String): Long? = synchronized(lock) { vault.mutes[conversationId] }

    fun inQuietHours(): Boolean {
        val enabled: Boolean
        val from: Int
        val to: Int
        synchronized(lock) {
            enabled = vault.dndEnabled
            from = vault.dndFromMinute
            to = vault.dndToMinute
        }
        if (!enabled) return false
        val cal = java.util.Calendar.getInstance()
        val now = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)
        return if (from <= to) now in from until to else (now >= from || now < to)
    }

    /** Single place that decides whether a message may interrupt the user. */
    fun shouldNotify(conversationId: String): Boolean {
        if (appVisible) return false
        if (inQuietHours()) return false
        val until = synchronized(lock) { vault.mutes[conversationId] }
        if (until != null && (until == 0L || System.currentTimeMillis() < until)) return false
        return true
    }

    private fun maybeNotify(conversationId: String, senderId: String?, body: String) {
        if (!shouldNotify(conversationId)) return
        val group = synchronized(lock) { vault.groups[conversationId] }
        val peer = synchronized(lock) { vault.peers[conversationId] }
        val senderName = senderId?.let { id ->
            synchronized(lock) { vault.peers[id]?.name } ?: id.take(8)
        }
        val title = group?.name ?: peer?.name ?: conversationId.take(8)
        val subtitle = if (group != null && senderName != null) senderName else ""
        val showContent = synchronized(lock) { vault.notifyContent }
        Notifications.notifyMessage(
            app,
            conversationId,
            title,
            subtitle,
            showContent,
            body,
        )
    }

    // --- sending ----------------------------------------------------------

    fun send(peerId: String, text: String, onResult: (String?) -> Unit = {}) {
        val body = text.trim()
        if (body.isEmpty()) return
        scope.launch {
            sendLock.withLock {
                val messageId = UUID.randomUUID().toString()
                synchronized(lock) {
                    vault.messages += ChatMessage(messageId, peerId, true, body, System.currentTimeMillis(), "sending")
                    vault.save()
                }
                refresh()

                val error = try {
                    val envelope = synchronized(lock) {
                        val address = SignalProtocolAddress(peerId, 1)
                        if (!store.containsSession(address)) {
                            val token = vault.authToken ?: error("没有身份")
                            val bundle = client.fetchBundle(token, peerId)
                            SessionBuilder(store, address).process(Keys.bundleFrom(bundle))
                        }
                        val cipher = SessionCipher(store, address)
                        val ciphertext = cipher.encrypt(payload(body).toString().toByteArray(Charsets.UTF_8))
                        Keys.pad(ciphertext.type, ciphertext.serialize())
                    }
                    val token = vault.authToken ?: error("没有身份")
                    client.sendMessage(token, peerId, envelope, messageId)
                    synchronized(lock) {
                        replaceMessage(messageId) { it.copy(state = "sent") }
                        vault.save()
                    }
                    // A new contact has no idea what we look like yet.
                    pushProfileTo(peerId)
                    null
                } catch (t: Throwable) {
                    synchronized(lock) {
                        replaceMessage(messageId) { it.copy(state = "failed") }
                        vault.save()
                    }
                    t.message ?: t.toString()
                }
                lastError = error
                refresh()
                onResult(error)
            }
        }
    }

    private fun payload(body: String): JSONObject = JSONObject()
        .put("v", 1)
        .put("t", "text")
        .put("b", body)

    private fun replaceMessage(id: String, transform: (ChatMessage) -> ChatMessage) {
        val index = vault.messages.indexOfLast { it.id == id }
        if (index >= 0) vault.messages[index] = transform(vault.messages[index])
    }

    private fun updateMessage(id: String, transform: (ChatMessage) -> ChatMessage) =
        replaceMessage(id, transform)

    // --- attachments ------------------------------------------------------

    private fun displayName(uri: Uri): String? = runCatching {
        // file:// URIs (our own cache copies, e.g. from a share) have no provider.
        if (uri.scheme == "file") {
            val segment = uri.lastPathSegment?.substringAfterLast('/')
            if (!segment.isNullOrBlank()) return segment
        }
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                cursor.getString(0)
            }
    }.getOrNull()?.takeIf { it.isNotBlank() }?.let { name ->
        // Keep it a display name only: the file is stored under the blob id, so
        // nothing from the peer can influence a path.
        name.substringAfterLast('/').take(80)
    }

    /**
     * Encrypt, pad, upload, then send a normal ratchet message that carries the
     * blob id and the one-time AES key. The relay sees a random blob and an
     * opaque envelope; it can match neither to a file name nor a size.
     */
    /**
     * Sends a file. Images are re-encoded by default (a 20 MB photo becomes a few
     * hundred KB, which is the entire reason photo sharing felt slow), a small
     * thumbnail goes first so the bubble fills in immediately, and the upload
     * reports byte-level progress.
     */
    /**
     * Sends a file. Images are re-encoded by default, a small thumbnail goes
     * first so the bubble fills in immediately, and the upload reports progress.
     */
    fun sendFile(
        peerId: String,
        uri: Uri,
        originalQuality: Boolean = false,
        onResult: (String?) -> Unit = {},
    ) {
        scope.launch {
            sendLock.withLock {
                val messageId = UUID.randomUUID().toString()
                val token = vault.authToken
                if (token == null) {
                    onResult("没有身份")
                    return@withLock
                }
                var failure: String? = null
                try {
                    val prepared = prepareAndUpload(messageId, uri, originalQuality, token) { name, mime, size, path ->
                        synchronized(lock) {
                            vault.messages += ChatMessage(
                                id = messageId,
                                peerId = peerId,
                                outgoing = true,
                                body = name,
                                ts = System.currentTimeMillis(),
                                state = "sending",
                                kind = "file",
                                fileName = name,
                                mime = mime,
                                size = size,
                                localPath = path,
                            )
                            vault.save()
                        }
                        refresh()
                    }
                    val envelope = synchronized(lock) {
                        val address = SignalProtocolAddress(peerId, 1)
                        if (!store.containsSession(address)) {
                            val bundle = client.fetchBundle(token, peerId)
                            SessionBuilder(store, address).process(Keys.bundleFrom(bundle))
                        }
                        val ciphertext = SessionCipher(store, address).encrypt(
                            payloadFile(
                                prepared.main.id,
                                prepared.main.key,
                                prepared.main.iv,
                                prepared.name,
                                prepared.mime,
                                prepared.size,
                                prepared.thumb,
                            ).toString().toByteArray(Charsets.UTF_8),
                        )
                        Keys.pad(ciphertext.type, ciphertext.serialize())
                    }
                    client.sendMessage(token, peerId, envelope, messageId)
                    synchronized(lock) {
                        updateMessage(messageId) { it.copy(blobId = prepared.main.id, state = "sent") }
                        vault.save()
                    }
                    pushProfileTo(peerId)
                } catch (t: Throwable) {
                    failure = t.message ?: t.toString()
                    synchronized(lock) {
                        updateMessage(messageId) { it.copy(state = "failed") }
                        vault.save()
                    }
                } finally {
                    clearProgress(messageId)
                }
                lastError = failure
                refresh()
                onResult(failure)
            }
        }
    }

    /** Same pipeline as [sendFile], but the ciphertext is fanned out to the group. */
    fun sendFileToGroup(
        groupId: String,
        uri: Uri,
        originalQuality: Boolean = false,
        onResult: (String?) -> Unit = {},
    ) {
        scope.launch {
            sendLock.withLock {
                val messageId = UUID.randomUUID().toString()
                val token = vault.authToken
                val group = synchronized(lock) { vault.groups[groupId] }
                if (token == null || group == null) {
                    onResult(if (token == null) "没有身份" else "群不存在")
                    return@withLock
                }
                var failure: String? = null
                try {
                    val prepared = prepareAndUpload(messageId, uri, originalQuality, token) { name, mime, size, path ->
                        synchronized(lock) {
                            vault.messages += ChatMessage(
                                id = messageId,
                                peerId = groupId,
                                outgoing = true,
                                body = name,
                                ts = System.currentTimeMillis(),
                                state = "sending",
                                senderId = vault.deviceId,
                                kind = "file",
                                fileName = name,
                                mime = mime,
                                size = size,
                                localPath = path,
                            )
                            vault.save()
                        }
                        refresh()
                    }
                    val inner = payloadFile(
                        prepared.main.id,
                        prepared.main.key,
                        prepared.main.iv,
                        prepared.name,
                        prepared.mime,
                        prepared.size,
                        prepared.thumb,
                    )
                    sendGroupCiphertext(group, inner, messageId, token)
                    synchronized(lock) {
                        updateMessage(messageId) { it.copy(blobId = prepared.main.id, state = "sent") }
                        vault.save()
                    }
                } catch (t: Throwable) {
                    failure = t.message ?: t.toString()
                    synchronized(lock) {
                        updateMessage(messageId) { it.copy(state = "failed") }
                        vault.save()
                    }
                } finally {
                    clearProgress(messageId)
                }
                lastError = failure
                refresh()
                onResult(failure)
            }
        }
    }

    /**
     * Materialises the picked file (re-encoding images), hands it to
     * [onLocalReady] so the bubble appears, then uploads thumbnail and body.
     */
    private suspend fun prepareAndUpload(
        messageId: String,
        uri: Uri,
        originalQuality: Boolean,
        token: String,
        onLocalReady: (name: String, mime: String, size: Long, path: String) -> Unit,
    ): PreparedUpload {
        val dir = FileCrypto.dir(app)
        var name = displayName(uri) ?: "attachment"
        var mime = app.contentResolver.getType(uri) ?: "application/octet-stream"
        val source = File(dir, "out-$messageId.src")
        var thumbFile: File? = null

        try {
            val originalSize = sizeOf(uri)
            val attempted = !originalQuality &&
                mime.startsWith("image/") &&
                mime != "image/gif" &&
                encodeImage(uri, source, maxEdge = 2048, quality = 82)

            // Re-encoding a flat PNG screenshot can make it bigger; keep the smaller.
            val keepEncoded = attempted && (originalSize <= 0L || source.length() < originalSize)

            if (keepEncoded) {
                mime = "image/jpeg"
                name = name.substringBeforeLast('.', name) + ".jpg"
            } else {
                if (attempted) source.delete()
                if (!copyToFile(uri, source)) error("无法读取所选文件")
            }

            val size = source.length()
            if (size <= 0L) error("文件是空的")
            if (size > FileCrypto.MAX_BYTES) {
                error("文件超过 ${FileCrypto.MAX_BYTES / 1024 / 1024} MB")
            }

            if (mime.startsWith("image/")) {
                val candidate = File(dir, "out-$messageId.thumb.jpg")
                if (writeThumbnail(source, candidate)) thumbFile = candidate
            }

            onLocalReady(name, mime, size, source.absolutePath)

            val thumb = thumbFile?.let { file ->
                val thumbKey = FileCrypto.newKey()
                val thumbIv = FileCrypto.newIv()
                val thumbCipher = File(dir, "out-$messageId.tct")
                try {
                    val thumbSize = FileCrypto.encrypt(file, thumbCipher, thumbKey, thumbIv)
                    FileCrypto.padToBlock(thumbCipher)
                    BlobInfo(client.uploadBlob(token, thumbCipher), thumbKey, thumbIv, thumbSize)
                } finally {
                    thumbCipher.delete()
                    file.delete()
                }
            }

            val key = FileCrypto.newKey()
            val iv = FileCrypto.newIv()
            val cipherFile = File(dir, "out-$messageId.ct")
            val main = try {
                FileCrypto.encrypt(source, cipherFile, key, iv)
                FileCrypto.padToBlock(cipherFile)
                val blobId = client.uploadBlob(token, cipherFile) { fraction ->
                    setProgress(messageId, fraction)
                }
                BlobInfo(blobId, key, iv, size)
            } finally {
                cipherFile.delete()
            }

            return PreparedUpload(name, mime, size, source.absolutePath, main, thumb)
        } catch (t: Throwable) {
            thumbFile?.delete()
            throw t
        }
    }

    private data class PreparedUpload(
        val name: String,
        val mime: String,
        val size: Long,
        val localPath: String,
        val main: BlobInfo,
        val thumb: BlobInfo?,
    )

    private data class BlobInfo(
        val id: String,
        val key: ByteArray,
        val iv: ByteArray,
        val size: Long,
    )

    private fun payloadFile(
        blobId: String,
        key: ByteArray,
        iv: ByteArray,
        name: String,
        mime: String,
        size: Long,
        thumb: BlobInfo? = null,
    ): JSONObject {
        val json = JSONObject()
            .put("v", 1)
            .put("t", "file")
            .put("blob", blobId)
            .put("key", Keys.b64(key))
            .put("iv", Keys.b64(iv))
            .put("name", name)
            .put("mime", mime)
            .put("size", size)
        if (thumb != null) {
            json.put("thumbBlob", thumb.id)
                .put("thumbKey", Keys.b64(thumb.key))
                .put("thumbIv", Keys.b64(thumb.iv))
                .put("thumbSize", thumb.size)
        }
        return json
    }

    /** Declared size of the picked document, or -1 when the provider hides it. */
    private fun sizeOf(uri: Uri): Long = runCatching {
        app.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else -1L
        } ?: -1L
    }.getOrDefault(-1L)

    private fun copyToFile(uri: Uri, target: File): Boolean = runCatching {
        app.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
        } != null
    }.getOrDefault(false)

    /** Re-encodes an image so only a fraction of the bytes hit the network. */
    private fun encodeImage(uri: Uri, target: File, maxEdge: Int, quality: Int): Boolean =
        runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching false

            var sample = 1
            while (bounds.outWidth / sample > maxEdge || bounds.outHeight / sample > maxEdge) sample *= 2

            val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = openStream(uri)?.use {
                android.graphics.BitmapFactory.decodeStream(it, null, options)
            } ?: return@runCatching false

            val longest = maxOf(bitmap.width, bitmap.height)
            val scaled = if (longest > maxEdge) {
                val ratio = maxEdge.toFloat() / longest
                android.graphics.Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * ratio).toInt().coerceAtLeast(1),
                    (bitmap.height * ratio).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                bitmap
            }
            target.outputStream().use { scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, it) }
            if (scaled !== bitmap) bitmap.recycle()
            scaled.recycle()
            true
        }.getOrDefault(false)

    private fun writeThumbnail(source: File, target: File, maxEdge: Int = 320, quality: Int = 70): Boolean =
        runCatching {
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(source.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching false

            var sample = 1
            while (bounds.outWidth / sample > maxEdge * 2 || bounds.outHeight / sample > maxEdge * 2) sample *= 2
            val bitmap = android.graphics.BitmapFactory.decodeFile(
                source.absolutePath,
                android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
            ) ?: return@runCatching false

            val longest = maxOf(bitmap.width, bitmap.height)
            val scaled = if (longest > maxEdge) {
                val ratio = maxEdge.toFloat() / longest
                android.graphics.Bitmap.createScaledBitmap(
                    bitmap,
                    (bitmap.width * ratio).toInt().coerceAtLeast(1),
                    (bitmap.height * ratio).toInt().coerceAtLeast(1),
                    true,
                )
            } else {
                bitmap
            }
            target.outputStream().use { scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, quality, it) }
            if (scaled !== bitmap) bitmap.recycle()
            scaled.recycle()
            true
        }.getOrDefault(false)

    /**
     * Downloads one attachment. If the sender provided a thumbnail it is fetched
     * first so the bubble shows something while the full file is still moving.
     */
    private suspend fun fetchAttachment(messageId: String, payload: Payload? = null) {
        val message = synchronized(lock) { vault.messages.firstOrNull { it.id == messageId } } ?: return
        if (message.localPath != null) return
        val blobId = message.blobId ?: return
        val key = message.pendingKey?.let(Keys::unb64) ?: return
        val iv = message.pendingIv?.let(Keys::unb64) ?: return
        val token = vault.authToken ?: return

        val dir = FileCrypto.dir(app)

        val thumbBlob = payload?.thumbBlobId
        val thumbKey = payload?.thumbKey
        val thumbIv = payload?.thumbIv
        if (message.thumbPath == null && thumbBlob != null && thumbKey != null && thumbIv != null) {
            val thumbCipher = File(dir, "$messageId.tct")
            val thumbTarget = File(dir, "$messageId.thumb.jpg")
            try {
                client.downloadBlob(token, thumbBlob, thumbCipher)
                FileCrypto.decrypt(thumbCipher, thumbTarget, thumbKey, thumbIv, payload.thumbSize)
                thumbCipher.delete()
                synchronized(lock) {
                    updateMessage(messageId) { it.copy(thumbPath = thumbTarget.absolutePath) }
                    vault.save()
                }
                refresh()
            } catch (t: Throwable) {
                thumbCipher.delete()
                thumbTarget.delete()
            }
        }

        val extension = message.fileName?.substringAfterLast('.', "")?.take(8)?.ifEmpty { null }
        val cipherFile = File(dir, "$blobId.ct")
        val plainFile = File(dir, if (extension != null) "$blobId.$extension" else blobId)

        try {
            client.downloadBlob(token, blobId, cipherFile)
            FileCrypto.decrypt(cipherFile, plainFile, key, iv, message.size)
            cipherFile.delete()
            synchronized(lock) {
                updateMessage(messageId) {
                    it.copy(localPath = plainFile.absolutePath, pendingKey = null, pendingIv = null)
                }
                vault.save()
            }
        } catch (t: Throwable) {
            cipherFile.delete()
            plainFile.delete()
            lastError = "附件下载失败: ${t.message}"
        }
        refresh()
    }

    /** Resumes attachments that arrived while the device was offline. */
    private suspend fun retryPendingAttachments() {
        val pending = synchronized(lock) {
            vault.messages.filter { it.kind == "file" && it.localPath == null && it.blobId != null }
                .map { it.id }
        }
        for (id in pending) fetchAttachment(id)
    }

    // --- receiving --------------------------------------------------------

    /** True while an Activity is visible; notifications are only posted when false. */
    @Volatile
    var appVisible: Boolean = false

    fun start() {
        if (!vault.isRegistered || running) return
        running = true
        scope.launch { streamLoop() }
        scope.launch { retryPendingAttachments() }
    }

    fun stop() {
        running = false
        connected = false
        stream?.cancel()
        stream = null
        refresh()
    }

    /**
     * Holds one SSE connection with exponential backoff.
     *
     * Deliberately no polling loop: while the stream is up the server pushes
     * everything, and on connect it flushes whatever queued up while we were
     * away. A poll only happens as a fallback when the stream cannot be
     * established, which keeps the radio quiet on a healthy network.
     */
    private suspend fun streamLoop() {
        var backoffMs = 3_000L
        var failures = 0

        while (running) {
            val token = vault.authToken
            if (token == null) {
                delay(2_000)
                continue
            }
            val closed = kotlinx.coroutines.CompletableDeferred<Boolean>()
            var established = false
            try {
                stream = client.openStream(
                    token,
                    onEvent = { incoming -> handleIncoming(incoming) },
                    onClosed = {
                        connected = false
                        closed.complete(established)
                        refresh()
                    },
                )
                connected = true
                established = true
                failures = 0
                backoffMs = 3_000L
                refresh()
                val wasEstablished = closed.await()
                if (wasEstablished) {
                    // The stream was healthy and dropped: check what we may have
                    // missed before reconnecting, then reconnect immediately.
                    pollOnce()
                    backoffMs = 3_000L
                }
            } catch (t: Throwable) {
                connected = false
                refresh()
            }

            if (!running) break
            failures += 1
            if (failures >= 2) pollOnce()
            val jitter = (Math.random() * 1000).toLong()
            delay(backoffMs + jitter)
            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        }
    }

    /** One-shot drain, used by the backoff path and the power-saver worker. */
    fun pollNow() {
        runCatching { pollOnce() }
    }

    private fun pollOnce() {
        val token = vault.authToken ?: return
        try {
            client.pending(token).forEach { handleIncoming(it) }
        } catch (t: Throwable) {
            // Polling is the safety net; a failure here is not worth surfacing.
        }
    }

    private fun handleIncoming(incoming: RelayClient.Incoming) {
        scope.launch {
            var acked = false
            var pendingDownload: Pair<String, Payload>? = null
            var pendingProfile: Pair<String, Payload>? = null
            var pendingNotify: Pair<String, String>? = null
            try {
                synchronized(lock) {
                    if (!vault.seen.contains(incoming.id)) {
                        val (type, ciphertext) = Keys.unpad(Keys.unb64(incoming.envelope))
                        val address = SignalProtocolAddress(incoming.from, 1)
                        val cipher = SessionCipher(store, address)
                        val plaintext = if (type == Keys.TYPE_PREKEY) {
                            cipher.decrypt(PreKeySignalMessage(ciphertext))
                        } else {
                            cipher.decrypt(SignalMessage(ciphertext))
                        }

                        if (vault.peers[incoming.from] == null) {
                            vault.peers[incoming.from] = Peer(incoming.from, incoming.from.take(8))
                        }
                        val payload = parsePayload(String(plaintext, Charsets.UTF_8))

                        // A group invitation/roster update: no bubble, just state.
                        if (payload?.kind == "gmsg") {
                            val groupId = payload.groupId
                            val bytes = payload.body
                            if (groupId != null && bytes != null) {
                                val known = vault.groups[groupId]
                                val inner = runCatching {
                                    GroupCipher(store, SignalProtocolAddress(incoming.from, 1))
                                        .decrypt(bytes)
                                }.getOrNull()?.let { parsePayload(String(it, Charsets.UTF_8)) }

                                when {
                                    // Ignore anyone who is not (or no longer) in the roster.
                                    known != null && !known.members.contains(incoming.from) &&
                                        known.owner != incoming.from -> {
                                        lastError = "忽略了被移出群聊的成员发来的消息"
                                    }
                                    inner == null -> {
                                        lastError = "群消息解密失败（缺少 ${incoming.from.take(8)} 的群密钥）"
                                    }
                                    else -> {
                                        val message = ChatMessage(
                                            id = incoming.id,
                                            peerId = groupId,
                                            outgoing = false,
                                            body = inner.text,
                                            ts = System.currentTimeMillis(),
                                            state = "received",
                                            senderId = incoming.from,
                                            kind = inner.kind,
                                            fileName = inner.fileName,
                                            mime = inner.mime,
                                            size = inner.size,
                                            blobId = inner.blobId,
                                            pendingKey = inner.key?.let(Keys::b64),
                                            pendingIv = inner.iv?.let(Keys::b64),
                                        )
                                        vault.messages += message
                                        pendingNotify = groupId to inner.text
                                        if (inner.kind == "file") pendingDownload = incoming.id to inner
                                        vault.rememberSeen(incoming.id)
                                        vault.save()
                                    }
                                }
                            }
                            acked = true
                        } else if (payload?.kind == "group") {
                            applyGroupControl(incoming.from, payload)
                            acked = true
                        } else if (payload?.kind == "profile") {
                            val existing = vault.peers[incoming.from]
                            val name = payload.text.ifBlank { existing?.name ?: incoming.from.take(8) }
                            vault.peers[incoming.from] =
                                (existing ?: Peer(incoming.from, name)).copy(name = name)
                            if (payload.blobId != null) pendingProfile = incoming.from to payload
                        } else if (payload != null) {
                            pendingNotify = incoming.from to (payload.text ?: "")
                            vault.messages += ChatMessage(
                                id = incoming.id,
                                peerId = incoming.from,
                                outgoing = false,
                                body = payload.text,
                                ts = System.currentTimeMillis(),
                                state = "received",
                                kind = payload.kind,
                                fileName = payload.fileName,
                                mime = payload.mime,
                                size = payload.size,
                                blobId = payload.blobId,
                                pendingKey = payload.key?.let(Keys::b64),
                                pendingIv = payload.iv?.let(Keys::b64),
                            )
                            if (payload.kind == "file") pendingDownload = incoming.id to payload
                        }
                        vault.rememberSeen(incoming.id)
                        vault.save()
                    }
                    acked = true
                }
            } catch (t: Throwable) {
                // A message we cannot decrypt (unknown prekey, corrupt envelope)
                // is dropped and acked: keeping it would only stall the queue.
                synchronized(lock) {
                    vault.rememberSeen(incoming.id)
                    vault.save()
                }
                lastError = "无法解密来自 ${incoming.from.take(8)} 的消息: ${t.message}"
            }

            if (acked) {
                try {
                    vault.authToken?.let { client.ack(it, incoming.id) }
                } catch (t: Throwable) {
                    // Ack will be retried by the next delivery.
                }
            }
            refresh()
            // Download after acking: the relay is no longer responsible for the
            // message, and a failed download must not keep the queue stalled.
            pendingDownload?.let { (id, payload) -> fetchAttachment(id, payload) }
            pendingProfile?.let { (peerId, profile) -> fetchProfileAvatar(peerId, profile) }
            pendingNotify?.let { (conversationId, body) ->
                maybeNotify(conversationId, incoming.from, body)
            }
        }
    }

    private data class Payload(
        val kind: String,
        val text: String,
        val blobId: String? = null,
        val key: ByteArray? = null,
        val iv: ByteArray? = null,
        val fileName: String? = null,
        val mime: String? = null,
        val size: Long = 0L,
        val groupId: String? = null,
        val epoch: Int = 0,
        val owner: String? = null,
        val avatarBlob: String? = null,
        val avatarKey: String? = null,
        val avatarIv: String? = null,
        val avatarSize: Long = 0L,
        val members: List<String> = emptyList(),
        val senderKey: ByteArray? = null,
        val body: ByteArray? = null,
        val thumbBlobId: String? = null,
        val thumbKey: ByteArray? = null,
        val thumbIv: ByteArray? = null,
        val thumbSize: Long = 0L,
    )

    private fun parsePayload(raw: String): Payload? = try {
        val obj = JSONObject(raw)
        when (obj.optString("t")) {
            "text" -> Payload("text", obj.optString("b")).takeIf { it.text.isNotEmpty() }
            "group" -> Payload(
                kind = "group",
                text = obj.optString("n").take(40),
                groupId = obj.optString("g").ifEmpty { null },
                epoch = obj.optInt("e", 1),
                owner = obj.optString("o").ifEmpty { null },
                avatarBlob = obj.optString("av").ifEmpty { null },
                avatarKey = obj.optString("ak").ifEmpty { null },
                avatarIv = obj.optString("ai").ifEmpty { null },
                avatarSize = obj.optLong("as", 0L),
                members = obj.optJSONArray("m")?.let { arr ->
                    (0 until arr.length()).map { arr.getString(it) }
                } ?: emptyList(),
                senderKey = obj.optString("s").ifEmpty { null }?.let(Keys::unb64),
            )
            "gmsg" -> Payload(
                kind = "gmsg",
                text = "",
                groupId = obj.optString("g").ifEmpty { null },
                body = obj.optString("d").ifEmpty { null }?.let(Keys::unb64),
            )
            "profile" -> Payload(
                kind = "profile",
                text = obj.optString("n").take(32),
                blobId = obj.optString("blob").ifEmpty { null },
                key = obj.optString("key").ifEmpty { null }?.let(Keys::unb64),
                iv = obj.optString("iv").ifEmpty { null }?.let(Keys::unb64),
                size = obj.optLong("size", 0L),
            )
            "file" -> Payload(
                kind = "file",
                thumbBlobId = obj.optString("thumbBlob").ifEmpty { null },
                thumbKey = obj.optString("thumbKey").ifEmpty { null }?.let(Keys::unb64),
                thumbIv = obj.optString("thumbIv").ifEmpty { null }?.let(Keys::unb64),
                thumbSize = obj.optLong("thumbSize", 0L),
                text = obj.optString("name").ifEmpty { "附件" },
                blobId = obj.optString("blob").ifEmpty { null },
                key = obj.optString("key").ifEmpty { null }?.let(Keys::unb64),
                iv = obj.optString("iv").ifEmpty { null }?.let(Keys::unb64),
                fileName = obj.optString("name").ifEmpty { "attachment" },
                mime = obj.optString("mime").ifEmpty { "application/octet-stream" },
                size = obj.optLong("size", 0L),
            )
            else -> null
        }
    } catch (t: Throwable) {
        null
    }

    // --- maintenance ------------------------------------------------------

    /** Tops the one-time prekey pool back up; cheap enough to call on start. */
    fun replenishPreKeys() {
        if (!vault.isRegistered) return
        scope.launch {
            try {
                val token = vault.authToken ?: return@launch
                val fresh = LinkedHashMap<Int, ByteArray>()
                synchronized(lock) {
                    for (i in 0 until REPLENISH_COUNT) {
                        val id = vault.nextPreKeyId++
                        val record = Keys.newPreKey(id)
                        vault.preKeys[id] = record.serialize()
                        fresh[id] = record.serialize()
                    }
                    vault.save()
                }
                val result = client.putPreKeys(token, fresh)
                if (result.optBoolean("needsReplenish", false)) {
                    // Server still low: one more batch on the next start.
                }
                refresh()
            } catch (t: Throwable) {
                lastError = t.message
                refresh()
            }
        }
    }
}
