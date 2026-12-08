package app.e2ee.chat.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.e2ee.chat.ChatService
import app.e2ee.chat.ChatViewModel
import app.e2ee.chat.PollWorker
import app.e2ee.chat.Qr
import app.e2ee.chat.UiSnapshot
import java.io.File

/**
 * "我的" tab: local profile, invite QR, danger zone.
 *
 * The QR can be tapped once to reveal the same data as text; tapping the text
 * only copies it. It deliberately does not toggle back, so a mis-tap cannot
 * hide the code again.
 */
@Composable
fun MeScreen(
    vm: ChatViewModel,
    state: UiSnapshot,
    onAddContact: () -> Unit,
    onNewGroup: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var editingName by remember { mutableStateOf(false) }
    var pickingAvatar by remember { mutableStateOf(false) }
    var confirmWipe by remember { mutableStateOf(false) }
    var textMode by rememberSaveable { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }

    var showQuietWindow by remember { mutableStateOf(false) }
    var captureUri by remember { mutableStateOf<Uri?>(null) }
    var avatarError by remember { mutableStateOf<String?>(null) }

    val galleryLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) vm.engine.setAvatar(uri) { err -> avatarError = err }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture(),
    ) { ok ->
        if (ok) {
            captureUri?.let { uri -> vm.engine.setAvatar(uri) { err -> avatarError = err } }
        }
    }

    fun startCapture() {
        val dir = File(context.cacheDir, "captures").apply { mkdirs() }
        val file = File(dir, "avatar-${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        captureUri = uri
        cameraLauncher.launch(uri)
    }

    val displayName = state.profileName.ifBlank { "未设置昵称" }

    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        // ---- avatar + nickname ----
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Avatar(state.avatarPath, 72.dp) { pickingAvatar = true }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    displayName,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text("点击头像或昵称可修改", color = Muted, fontSize = 12.sp)
            }
            TextButton(onClick = { editingName = true }) { Text("昵称") }
        }

        if (avatarError != null) {
            Text(avatarError!!, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
        }

        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = Color(0xFF232B37))

        MeRow("添加联系人", "扫码或输入对方的设备 ID", onAddContact)
        HorizontalDivider(color = Color(0xFF232B37))
        MeRow("发起群聊", "最多 16 人，端到端加密", onNewGroup)

        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = Color(0xFF232B37))
        Spacer(Modifier.height(14.dp))

        // ---- notifications ----
        Text("通知与免打扰", color = Muted, fontSize = 12.sp)
        Spacer(Modifier.height(4.dp))

        SwitchRow(
            title = "后台接收",
            subtitle = "关闭后只有打开 App 时才收消息",
            checked = state.serviceEnabled && !state.powerSaver,
            enabled = !state.powerSaver,
        ) { on ->
            vm.engine.setServiceEnabled(on)
            if (on) ChatService.start(context) else ChatService.stop(context)
        }
        SwitchRow(
            title = "省电模式",
            subtitle = "不常驻连接，每 15 分钟同步一次（最省电，但会延迟）",
            checked = state.powerSaver,
        ) { on ->
            vm.engine.setPowerSaver(on)
            if (on) {
                ChatService.stop(context)
                PollWorker.enable(context)
            } else {
                PollWorker.disable(context)
                if (vm.engine.vault.serviceEnabled) ChatService.start(context)
            }
        }
        SwitchRow(
            title = "通知显示消息内容",
            subtitle = "默认关闭，锁屏通知里看不到正文",
            checked = state.notifyContent,
        ) { vm.engine.setNotifyContent(it) }
        SwitchRow(
            title = "免打扰",
            subtitle = if (state.quietNow) "现在处于免打扰时段" else "在设定时段内不弹通知",
            checked = state.dndEnabled,
        ) { vm.engine.setDnd(it) }
        if (state.dndEnabled) {
            Row(
                Modifier.fillMaxWidth()
                    .clickable { showQuietWindow = true }
                    .padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("免打扰时段", fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text(
                    "%02d:%02d – %02d:%02d".format(
                        state.dndFromMinute / 60, state.dndFromMinute % 60,
                        state.dndToMinute / 60, state.dndToMinute % 60,
                    ),
                    color = Accent,
                    fontSize = 13.sp,
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = Color(0xFF232B37))
        Spacer(Modifier.height(16.dp))

        // ---- invite QR ----
        Text("我的二维码", color = Muted, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .background(Color.White, RoundedCornerShape(16.dp))
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            when {
                textMode -> Column(
                    Modifier.fillMaxWidth().clickable {
                        state.invite?.let {
                            clipboard.setText(AnnotatedString(it))
                            copied = true
                        }
                    },
                ) {
                    if (state.invite != null) {
                        Text(
                            state.invite!!,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = Color(0xFF1B2733),
                            modifier = Modifier.padding(8.dp),
                        )
                        Text(
                            if (copied) "已复制到剪贴板" else "点击复制",
                            color = Color(0xFF4B5563),
                            fontSize = 11.sp,
                            modifier = Modifier.padding(start = 8.dp, top = 4.dp),
                        )
                    } else {
                        Text("身份尚未就绪", color = Color(0xFF4B5563), fontSize = 12.sp)
                    }
                }
                else -> {
                    val qr = remember(state.invite) {
                        state.invite?.let { Qr.bitmap(it, 720) }
                    }
                    if (qr != null) {
                        Image(
                            bitmap = qr.asImageBitmap(),
                            contentDescription = "我的二维码",
                            modifier = Modifier
                                .size(240.dp)
                                .clickable { textMode = true },
                        )
                    } else {
                        Text("身份尚未就绪", color = Color(0xFF4B5563), fontSize = 12.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            if (textMode) "以上是邀请内容，已含你的身份公钥" else "点二维码可切换为文字，对方扫码即可加你为好友",
            color = Muted,
            fontSize = 11.sp,
        )

        Spacer(Modifier.height(20.dp))
        HorizontalDivider(color = Color(0xFF232B37))
        Spacer(Modifier.height(8.dp))

        // ---- info rows ----
        InfoRow("设备 ID", state.deviceId ?: "—")
        InfoRow("服务端", state.serverUrl)

        Spacer(Modifier.height(16.dp))
        TextButton(onClick = { confirmWipe = true }) {
            Text("销毁本机身份", color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
        }
        Text(
            "销毁后所有会话密钥被删除，历史消息无法再解密，且不可恢复。",
            color = Muted,
            fontSize = 11.sp,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 24.dp),
        )
    }

    if (showQuietWindow) {
        var fromText by remember { mutableStateOf("%02d:%02d".format(state.dndFromMinute / 60, state.dndFromMinute % 60)) }
        var toText by remember { mutableStateOf("%02d:%02d".format(state.dndToMinute / 60, state.dndToMinute % 60)) }
        var bad by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { showQuietWindow = false },
            title = { Text("免打扰时段") },
            text = {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = fromText,
                            onValueChange = { fromText = it },
                            label = { Text("开始") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(10.dp))
                        OutlinedTextField(
                            value = toText,
                            onValueChange = { toText = it },
                            label = { Text("结束") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text("格式 23:00，可跨午夜（如 23:00–08:00）", color = Muted, fontSize = 11.sp)
                    if (bad) {
                        Spacer(Modifier.height(6.dp))
                        Text("时间格式不对", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val from = parseMinute(fromText)
                    val to = parseMinute(toText)
                    if (from == null || to == null) {
                        bad = true
                    } else {
                        vm.engine.setDnd(true, from, to)
                        showQuietWindow = false
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { showQuietWindow = false }) { Text("取消") } },
        )
    }

    if (editingName) {
        var draft by remember { mutableStateOf(state.profileName) }
        AlertDialog(
            onDismissRequest = { editingName = false },
            title = { Text("昵称") },
            text = {
                Column {
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { if (it.length <= 32) draft = it },
                        singleLine = true,
                        label = { Text("最多 32 个字符") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("昵称会包含在二维码里，扫你的人看到的就是它。", color = Muted, fontSize = 11.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    vm.engine.setName(draft)
                    editingName = false
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editingName = false }) { Text("取消") } },
        )
    }

    if (pickingAvatar) {
        AlertDialog(
            onDismissRequest = { pickingAvatar = false },
            title = { Text("头像") },
            text = { Text("头像只保存在本机，不会上传给任何人。", color = Muted, fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = {
                    pickingAvatar = false
                    galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }) { Text("从相册选择") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        pickingAvatar = false
                        vm.engine.clearAvatar()
                    }) { Text("移除", color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = {
                        pickingAvatar = false
                        startCapture()
                    }) { Text("拍照") }
                }
            },
        )
    }

    if (confirmWipe) {
        AlertDialog(
            onDismissRequest = { confirmWipe = false },
            title = { Text("销毁本机身份？") },
            text = { Text("所有会话密钥会被删除，历史消息将无法再解密，且无法恢复。这个操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmWipe = false
                    vm.engine.wipe()
                }) { Text("确认销毁", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmWipe = false }) { Text("取消") } },
        )
    }
}

private fun parseMinute(text: String): Int? {
    val parts = text.trim().split(":")
    if (parts.size != 2) return null
    val hour = parts[0].toIntOrNull() ?: return null
    val minute = parts[1].toIntOrNull() ?: return null
    if (hour !in 0..23 || minute !in 0..59) return null
    return hour * 60 + minute
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, color = if (enabled) Color.Unspecified else Muted)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, color = Muted, fontSize = 11.sp)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

@Composable
private fun MeRow(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, color = Muted, fontSize = 11.sp)
        }
        Text("›", color = Muted, fontSize = 18.sp)
    }
}

@Composable
private fun Avatar(path: String?, size: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    val bitmap = remember(path) {
        path?.let { runCatching { BitmapFactory.decodeFile(it) }.getOrNull() }
    }
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0xFF243040))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "头像",
                modifier = Modifier.size(size).clip(CircleShape),
            )
        } else {
            Text("＋", color = Muted, fontSize = 22.sp)
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = Muted, fontSize = 13.sp, modifier = Modifier.width(72.dp))
        Text(
            value,
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
