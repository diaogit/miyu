package app.e2ee.chat

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.UUID

/**
 * Content handed over by another app through the share sheet.
 *
 * Streams are copied into our own cache immediately: the read grant that comes
 * with the intent is tied to the sender's activity, and the message may be sent
 * after that activity is gone.
 */
data class SharedFile(val uri: Uri, val mime: String, val name: String)

data class PendingShare(
    val text: String?,
    val files: List<SharedFile>,
)

object SharedInbox {
    val pending = MutableStateFlow<PendingShare?>(null)

    /** Returns true when [intent] was a share we consumed. */
    fun ingest(context: Context, intent: Intent?): Boolean {
        if (intent == null) return false
        val action = intent.action ?: return false
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return false

        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()
        val mime = intent.type ?: "application/octet-stream"

        val streams = ArrayList<Uri>()
        if (action == Intent.ACTION_SEND) {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { streams.add(it) }
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { streams.addAll(it) }
        }

        val files = streams.take(MAX_FILES).mapNotNull { uri -> copyInto(context, uri, mime) }
        if (text.isNullOrBlank() && files.isEmpty()) return false

        pending.value = PendingShare(
            text = text?.takeIf { it.isNotBlank() },
            files = files,
        )
        return true
    }

    private fun copyInto(context: Context, uri: Uri, fallbackMime: String): SharedFile? = runCatching {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri) ?: fallbackMime
        val name = displayName(context, uri) ?: "shared-${UUID.randomUUID().toString().take(8)}"
        // Keep the original file name: it becomes the message label.
        val dir = File(context.cacheDir, "shares/${UUID.randomUUID()}").apply { mkdirs() }
        val target = File(dir, name)
        resolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
        } ?: return null
        SharedFile(Uri.fromFile(target), mime, name)
    }.getOrNull()

    private fun displayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }.getOrNull()?.substringAfterLast('/')?.take(80)?.ifBlank { null }

    fun clear() {
        pending.value = null
    }

    /**
     * Nothing to delete eagerly: the sender may still be copying. Cache copies
     * older than an hour are swept on app start instead.
     */
    fun sweep(context: Context) {
        runCatching {
            val dir = File(context.cacheDir, "shares")
            val cutoff = System.currentTimeMillis() - 3_600_000L
            dir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        }
    }

    private const val MAX_FILES = 10
}
