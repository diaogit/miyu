package app.e2ee.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.e2ee.chat.ChatViewModel
import app.e2ee.chat.PeerRow

/**
 * Group creation: a name plus up to 15 contacts (16 including yourself).
 *
 * The roster is fixed for the group's first version; adding someone later
 * rotates our sender key and re-broadcasts the roster.
 */
@Composable
fun NewGroupScreen(
    vm: ChatViewModel,
    peers: List<PeerRow>,
    onClose: () -> Unit,
    onCreated: (String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val limit = 15

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onClose) { Text("取消", color = Muted) }
            Text(
                "发起群聊",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                enabled = !busy && name.isNotBlank() && selected.isNotEmpty(),
                onClick = {
                    busy = true
                    error = null
                    vm.engine.createGroup(name, selected.toList()) { err, groupId ->
                        busy = false
                        if (err != null) {
                            error = err
                        } else if (groupId != null) {
                            onCreated(groupId)
                        }
                    }
                },
            ) { Text(if (busy) "创建中…" else "创建") }
        }

        Column(Modifier.padding(horizontal = 16.dp)) {
            OutlinedTextField(
                value = name,
                onValueChange = { if (it.length <= 40) name = it },
                label = { Text("群名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                "已选 ${selected.size} 人，最多 $limit 人（含你共 ${limit + 1} 人）",
                color = Muted,
                fontSize = 11.sp,
            )
            if (error != null) {
                Spacer(Modifier.height(6.dp))
                Text(error!!, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        }

        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = Color(0xFF232B37))

        if (peers.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("先去「我的」里添加联系人", color = Muted, fontSize = 13.sp)
            }
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(peers, key = { it.peer.deviceId }) { row ->
                    val checked = selected.contains(row.peer.deviceId)
                    val enabled = checked || selected.size < limit
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = enabled) {
                                selected = if (checked) {
                                    selected - row.peer.deviceId
                                } else {
                                    selected + row.peer.deviceId
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .background(
                                if (checked) Color(0xFF17251F) else Color.Transparent,
                                RoundedCornerShape(10.dp),
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PeerAvatar(row.peer, 38.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(row.peer.name, fontSize = 15.sp)
                            Text(
                                row.peer.deviceId.take(10),
                                color = Muted,
                                fontSize = 10.sp,
                            )
                        }
                        Checkbox(
                            checked = checked,
                            enabled = enabled,
                            onCheckedChange = {
                                selected = if (checked) {
                                    selected - row.peer.deviceId
                                } else if (selected.size < limit) {
                                    selected + row.peer.deviceId
                                } else {
                                    selected
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
