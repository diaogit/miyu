package app.e2ee.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.e2ee.chat.GroupRow
import app.e2ee.chat.PeerRow
import app.e2ee.chat.PendingShare

/**
 * Picker shown when another app shares text or media with us: choose the chat
 * the content should go to.
 */
@Composable
fun ShareTargetScreen(
    share: PendingShare,
    peers: List<PeerRow>,
    groups: List<GroupRow>,
    onPick: (id: String, isGroup: Boolean) -> Unit,
    onCancel: () -> Unit,
) {
    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel) { Text("取消", color = Muted) }
            Text("发送到", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        }

        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
            val summary = when {
                share.files.isNotEmpty() && share.text != null ->
                    "${share.files.size} 个文件 + 一段文字"
                share.files.isNotEmpty() -> "${share.files.size} 个文件"
                else -> "一段文字"
            }
            Text(summary, color = Muted, fontSize = 12.sp)
            share.text?.takeIf { it.isNotBlank() }?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }

        HorizontalDivider(color = Color(0xFF232B37))

        if (peers.isEmpty() && groups.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("还没有会话，先去添加联系人", color = Muted, fontSize = 13.sp)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(groups, key = { "g-" + it.group.id }) { row ->
                    TargetRow(
                        name = row.group.name,
                        hint = "${row.group.members.size + 1} 人",
                        isGroup = true,
                        onClick = { onPick(row.group.id, true) },
                    )
                }
                items(peers, key = { "p-" + it.peer.deviceId }) { row ->
                    TargetRow(
                        name = row.peer.name,
                        hint = row.peer.deviceId.take(10),
                        isGroup = false,
                        onClick = { onPick(row.peer.deviceId, false) },
                    )
                }
            }
        }
    }
}

@Composable
private fun TargetRow(name: String, hint: String, isGroup: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .background(Panel, RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ContactAvatar(name, name, 38.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 15.sp)
            Text(hint, color = Muted, fontSize = 10.sp)
        }
        if (isGroup) Text("群", color = Muted, fontSize = 10.sp)
    }
}
