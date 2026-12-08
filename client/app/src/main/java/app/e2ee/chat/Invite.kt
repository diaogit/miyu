package app.e2ee.chat

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The payload behind the "my QR code" screen.
 *
 *   e2ee:add/1?d=<deviceId>&k=<identityKey base64>&n=<nickname>
 *
 * The identity key is the point: scanning is an out-of-band channel, so pinning
 * the key at scan time means the relay can no longer swap a public key on us
 * without the first message failing the trust check.
 *
 * Pure Kotlin on purpose (no Android types) so the round trip can be tested on
 * the JVM.
 */
object Invite {
    private const val PREFIX = "e2ee:add/1"

    data class Payload(val deviceId: String, val identityKey: String, val name: String)

    fun build(deviceId: String, identityKey: String, name: String): String =
        "$PREFIX?d=${encode(deviceId)}&k=${encode(identityKey)}&n=${encode(name)}"

    fun parse(raw: String): Payload? {
        val text = raw.trim()
        if (!text.startsWith("$PREFIX?")) return null
        val query = text.substring(PREFIX.length + 1)
        val fields = query.split('&').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq) to decode(part.substring(eq + 1))
        }.toMap()

        val deviceId = fields["d"]?.trim().orEmpty()
        val identityKey = fields["k"]?.trim().orEmpty()
        val name = fields["n"]?.trim().orEmpty()

        if (deviceId.length !in 8..64) return null
        if (!deviceId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
        val keyBytes = runCatching { Keys.unb64(identityKey) }.getOrNull() ?: return null
        // libsignal's Curve25519 public key is 33 bytes with a type tag prefix.
        if (keyBytes.size != 33) return null
        return Payload(deviceId, identityKey, name.take(32).ifEmpty { deviceId.take(8) })
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")
    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
}
