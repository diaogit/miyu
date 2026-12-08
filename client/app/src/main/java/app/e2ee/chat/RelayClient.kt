package app.e2ee.chat

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class RelayException(val status: Int, val code: String, message: String) : Exception(message)

/**
 * Thin HTTP client for the relay. Nothing here touches key material: it moves
 * opaque base64 blobs and public keys, and it never logs a body.
 */
class RelayClient(@Volatile var baseUrl: String) {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val streaming: OkHttpClient = http.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    // Attachments are up to 64 MiB; a slow NAS uplink needs more than 30 s.
    private val bulk: OkHttpClient = http.newBuilder()
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(10, TimeUnit.MINUTES)
        .callTimeout(15, TimeUnit.MINUTES)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private val OCTET_STREAM = "application/octet-stream".toMediaType()

    data class BundleJson(
        val registrationId: Int,
        val identityKey: String,
        val signedPreKeyId: Int,
        val signedPreKeyPublic: String,
        val signedPreKeySignature: String,
        val kyberPreKeyId: Int,
        val kyberPreKeyPublic: String,
        val kyberPreKeySignature: String,
        val oneTimePreKeyId: Int?,
        val oneTimePreKey: String?,
    )

    data class Incoming(val id: String, val from: String, val envelope: String, val createdAt: Long)

    fun normalizeBase(): String {
        var url = baseUrl.trim().trimEnd('/')
        if (url.isEmpty()) throw RelayException(0, "no_server", "服务端地址为空")
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "https://$url"
        return url
    }

    private fun request(path: String, token: String? = null, method: String = "GET", body: JSONObject? = null): Request {
        val builder = Request.Builder().url(normalizeBase() + path)
        if (token != null) builder.header("Authorization", "Bearer $token")
        val payload = body?.toString()?.toByteArray(Charsets.UTF_8)
        when (method) {
            "GET" -> builder.get()
            "POST" -> builder.post(if (payload != null) payload.toRequestBody(jsonType) else ByteArray(0).toRequestBody(jsonType))
            "PUT" -> builder.put(if (payload != null) payload.toRequestBody(jsonType) else ByteArray(0).toRequestBody(jsonType))
            "DELETE" -> builder.delete()
            else -> error("unsupported method $method")
        }
        return builder.build()
    }

    private fun execute(request: Request): JSONObject {
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw parseError(response.code, text)
            return if (text.isEmpty()) JSONObject() else JSONObject(text)
        }
    }

    private fun parseError(status: Int, text: String): RelayException {
        val code = try {
            JSONObject(text).optJSONObject("error")?.optString("code")
        } catch (t: Throwable) {
            null
        }
        val message = when (code) {
            "rate_limited" -> "请求过于频繁，稍后再试"
            "unknown_recipient" -> "对方设备 ID 不存在"
            "unknown_device" -> "对方设备 ID 不存在"
            "unauthorized" -> "凭据失效，需要重新初始化"
            "invalid_envelope_size" -> "客户端封包尺寸与服务端不一致"
            null -> "服务端返回 $status"
            else -> "$code ($status)"
        }
        return RelayException(status, code ?: "http_$status", message)
    }

    fun checkHealth(): Boolean = try {
        http.newCall(Request.Builder().url(normalizeBase() + "/healthz").get().build()).execute().use { it.isSuccessful }
    } catch (t: Throwable) {
        false
    }

    fun register(identityKey: ByteArray, registrationId: Int, signedPreKey: ByteArray, kyberPreKey: ByteArray, preKeys: Map<Int, ByteArray>): JSONObject {
        val spk = org.signal.libsignal.protocol.state.SignedPreKeyRecord(signedPreKey)
        val kyber = org.signal.libsignal.protocol.state.KyberPreKeyRecord(kyberPreKey)

        val body = JSONObject()
            .put("registrationId", registrationId)
            .put("identityKey", Keys.b64(identityKey))
            .put(
                "signedPreKey",
                JSONObject()
                    .put("id", spk.id)
                    .put("publicKey", Keys.b64(spk.keyPair.publicKey.serialize()))
                    .put("signature", Keys.b64(spk.signature)),
            )
            .put(
                "kyberPreKey",
                JSONObject()
                    .put("id", kyber.id)
                    .put("publicKey", Keys.b64(kyber.keyPair.publicKey.serialize()))
                    .put("signature", Keys.b64(kyber.signature)),
            )
            .put(
                "oneTimePreKeys",
                JSONArray().apply {
                    for ((id, record) in preKeys) {
                        val preKey = org.signal.libsignal.protocol.state.PreKeyRecord(record)
                        put(
                            JSONObject()
                                .put("id", id)
                                .put("publicKey", Keys.b64(preKey.keyPair.publicKey.serialize())),
                        )
                    }
                },
            )
        return execute(request("/v1/devices", method = "POST", body = body))
    }

    fun putPreKeys(token: String, preKeys: Map<Int, ByteArray>): JSONObject {
        val body = JSONObject().put(
            "oneTimePreKeys",
            JSONArray().apply {
                for ((id, record) in preKeys) {
                    val preKey = org.signal.libsignal.protocol.state.PreKeyRecord(record)
                    put(
                        JSONObject()
                            .put("id", id)
                            .put("publicKey", Keys.b64(preKey.keyPair.publicKey.serialize())),
                    )
                }
            },
        )
        return execute(request("/v1/devices/me/prekeys", token, "PUT", body))
    }

    fun fetchBundle(token: String, deviceId: String): BundleJson {
        val obj = execute(request("/v1/devices/$deviceId/bundle", token))
        val signed = obj.getJSONObject("signedPreKey")
        val kyber = obj.getJSONObject("kyberPreKey")
        val oneTime = obj.optJSONObject("oneTimePreKey")
        return BundleJson(
            registrationId = obj.getInt("registrationId"),
            identityKey = obj.getString("identityKey"),
            signedPreKeyId = signed.getInt("id"),
            signedPreKeyPublic = signed.getString("publicKey"),
            signedPreKeySignature = signed.getString("signature"),
            kyberPreKeyId = kyber.getInt("id"),
            kyberPreKeyPublic = kyber.getString("publicKey"),
            kyberPreKeySignature = kyber.getString("signature"),
            oneTimePreKeyId = oneTime?.getInt("id"),
            oneTimePreKey = oneTime?.getString("publicKey"),
        )
    }

    fun sendMessage(token: String, to: String, envelope: ByteArray, idempotencyKey: String): String {
        val body = JSONObject()
            .put("to", to)
            .put("envelope", Keys.b64(envelope))
            .put("idempotencyKey", idempotencyKey)
        return execute(request("/v1/messages", token, "POST", body)).getString("messageId")
    }

    fun pending(token: String): List<Incoming> {
        val list = execute(request("/v1/messages/pending", token)).optJSONArray("messages") ?: JSONArray()
        return (0 until list.length()).map { i ->
            val m = list.getJSONObject(i)
            Incoming(m.getString("id"), m.getString("from"), m.getString("envelope"), m.getLong("createdAt"))
        }
    }

    /** Uploads ciphertext and returns the blob id the receiver needs. */
    fun uploadBlob(
        token: String,
        file: java.io.File,
        onProgress: (Float) -> Unit = {},
    ): String {
        val body = ProgressBody(file, OCTET_STREAM, onProgress)
        val request = Request.Builder()
            .url(normalizeBase() + "/v1/attachments")
            .header("Authorization", "Bearer $token")
            .post(body)
            .build()
        bulk.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw parseError(response.code, text)
            return JSONObject(text).getString("blobId")
        }
    }

    /** Streams a blob to [dest]. The caller verifies and decrypts it. */
    fun downloadBlob(token: String, blobId: String, dest: java.io.File) {
        val request = Request.Builder()
            .url(normalizeBase() + "/v1/attachments/$blobId")
            .header("Authorization", "Bearer $token")
            .get()
            .build()
        bulk.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw parseError(response.code, response.body?.string().orEmpty())
            val stream = response.body?.byteStream() ?: throw RelayException(response.code, "empty_body", "空响应")
            dest.outputStream().use { out -> stream.copyTo(out, 64 * 1024) }
        }
    }

    fun ack(token: String, messageId: String) {
        execute(request("/v1/messages/$messageId/ack", token, "POST"))
    }

    fun openStream(token: String, onEvent: (Incoming) -> Unit, onClosed: () -> Unit): EventSource {
        val request = Request.Builder()
            .url(normalizeBase() + "/v1/messages")
            .header("Authorization", "Bearer $token")
            .header("Accept", "text/event-stream")
            .get()
            .build()

        val listener = object : EventSourceListener() {
            override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                try {
                    val obj = JSONObject(data)
                    onEvent(
                        Incoming(
                            obj.getString("id"),
                            obj.getString("from"),
                            obj.getString("envelope"),
                            obj.optLong("createdAt", System.currentTimeMillis()),
                        ),
                    )
                } catch (t: Throwable) {
                    // Malformed frame: drop it, the poll loop will recover.
                }
            }

            override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                onClosed()
            }

            override fun onClosed(eventSource: EventSource) {
                onClosed()
            }
        }

        return EventSources.createFactory(streaming).newEventSource(request, listener)
    }

    /** Streams a file and reports how much of it has been written to the socket. */
    private class ProgressBody(
        private val file: java.io.File,
        private val mediaType: okhttp3.MediaType,
        private val onProgress: (Float) -> Unit,
    ) : okhttp3.RequestBody() {
        override fun contentType() = mediaType
        override fun contentLength() = file.length()

        override fun writeTo(sink: okio.BufferedSink) {
            val total = file.length()
            var written = 0L
            java.io.FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    sink.write(buffer, 0, read)
                    written += read
                    if (total > 0) onProgress(written.toFloat() / total)
                }
            }
        }
    }

    fun cancelAll() {
        http.dispatcher.executorService.shutdown()
        streaming.dispatcher.executorService.shutdown()
    }

    @Suppress("unused")
    private fun unusedCallbackAdapter(): Callback = object : Callback {
        override fun onFailure(call: Call, e: IOException) = Unit
        override fun onResponse(call: Call, response: Response) = response.close()
    }
}
