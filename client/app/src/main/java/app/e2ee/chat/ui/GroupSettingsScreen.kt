package app.e2ee.chat.ui

import android.graphics.BitmapFactory
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Image
import android.graphics.Bitmap
import app.e2ee.chat.ChatViewModel
import app.e2ee.chat.Group
import app.e2ee.chat.PeerRow

/**
 * Group settings: picture (owner only), name, roster management and leaving.
 *
 * Adding is open to every member; removing and renaming stay with the owner so a
 * single account cannot quietly reshape someone else's group.
 */
@Composable
fun GroupSettingsScreen(
    vm: ChatViewModel,
    group: Group,
    peers: List<PeerRow>,
    onBack: () -> Unit,
) {
    var showRename by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }
    var showAdd by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val me = vm.engine.groupFor(group.id)?.let { vm.engine.state.value.deviceId }
    val isOwner = me != null && group.owner == me

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            busy = true
            vm.engine.setGroupAvatar(group.id, uri) { err ->
                busy = false
                error = err
            }
        }
    }

    val members = group.members
    val names = peers.associate { it.peer.deviceId to it.peer.name }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text("返回", color = Muted) }
            Text("群聊信息", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        }

        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp).verticalScroll(rememberScrollState()),
        ) {
            // ---- header ----
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(64.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Panel)
                        .clickable(enabled = isOwner) {
                            picker.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                ) {
                    val path = group.avatarPath
                    val bitmap = remember(path) {
                        path?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
                    }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = group.name,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                group.name.firstOrNull()?.uppercase()?.toString() ?: "#",
                                fontSize = 24.sp,
                                color = Muted,
                            )
                        }
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(group.name, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "${group.members.size + 1} 人 · 端到端加密",
                        color = Muted,
                        fontSize = 11.sp,
                    )
                    if (isOwner) {
                        Spacer(Modifier.height(2.dp))
                        Text("你是群主，点左侧头像可更换群头像", color = Accent, fontSize = 10.sp)
                    }
                }
                if (isOwner) {
                    TextButton(onClick = { showRename = true }) { Text("改名", fontSize = 13.sp) }
                }
            }

            if (error != null) {
                Text(error!!, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                Spacer(Modifier.height(6.dp))
            }

            HorizontalDivider(color = Color(0xFF232B37))
            Spacer(Modifier.height(10.dp))

            // ---- members ----
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("群成员", color = Muted, fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(
                    enabled = !busy && group.members.size + 1 < 16,
                    onClick = { showAdd = true },
                ) { Text("添加成员", fontSize = 13.sp) }
            }

            MemberRow(
                name = if (me != null) vm.engine.state.value.profileName.ifBlank { "我" } else "我",
                deviceId = me ?: "",
                path = vm.engine.state.value.avatarPath,
                badge = if (isOwner) "群主" else null,
            )
            for (member in members) {
                MemberRow(
                    name = names[member] ?: member.take(8),
                    deviceId = member,
                    path = peers.firstOrNull { it.peer.deviceId == member }?.peer?.avatarPath,
                    badge = if (group.owner == member) "群主" else null,
                    onRemove = if (isOwner) {
                        {
                            busy = true
                            vm.engine.removeGroupMember(group.id, member) { err ->
                                busy = false
                                error = err
                            }
                        }
                    } else {
                        null
                    },
                )
            }

            Spacer(Modifier.height(18.dp))
            HorizontalDivider(color = Color(0xFF232B37))
            Spacer(Modifier.height(12.dp))
            TextButton(onClick = { confirmLeave = true }) {
                Text("退出群聊", color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
            }
            Text(
                "退出后将从本机删除该群的全部消息记录；重新加入需要其他成员再拉你一次。",
                color = Muted,
                fontSize = 11.sp,
                modifier = Modifier.padding(bottom = 24.dp),
            )
        }
    }

    if (showRename) {
        var draft by remember { mutableStateOf(group.name) }
        AlertDialog(
            onDismissRequest = { showRename = false },
            title = { Text("修改群名称") },
            text = {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { if (it.length <= 40) draft = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showRename = false
                    busy = true
                    vm.engine.renameGroup(group.id, draft) { err ->
                        busy = false
                        error = err
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showRename = false }) { Text("取消") } },
        )
    }

    if (showAdd) {
        val candidates = peers.filter { !group.members.contains(it.peer.deviceId) }
        AlertDialog(
            onDismissRequest = { showAdd = false },
            title = { Text("添加成员") },
            text = {
                if (candidates.isEmpty()) {
                    Text("没有可添加的联系人了", color = Muted, fontSize = 13.sp)
                } else {
                    Column(Modifier.height(320.dp)) {
                        LazyColumn {
                            items(candidates, key = { it.peer.deviceId }) { row ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clickable {
                                            showAdd = false
                                            vm.engine.addGroupMember(group.id, row.peer.deviceId) { err ->
                                                error = err
                                            }
                                        }
                                        .padding(vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    PeerAvatar(row.peer, 34.dp)
                                    Spacer(Modifier.width(10.dp))
                                    Column {
                                        Text(row.peer.name, fontSize = 14.sp)
                                        Text(row.peer.deviceId.take(10), color = Muted, fontSize = 10.sp)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAdd = false }) { Text("关闭") } },
        )
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("退出群聊？") },
            text = { Text("本机的群消息记录会被删除，这个操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLeave = false
                    vm.engine.leaveGroup(group.id) { onBack() }
                }) { Text("退出", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun MemberRow(
    name: String,
    deviceId: String,
    path: String?,
    badge: String? = null,
    onRemove: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnyAvatar(path = path, name = name, seed = deviceId, size = 36.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(name, fontSize = 15.sp)
                if (badge != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        badge,
                        color = Accent,
                        fontSize = 10.sp,
                        modifier = Modifier
                            .background(Color(0xFF17251F), RoundedCornerShape(4.dp))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }
            Text(deviceId.take(12), color = Muted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
        if (onRemove != null) {
            TextButton(onClick = onRemove) {
                Text("移除", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        }
    }
}

/** Avatar that prefers a decoded file, falling back to the initials placeholder. */
@Composable
fun AnyAvatar(path: String?, name: String, seed: String, size: androidx.compose.ui.unit.Dp) {
    val bitmap: Bitmap? = remember(path) {
        path?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap.asImageBitmap(),
            contentDescription = name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.size(size).clip(androidx.compose.foundation.shape.CircleShape),
        )
    } else {
        ContactAvatar(name, seed, size)
    }
}
