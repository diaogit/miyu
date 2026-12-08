package app.e2ee.chat

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Attachment crypto, done on the client because the relay must never hold a key.
 *
 * Every file gets its own AES-256-GCM key and IV. The key travels inside the
 * Double Ratchet envelope; the ciphertext goes to the relay, zero padded to
 * PAD_BYTES so the server cannot infer the file size from the blob length.
 */
object FileCrypto {
    const val PAD_BYTES = 64 * 1024

    /**
     * Client-side ceiling, from `BuildConfig.MAX_UPLOAD_MB` (default 60).
     *
     * The default targets the worst case, a relay behind Cloudflare, which
     * refuses proxied bodies above 100 MB. A relay on a public VPS with a direct
     * TLS terminator has no such ceiling: rebuild with `-PmaxUploadMb=<n>` and
     * raise `ATTACHMENT_MAX_BYTES` on the relay to match.
     */
    val MAX_BYTES: Long get() = BuildConfig.MAX_UPLOAD_MB.toLong() * 1024L * 1024L

    private const val KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    private const val CHUNK = 64 * 1024

    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(KEY_BYTES).also(random::nextBytes)
    fun newIv(): ByteArray = ByteArray(IV_BYTES).also(random::nextBytes)

    fun dir(context: Context): File =
        File(context.filesDir, "attachments").apply { mkdirs() }

    /** Encrypts [source] into [target]; returns the ciphertext length. */
    fun encrypt(source: File, target: File, key: ByteArray, iv: ByteArray): Long {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, iv),
            )
        }
        var written = 0L
        CipherOutputStream(FileOutputStream(target).buffered(CHUNK), cipher).use { out ->
            FileInputStream(source).buffered(CHUNK).use { input ->
                val buffer = ByteArray(CHUNK)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    written += read
                }
            }
        }
        return written
    }

    /**
     * Decrypts [source] into [target].
     *
     * The blob is zero padded so the relay cannot see the real size, but a GCM
     * tag lives at the end of the ciphertext, so the padding has to be cut off
     * *before* decryption: the expected ciphertext is exactly plainSize + tag.
     * Skipping this step makes every attachment fail its tag check.
     */
    fun decrypt(source: File, target: File, key: ByteArray, iv: ByteArray, plainSize: Long) {
        val expectedLength = plainSize + TAG_BYTES
        val actual = source.length()
        if (actual < expectedLength) {
            throw IllegalStateException("附件密文不完整 ($actual < $expectedLength)")
        }
        if (actual > expectedLength) {
            RandomAccessFile(source, "rw").use { it.setLength(expectedLength) }
        }

        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"),
                GCMParameterSpec(TAG_BITS, iv),
            )
        }
        var written = 0L
        CipherInputStream(FileInputStream(source).buffered(CHUNK), cipher).use { input ->
            FileOutputStream(target).buffered(CHUNK).use { out ->
                val buffer = ByteArray(CHUNK)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    out.write(buffer, 0, read)
                    written += read
                }
            }
        }
        if (written != plainSize) throw IllegalStateException("附件长度不符 ($written != $plainSize)")
    }

    /** Appends zeros until the file length is a multiple of [PAD_BYTES]. */
    fun padToBlock(file: File) {
        val remainder = file.length() % PAD_BYTES
        if (remainder == 0L && file.length() > 0) return
        val pad = PAD_BYTES - remainder
        FileOutputStream(file, true).use { out ->
            out.write(ByteArray(pad.toInt()))
        }
    }

    fun humanSize(bytes: Long): String = when {
        bytes >= 1024L * 1024 * 1024 -> String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024))
        bytes >= 1024L * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024))
        bytes >= 1024L -> String.format("%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
