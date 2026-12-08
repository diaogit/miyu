package app.e2ee.chat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64

/** A 1:1 chat partner. */
data class Peer(
    val deviceId: String,
    val name: String,
    /** Decrypted copy of the avatar the peer sent us, if any. */
    val avatarPath: String? = null,
)

/**
 * `state`: "sending" | "sent" | "received" | "failed"
 * `kind`:  "text" | "file"
 *
 * File messages carry the attachment metadata. `pendingKey`/`pendingIv` are the
 * one-time AES key handed over inside the E2EE envelope; they are wiped as soon
 * as the blob has been downloaded and decrypted, so a stolen vault cannot
 * decrypt attachments that were already fetched.
 */
data class ChatMessage(
    val id: String,
    val peerId: String,
    val outgoing: Boolean,
    val body: String,
    val ts: Long,
    val state: String,
    /** Set for group messages so the bubble can show who wrote it. */
    val senderId: String? = null,
    val kind: String = "text",
    val fileName: String? = null,
    val mime: String? = null,
    val size: Long = 0L,
    val localPath: String? = null,
    /** Small preview received before the full image finished downloading. */
    val thumbPath: String? = null,
    val blobId: String? = null,
    val pendingKey: String? = null,
    val pendingIv: String? = null,
)

/**
 * A group chat. Membership is fixed at creation in this version; every member
 * holds the same roster (excluding themselves).
 */
data class Group(
    val id: String,
    val name: String,
    val members: List<String>,
    val createdAt: Long,
    /** Bumped by whoever changes the roster. */
    val epoch: Int = 1,
    /** Epoch our current sender key was created for; -1 means none yet. */
    val ownEpoch: Int = -1,
    /** Device id of the owner; only the owner may change the group picture. */
    val owner: String? = null,
    val avatarBlob: String? = null,
    val avatarKey: String? = null,
    val avatarIv: String? = null,
    val avatarSize: Long = 0L,
    val avatarPath: String? = null,
)

/**
 * The whole client state, held in memory and persisted as one AES-GCM sealed
 * JSON file. Small enough that rewriting it on every mutation is cheaper than
 * maintaining a database, and it keeps every secret in a single boundary.
 *
 * Not thread safe on its own: the engine serializes access.
 */
class Vault(context: Context, private val sealing: Sealing) {

    private val file = File(context.filesDir, "vault.bin")

    var serverUrl: String = ""
    var deviceId: String? = null
    var authToken: String? = null
    var registrationId: Int = 0

    /** IdentityKeyPair.serialize(), 69 bytes. */
    var identityKeyPair: ByteArray? = null

    var signedPreKeyId: Int = 0
    /** SignedPreKeyRecord.serialize() */
    var signedPreKey: ByteArray? = null

    var kyberPreKeyId: Int = 0
    /** KyberPreKeyRecord.serialize() */
    var kyberPreKey: ByteArray? = null

    /** prekey id -> PreKeyRecord.serialize(); removed as soon as it is used. */
    val preKeys = LinkedHashMap<Int, ByteArray>()

    /** Monotonic id source for one-time prekeys. */
    var nextPreKeyId: Int = 1

    /** Local profile. Shared with contacts as an E2EE profile message. */
    var profileName: String = ""
    var avatarPath: String? = null

    /** Notification preferences. All local: the relay never learns about them. */
    var serviceEnabled: Boolean = true
    var powerSaver: Boolean = false
    var notifyContent: Boolean = false
    var dndEnabled: Boolean = false
    /** Minutes since midnight; from can be later than to (overnight window). */
    var dndFromMinute: Int = 23 * 60
    var dndToMinute: Int = 8 * 60
    /** conversationId -> mute-until epoch millis (0 = forever). */
    val mutes = HashMap<String, Long>()

    /** Peers that already hold our current profile; cleared whenever it changes. */
    val profileSentTo = LinkedHashSet<String>()

    /** "peerDeviceId:1" -> SessionRecord.serialize() */
    val sessions = HashMap<String, ByteArray>()

    /** peerDeviceId -> IdentityKey.serialize() */
    val identities = HashMap<String, ByteArray>()

    val peers = LinkedHashMap<String, Peer>()
    val groups = LinkedHashMap<String, Group>()

    /** "<senderDeviceId>|<distributionId>" -> SenderKeyRecord.serialize() */
    val senderKeys = HashMap<String, ByteArray>()

    /** groupId -> our own distribution id (UUID) for that group's sender key. */
    val groupSendIds = HashMap<String, String>()
    val messages = ArrayList<ChatMessage>()
    /** Relay message ids already processed, so a redelivery is a no-op. */
    val seen = LinkedHashSet<String>()

    val isRegistered: Boolean
        get() = deviceId != null && authToken != null && identityKeyPair != null

    fun load() {
        val raw = try {
            sealing.read(file)
        } catch (t: Throwable) {
            // A failed unseal means the keystore key is gone (app data was
            // restored to another device, or the key was invalidated). Starting
            // over is the only correct option: the identity is unrecoverable.
            android.util.Log.e("E2eeVault", "unseal failed, discarding state", t)
            file.delete()
            null
        } ?: return

        val root = JSONObject(String(raw, Charsets.UTF_8))
        serverUrl = root.optString("serverUrl", "")
        deviceId = root.optString("deviceId").ifEmpty { null }
        authToken = root.optString("authToken").ifEmpty { null }
        registrationId = root.optInt("registrationId", 0)
        identityKeyPair = root.optString("identityKeyPair").ifEmpty { null }?.let(::decode)
        signedPreKeyId = root.optInt("signedPreKeyId", 0)
        signedPreKey = root.optString("signedPreKey").ifEmpty { null }?.let(::decode)
        kyberPreKeyId = root.optInt("kyberPreKeyId", 0)
        kyberPreKey = root.optString("kyberPreKey").ifEmpty { null }?.let(::decode)
        nextPreKeyId = root.optInt("nextPreKeyId", 1)
        serviceEnabled = root.optBoolean("serviceEnabled", true)
        powerSaver = root.optBoolean("powerSaver", false)
        notifyContent = root.optBoolean("notifyContent", false)
        dndEnabled = root.optBoolean("dndEnabled", false)
        dndFromMinute = root.optInt("dndFromMinute", 23 * 60)
        dndToMinute = root.optInt("dndToMinute", 8 * 60)
        root.optJSONObject("mutes")?.let { obj ->
            for (key in obj.keys()) mutes[key] = obj.getLong(key)
        }
        profileName = root.optString("profileName", "")
        avatarPath = root.optString("avatarPath").ifEmpty { null }
        root.optJSONArray("profileSentTo")?.let { arr ->
            for (i in 0 until arr.length()) profileSentTo += arr.getString(i)
        }

        root.optJSONObject("preKeys")?.let { obj ->
            for (key in obj.keys()) preKeys[key.toInt()] = decode(obj.getString(key))
        }
        root.optJSONObject("sessions")?.let { obj ->
            for (key in obj.keys()) sessions[key] = decode(obj.getString(key))
        }
        root.optJSONObject("identities")?.let { obj ->
            for (key in obj.keys()) identities[key] = decode(obj.getString(key))
        }
        root.optJSONArray("peers")?.let { arr ->
            for (i in 0 until arr.length()) {
                val peer = arr.getJSONObject(i)
                val id = peer.getString("deviceId")
                peers[id] = Peer(
                    id,
                    peer.optString("name", id.take(8)),
                    peer.optString("avatarPath").ifEmpty { null },
                )
            }
        }
        root.optJSONArray("groups")?.let { arr ->
            for (i in 0 until arr.length()) {
                val g = arr.getJSONObject(i)
                val id = g.getString("id")
                groups[id] = Group(
                    id = id,
                    name = g.optString("name", "群聊"),
                    members = (0 until g.optJSONArray("members").length()).map {
                        g.getJSONArray("members").getString(it)
                    },
                    createdAt = g.optLong("createdAt", 0L),
                    epoch = g.optInt("epoch", 1),
                    ownEpoch = g.optInt("ownEpoch", -1),
                    owner = g.optString("owner").ifEmpty { null },
                    avatarBlob = g.optString("avatarBlob").ifEmpty { null },
                    avatarKey = g.optString("avatarKey").ifEmpty { null },
                    avatarIv = g.optString("avatarIv").ifEmpty { null },
                    avatarSize = g.optLong("avatarSize", 0L),
                    avatarPath = g.optString("avatarPath").ifEmpty { null },
                )
            }
        }
        root.optJSONObject("senderKeys")?.let { obj ->
            for (key in obj.keys()) senderKeys[key] = decode(obj.getString(key))
        }
        root.optJSONObject("groupSendIds")?.let { obj ->
            for (key in obj.keys()) groupSendIds[key] = obj.getString(key)
        }

        root.optJSONArray("messages")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                messages += ChatMessage(
                    id = m.getString("id"),
                    peerId = m.getString("peerId"),
                    outgoing = m.getBoolean("outgoing"),
                    body = m.getString("body"),
                    ts = m.getLong("ts"),
                    state = m.optString("state", "sent"),
                    senderId = m.optString("senderId").ifEmpty { null },
                    kind = m.optString("kind", "text"),
                    fileName = m.optString("fileName").ifEmpty { null },
                    mime = m.optString("mime").ifEmpty { null },
                    size = m.optLong("size", 0L),
                    localPath = m.optString("localPath").ifEmpty { null },
                    thumbPath = m.optString("thumbPath").ifEmpty { null },
                    blobId = m.optString("blobId").ifEmpty { null },
                    pendingKey = m.optString("pendingKey").ifEmpty { null },
                    pendingIv = m.optString("pendingIv").ifEmpty { null },
                )
            }
        }
        root.optJSONArray("seen")?.let { arr ->
            for (i in 0 until arr.length()) seen += arr.getString(i)
        }
    }

    fun save() {
        val root = JSONObject()
        root.put("serverUrl", serverUrl)
        root.put("deviceId", deviceId ?: "")
        root.put("authToken", authToken ?: "")
        root.put("registrationId", registrationId)
        root.put("identityKeyPair", identityKeyPair?.let(::encode) ?: "")
        root.put("signedPreKeyId", signedPreKeyId)
        root.put("signedPreKey", signedPreKey?.let(::encode) ?: "")
        root.put("kyberPreKeyId", kyberPreKeyId)
        root.put("kyberPreKey", kyberPreKey?.let(::encode) ?: "")
        root.put("nextPreKeyId", nextPreKeyId)
        root.put("serviceEnabled", serviceEnabled)
        root.put("powerSaver", powerSaver)
        root.put("notifyContent", notifyContent)
        root.put("dndEnabled", dndEnabled)
        root.put("dndFromMinute", dndFromMinute)
        root.put("dndToMinute", dndToMinute)
        root.put("mutes", JSONObject().apply { for ((k, v) in mutes) put(k, v) })
        root.put("profileName", profileName)
        root.put("avatarPath", avatarPath ?: "")
        root.put("profileSentTo", JSONArray().apply { for (id in profileSentTo) put(id) })

        root.put("preKeys", JSONObject().apply {
            for ((id, bytes) in preKeys) put(id.toString(), encode(bytes))
        })
        root.put("sessions", JSONObject().apply {
            for ((key, bytes) in sessions) put(key, encode(bytes))
        })
        root.put("identities", JSONObject().apply {
            for ((key, bytes) in identities) put(key, encode(bytes))
        })
        root.put("peers", JSONArray().apply {
            for (peer in peers.values) put(JSONObject().apply {
                put("deviceId", peer.deviceId)
                put("name", peer.name)
                put("avatarPath", peer.avatarPath ?: "")
            })
        })
        root.put("groups", JSONArray().apply {
            for (g in groups.values) put(JSONObject().apply {
                put("id", g.id)
                put("name", g.name)
                put("members", JSONArray().apply { for (m in g.members) put(m) })
                put("createdAt", g.createdAt)
                put("epoch", g.epoch)
                put("ownEpoch", g.ownEpoch)
                put("owner", g.owner ?: "")
                put("avatarBlob", g.avatarBlob ?: "")
                put("avatarKey", g.avatarKey ?: "")
                put("avatarIv", g.avatarIv ?: "")
                put("avatarSize", g.avatarSize)
                put("avatarPath", g.avatarPath ?: "")
            })
        })
        root.put("senderKeys", JSONObject().apply {
            for ((key, bytes) in senderKeys) put(key, encode(bytes))
        })
        root.put("groupSendIds", JSONObject().apply {
            for ((key, value) in groupSendIds) put(key, value)
        })

        root.put("messages", JSONArray().apply {
            for (m in messages.takeLast(MAX_MESSAGES)) put(JSONObject().apply {
                put("id", m.id)
                put("peerId", m.peerId)
                put("outgoing", m.outgoing)
                put("body", m.body)
                put("ts", m.ts)
                put("state", m.state)
                put("senderId", m.senderId ?: "")
                put("kind", m.kind)
                put("fileName", m.fileName ?: "")
                put("mime", m.mime ?: "")
                put("size", m.size)
                put("localPath", m.localPath ?: "")
                put("thumbPath", m.thumbPath ?: "")
                put("blobId", m.blobId ?: "")
                put("pendingKey", m.pendingKey ?: "")
                put("pendingIv", m.pendingIv ?: "")
            })
        })
        root.put("seen", JSONArray().apply {
            for (id in seen) put(id)
        })

        try {
            sealing.write(file, root.toString().toByteArray(Charsets.UTF_8))
        } catch (t: Throwable) {
            android.util.Log.e("E2eeVault", "seal failed", t)
            throw t
        }
    }

    fun rememberSeen(id: String) {
        seen += id
        while (seen.size > MAX_SEEN) {
            val oldest = seen.first()
            seen.remove(oldest)
        }
    }

    fun messagesWith(peerId: String): List<ChatMessage> =
        messages.filter { it.peerId == peerId }.sortedBy { it.ts }

    fun lastMessageWith(peerId: String): ChatMessage? =
        messages.lastOrNull { it.peerId == peerId }

    companion object {
        private const val MAX_MESSAGES = 2000
        private const val MAX_SEEN = 4000

        fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
        fun decode(text: String): ByteArray = Base64.getDecoder().decode(text)
    }
}
