package app.e2ee.chat.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.e2ee.chat.Peer
import kotlin.math.absoluteValue

/**
 * The contact's own avatar if they have shared one, otherwise the deterministic
 * placeholder. Both paths keep the same size so lists never jitter.
 */
@Composable
fun PeerAvatar(peer: Peer, size: Dp) {
    val bitmap = remember(peer.avatarPath) {
        peer.avatarPath?.let { path -> runCatching { BitmapFactory.decodeFile(path) }.getOrNull() }
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = peer.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(CircleShape),
        )
    } else {
        ContactAvatar(peer.name, peer.deviceId, size)
    }
}

/**
 * Deterministic placeholder for a contact.
 *
 * Avatars are local-only in this app, so a peer never hands us a photo. Instead
 * the colour comes from a hash of the device id and the glyph from the display
 * name, which is stable across restarts and identical on both sides for the
 * same contact.
 */
@Composable
fun ContactAvatar(name: String, seed: String, size: Dp) {
    val color = palette[seed.hashCode().absoluteValue % palette.size]
    val initial = name.trim().firstOrNull()?.uppercase()?.toString() ?: "#"

    Box(
        Modifier.size(size).clip(CircleShape).background(color),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            initial,
            color = Color(0xFF0B0F14),
            fontWeight = FontWeight.SemiBold,
            fontSize = (size.value * 0.42f).sp,
        )
    }
}

private val palette = listOf(
    Color(0xFF4ADE80),
    Color(0xFF60A5FA),
    Color(0xFFF472B6),
    Color(0xFFFBBF24),
    Color(0xFFA78BFA),
    Color(0xFF34D399),
    Color(0xFFFB7185),
    Color(0xFF38BDF8),
)
