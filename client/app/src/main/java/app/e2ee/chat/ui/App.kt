package app.e2ee.chat.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import android.widget.Toast
import androidx.compose.ui.unit.sp
import app.e2ee.chat.BuildConfig
import app.e2ee.chat.ChatMessage
import app.e2ee.chat.ChatViewModel
import app.e2ee.chat.MainActivity
import app.e2ee.chat.SharedInbox
import kotlinx.coroutines.delay

internal val Ink = Color(0xFF0E1116)
internal val Panel = Color(0xFF171D26)
internal val Accent = Color(0xFF4ADE80)
internal val Muted = Color(0xFF8A94A6)

val E2eeColors = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF06240F),
    background = Ink,
    onBackground = Color(0xFFE6EBF2),
    surface = Panel,
    onSurface = Color(0xFFE6EBF2),
    surfaceVariant = Color(0xFF202834),
    onSurfaceVariant = Color(0xFFB6C0CE),
    error = Color(0xFFFF6B6B),
)

@Composable
fun Root(vm: ChatViewModel) {
    val state by vm.engine.state.collectAsState()
    var openPeerId by rememberSaveable { mutableStateOf("") }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var scanning by rememberSaveable { mutableStateOf(false) }
    var showChooser by rememberSaveable { mutableStateOf(false) }
    var showAdd by rememberSaveable { mutableStateOf(false) }
    var creatingGroup by rememberSaveable { mutableStateOf(false) }
    var groupSettings by rememberSaveable { mutableStateOf("") }
    val share by SharedInbox.pending.collectAsState()

    val pendingConversation by MainActivity.pendingConversation.collectAsState()
    LaunchedEffect(pendingConversation) {
        val target = pendingConversation
        if (target != null) {
            openPeerId = target
            MainActivity.pendingConversation.value = null
        }
    }

    MaterialTheme(colorScheme = E2eeColors) {
        Surface(Modifier.fillMaxSize(), color = Ink) {
            when {
                !state.registered -> SetupScreen(vm, state.error)
                share != null -> ShareTargetScreen(
                    share = share!!,
                    peers = state.peers,
                    groups = state.groups,
                    onPick = { id, isGroup ->
                        val content = share!!
                        if (!content.text.isNullOrBlank()) {
                            if (isGroup) vm.engine.sendToGroup(id, content.text!!)
                            else vm.engine.send(id, content.text!!)
                        }
                        content.files.forEach { file ->
                            if (isGroup) vm.engine.sendFileToGroup(id, file.uri)
                            else vm.engine.sendFile(id, file.uri)
                        }
                        SharedInbox.clear()
                        openPeerId = id
                    },
                    onCancel = { SharedInbox.clear() },
                )
                scanning -> ScanScreen(
                    onResult = { raw ->
                        scanning = false
                        vm.engine.addPeerFromInvite(raw)
                    },
                    onCancel = { scanning = false },
                )
                creatingGroup -> NewGroupScreen(
                    vm = vm,
                    peers = state.peers,
                    onClose = { creatingGroup = false },
                    onCreated = { groupId ->
                        creatingGroup = false
                        openPeerId = groupId
                    },
                )
                groupSettings.isNotEmpty() -> {
                    val group = state.groups.firstOrNull { it.group.id == groupSettings }?.group
                    if (group == null) {
                        groupSettings = ""
                    } else {
                        GroupSettingsScreen(
                            vm = vm,
                            group = group,
                            peers = state.peers,
                            onBack = { groupSettings = "" },
                        )
                    }
                }
                openPeerId.isNotEmpty() -> ChatScreen(
                    vm = vm,
                    peerId = openPeerId,
                    onBack = { openPeerId = "" },
                    onOpenSettings = { id -> groupSettings = id },
                )
                else -> Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) {
                        when (tab) {
                            0 -> HomeScreen(
                                vm = vm,
                                onOpen = { openPeerId = it },
                                peers = state.peers,
                                groups = state.groups,
                                connected = state.connected,
                                error = state.error,
                                muted = state.mutedConversations,
                            )
                            else -> MeScreen(
                                vm = vm,
                                state = state,
                                onAddContact = { showChooser = true },
                                onNewGroup = { creatingGroup = true },
                            )
                        }
                    }
                    NavigationBar(containerColor = Panel) {
                        NavigationBarItem(
                            selected = tab == 0,
                            onClick = { tab = 0 },
                            icon = { Icon(Icons.Filled.Email, contentDescription = null) },
                            label = { Text("消息") },
                        )
                        NavigationBarItem(
                            selected = tab == 1,
                            onClick = { tab = 1 },
                            icon = { Icon(Icons.Filled.Person, contentDescription = null) },
                            label = { Text("我的") },
                        )
                    }
                }
            }
        }
    }

    if (showChooser) {
        AlertDialog(
            onDismissRequest = { showChooser = false },
            title = { Text("添加联系人") },
            text = {
                Column {
                    ChooseRow("扫码添加", "调用摄像头，扫对方的二维码") {
                        showChooser = false
                        scanning = true
                    }
                    HorizontalDivider(color = Color(0xFF232B37))
                    ChooseRow("手动输入", "粘贴对方的设备 ID 或邀请码") {
                        showChooser = false
                        showAdd = true
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showChooser = false }) { Text("取消") } },
        )
    }

    if (showAdd) {
        AddPeerDialog(
            onDismiss = { showAdd = false },
            onConfirm = { id, done ->
                if (id.trim().startsWith("e2ee:add/")) {
                    vm.engine.addPeerFromInvite(id.trim()) { err ->
                        if (err == null) showAdd = false
                        done(err)
                    }
                } else {
                    vm.engine.addPeer(id) { err ->
                        if (err == null) showAdd = false
                        done(err)
                    }
                }
            },
        )
    }
}

// ---------------------------------------------------------------- setup ----

@Composable
private fun SetupScreen(vm: ChatViewModel, error: String?) {
    var url by rememberSaveable { mutableStateOf(BuildConfig.RELAY_URL) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("密语", fontSize = 30.sp, fontWeight = FontWeight.Bold, color = Accent)
        Spacer(Modifier.height(8.dp))
        Text(
            "首次启动会在这台设备上生成身份密钥。私钥只存在本机的 Keystore 保护区内，" +
                "服务端永远拿不到它，也拿不到任何明文。",
            color = Muted,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(28.dp))

        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("服务端地址") },
            placeholder = { Text("https://chat.example.com") },
            singleLine = true,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "填服务端地址即可，例如 https://chat.example.com",
            color = Muted,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(20.dp))

        Button(
            onClick = {
                busy = true
                message = null
                vm.engine.register(url) { ok ->
                    busy = false
                    if (!ok) message = vm.engine.state.value.error ?: "初始化失败"
                }
            },
            enabled = !busy && url.isNotBlank(),
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Ink)
                Spacer(Modifier.width(12.dp))
                Text("正在生成密钥…")
            } else {
                Text("创建身份并连接", fontSize = 16.sp)
            }
        }

        val shown = message ?: error
        if (shown != null) {
            Spacer(Modifier.height(16.dp))
            Text(shown, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
        }
    }
}

// ----------------------------------------------------------------- home ----

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeScreen(
    vm: ChatViewModel,
    onOpen: (String) -> Unit,
    peers: List<app.e2ee.chat.PeerRow>,
    groups: List<app.e2ee.chat.GroupRow>,
    connected: Boolean,
    error: String?,
    muted: Set<String>,
) {
    var actionsFor by remember { mutableStateOf<Conversation?>(null) }

    val conversations = remember(peers, groups) {
        (groups.map { row ->
            Conversation(row.group.id, row.group.name, row.preview, row.lastTs, row.group, null)
        } + peers.map { row ->
            Conversation(
                row.peer.deviceId,
                row.peer.name,
                row.preview,
                row.lastTs,
                null,
                row.peer.avatarPath,
            )
        }).sortedByDescending { it.lastTs }
    }

    Column(Modifier.fillMaxSize().statusBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 12.dp, bottom = 6.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(7.dp)
                    .background(if (connected) Accent else Color(0xFF6B7280), RoundedCornerShape(4.dp)),
            )
            Spacer(Modifier.width(6.dp))
            Text(if (connected) "已连接" else "离线", color = Muted, fontSize = 11.sp)
        }

        if (error != null) {
            Text(
                error,
                color = MaterialTheme.colorScheme.error,
                fontSize = 12.sp,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }

        if (conversations.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Filled.Lock, null, Modifier.size(40.dp), tint = Muted)
                    Spacer(Modifier.height(10.dp))
                    Text("还没有会话", color = Muted, fontSize = 14.sp)
                    Text("在「我的」里添加联系人或发起群聊", color = Muted, fontSize = 12.sp)
                }
            }
        } else {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 6.dp)) {
                items(conversations, key = { it.id }) { conv ->
                    Row(
                        Modifier.fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .padding(vertical = 2.dp)
                            .background(Panel, RoundedCornerShape(12.dp))
                            .padding(16.dp)
                            .combinedClickable(
                                onClick = { onOpen(conv.id) },
                                onLongClick = { actionsFor = conv },
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val group = conv.group
                        if (group != null) {
                            AnyAvatar(group.avatarPath, group.name, group.id, 40.dp)
                        } else {
                            val peer = peers.firstOrNull { it.peer.deviceId == conv.id }?.peer
                            if (peer != null) {
                                PeerAvatar(peer, 40.dp)
                            } else {
                                ContactAvatar(conv.name, conv.id, 40.dp)
                            }
                        }
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    conv.name,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (conv.id in muted) {
                                    Spacer(Modifier.width(6.dp))
                                    Text("静音", color = Muted, fontSize = 10.sp)
                                }
                                if (conv.group != null) {
                                    Spacer(Modifier.width(6.dp))
                                    Text("${conv.group.members.size + 1} 人", color = Muted, fontSize = 11.sp)
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                conv.preview.ifEmpty { if (conv.group != null) "群聊已就绪" else "点击开始加密会话" },
                                color = Muted,
                                fontSize = 13.sp,
                                maxLines = 1,
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }

    if (actionsFor != null) {
        val conv = actionsFor!!
        val isMuted = conv.id in muted
        AlertDialog(
            onDismissRequest = { actionsFor = null },
            title = { Text(conv.name) },
            text = {
                Column {
                    MuteAction(if (isMuted) "取消静音" else "静音 1 小时") {
                        actionsFor = null
                        if (isMuted) {
                            vm.engine.unmuteConversation(conv.id)
                        } else {
                            vm.engine.muteConversation(conv.id, System.currentTimeMillis() + 3_600_000L)
                        }
                    }
                    if (!isMuted) {
                        MuteAction("静音 8 小时") {
                            actionsFor = null
                            vm.engine.muteConversation(
                                conv.id,
                                System.currentTimeMillis() + 8 * 3_600_000L,
                            )
                        }
                        MuteAction("永久静音") {
                            actionsFor = null
                            vm.engine.muteConversation(conv.id, 0L)
                        }
                    }
                    if (conv.group == null) {
                        HorizontalDivider(color = Color(0xFF232B37))
                        MuteAction("删除会话", danger = true) {
                            actionsFor = null
                            vm.engine.removePeer(conv.id)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { actionsFor = null }) { Text("关闭") } },
        )
    }
}

@Composable
private fun MuteAction(text: String, danger: Boolean = false, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(
            text,
            color = if (danger) MaterialTheme.colorScheme.error else Color.Unspecified,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private data class Conversation(
    val id: String,
    val name: String,
    val preview: String,
    val lastTs: Long,
    val group: app.e2ee.chat.Group?,
    val avatarPath: String?,
)

@Composable
private fun AddPeerDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, (String?) -> Unit) -> Unit,
) {
    var id by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动添加") },
        text = {
            Column {
                OutlinedTextField(
                    value = id,
                    onValueChange = { id = it },
                    label = { Text("对方设备 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "名字会先显示为 ID 前缀，对方的资料同步过来后会自动换成他的昵称。",
                    color = Muted,
                    fontSize = 11.sp,
                )
                if (error != null) {
                    Spacer(Modifier.height(10.dp))
                    Text(error!!, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && id.isNotBlank(),
                onClick = {
                    busy = true
                    error = null
                    onConfirm(id) { err ->
                        busy = false
                        error = err
                    }
                },
            ) { Text(if (busy) "校验中…" else "添加") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** One tappable line inside the "add contact" chooser. */
@Composable
private fun ChooseRow(title: String, subtitle: String, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
    ) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium)
        Spacer(Modifier.height(2.dp))
        Text(subtitle, color = Muted, fontSize = 12.sp)
    }
}

// ----------------------------------------------------------------- chat ----

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatScreen(
    vm: ChatViewModel,
    peerId: String,
    onBack: () -> Unit,
    onOpenSettings: (String) -> Unit,
) {
    val state by vm.engine.state.collectAsState()
    val messages = remember(state, peerId) { vm.engine.messagesFor(peerId) }
    var draft by remember { mutableStateOf("") }
    var showSafety by remember { mutableStateOf(false) }
    val group = state.groups.firstOrNull { it.group.id == peerId }?.group
    var originalQuality by rememberSaveable { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val uploads by vm.engine.uploads.collectAsState()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            if (group != null) {
                vm.engine.sendFileToGroup(peerId, uri, originalQuality)
            } else {
                vm.engine.sendFile(peerId, uri, originalQuality)
            }
        }
    }

    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.size - 1)
    }

    Scaffold(
        containerColor = Ink,
        topBar = {
            TopAppBar(
                title = {
                    val peer = state.peers.firstOrNull { it.peer.deviceId == peerId }?.peer
                    val title = group?.name ?: peer?.name ?: peerId.take(8)
                    val subtitle = when {
                        group != null -> "${group.members.size + 1} 人 · 端到端加密"
                        else -> peerId
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = if (group != null) {
                            Modifier.clickable { onOpenSettings(group.id) }
                        } else {
                            Modifier
                        },
                    ) {
                        if (group != null) {
                            AnyAvatar(group.avatarPath, group.name, group.id, 34.dp)
                        } else if (peer != null) {
                            PeerAvatar(peer, 34.dp)
                        } else {
                            ContactAvatar(title, peerId, 34.dp)
                        }
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(title, fontSize = 16.sp, maxLines = 1)
                            Text(
                                subtitle,
                                color = Muted,
                                fontSize = 10.sp,
                                fontFamily = if (group == null) FontFamily.Monospace else FontFamily.Default,
                                maxLines = 1,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "返回") }
                },
                actions = {
                    if (group == null) {
                        IconButton(onClick = { showSafety = true }) {
                            Icon(Icons.Filled.Lock, "安全码", tint = Accent)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Ink),
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).imePadding()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            ) {
                items(messages, key = { it.id }) { message ->
                    val senderId = message.senderId
                    val senderName = senderId
                        ?.takeIf { !message.outgoing && group != null }
                        ?.let { id ->
                            state.peers.firstOrNull { it.peer.deviceId == id }?.peer?.name
                                ?: id.take(8)
                        }
                    val avatar = if (message.outgoing) {
                        BubbleAvatar(state.avatarPath, state.profileName.ifBlank { "我" }, state.deviceId ?: "")
                    } else {
                        val id = senderId ?: peerId
                        val peer = state.peers.firstOrNull { it.peer.deviceId == id }?.peer
                        BubbleAvatar(
                            peer?.avatarPath,
                            peer?.name ?: (if (group != null) id.take(8) else group?.name ?: peerId.take(8)),
                            id,
                        )
                    }
                    MessageBubble(message, uploads[message.id], senderName, avatar)
                }
            }

            if (state.error != null) {
                Text(
                    state.error!!,
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            HorizontalDivider(color = Color(0xFF232B37))
            Row(
                Modifier.fillMaxWidth().padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                run {
                    IconButton(onClick = { runCatching { picker.launch(arrayOf("*/*")) } }) {
                        Text("📎", fontSize = 20.sp)
                    }
                    Text(
                        if (originalQuality) "原图" else "压缩",
                        color = if (originalQuality) Accent else Muted,
                        fontSize = 11.sp,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Panel)
                            .clickable { originalQuality = !originalQuality }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("加密消息…", fontSize = 14.sp) },
                    maxLines = 4,
                )
                Spacer(Modifier.width(8.dp))
                IconButton(
                    onClick = {
                        val text = draft
                        draft = ""
                        if (group != null) vm.engine.sendToGroup(peerId, text) else vm.engine.send(peerId, text)
                    },
                    enabled = draft.isNotBlank(),
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, "发送", tint = if (draft.isNotBlank()) Accent else Muted)
                }
            }
        }
    }

    if (showSafety) {
        val number = vm.engine.safetyNumber(peerId)
        AlertDialog(
            onDismissRequest = { showSafety = false },
            title = { Text("安全码") },
            text = {
                Column {
                    Text(
                        "和对方当面或通过其它可信渠道逐位核对这串数字。一致才能确认" +
                            "服务端没有在中间替换公钥。",
                        color = Muted,
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        number?.chunked(5)?.joinToString(" ") ?: "尚未获取到对方的身份密钥",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 15.sp,
                        color = Accent,
                        textAlign = TextAlign.Start,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showSafety = false }) { Text("关闭") } },
        )
    }
}

private data class BubbleAvatar(val path: String?, val name: String, val seed: String)

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun MessageBubble(
    message: ChatMessage,
    progress: Int?,
    senderName: String? = null,
    avatar: BubbleAvatar? = null,
) {
    val outgoing = message.outgoing
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val isFile = message.kind == "file"
    val path = message.localPath ?: message.thumbPath
    val fullReady = message.localPath != null
    val thumb = remember(path, message.mime) {
        if (isFile && path != null && message.mime?.startsWith("image/") == true) {
            loadThumbnail(path)
        } else {
            null
        }
    }

    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = if (outgoing) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom,
    ) {
        if (!outgoing && avatar != null) {
            AnyAvatar(avatar.path, avatar.name, avatar.seed, 28.dp)
            Spacer(Modifier.width(6.dp))
        }
        Column(
            Modifier
                .background(
                    if (outgoing) Color(0xFF1E4030) else Panel,
                    RoundedCornerShape(14.dp),
                )
                .then(
                    if (isFile && path != null) {
                        Modifier.combinedClickable(
                            onClick = { openAttachment(context, message) },
                            onLongClick = {
                                clipboard.setText(AnnotatedString(message.body))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            },
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            if (senderName != null) {
                Text(senderName, color = Accent, fontSize = 11.sp)
                Spacer(Modifier.height(3.dp))
            }
            if (isFile) {
                if (thumb != null) {
                    Image(
                        bitmap = thumb.asImageBitmap(),
                        contentDescription = message.fileName,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .widthIn(max = 240.dp)
                            .background(Color(0xFF0B0F14), RoundedCornerShape(10.dp)),
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("📄", fontSize = 22.sp)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(message.fileName ?: message.body, fontSize = 14.sp, maxLines = 2)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                app.e2ee.chat.FileCrypto.humanSize(message.size),
                                color = Muted,
                                fontSize = 11.sp,
                            )
                        }
                    }
                }
            } else {
                val (annotated, links) = remember(message.body) { linkify(message.body, Accent) }
                var layout by remember(message.body) { mutableStateOf<TextLayoutResult?>(null) }
                Text(
                    annotated,
                    fontSize = 15.sp,
                    onTextLayout = { layout = it },
                    modifier = Modifier.pointerInput(annotated, links) {
                        detectTapGestures(
                            onTap = { offset ->
                                val result = layout
                                if (result != null) {
                                    val index = result.getOffsetForPosition(offset)
                                    links.firstOrNull { index >= it.start && index < it.end }
                                        ?.let { span ->
                                            runCatching {
                                                context.startActivity(
                                                    android.content.Intent(
                                                        android.content.Intent.ACTION_VIEW,
                                                        android.net.Uri.parse(span.url),
                                                    ),
                                                )
                                            }.onFailure {
                                                Toast.makeText(
                                                    context,
                                                    "没有可以打开该链接的应用",
                                                    Toast.LENGTH_SHORT,
                                                ).show()
                                            }
                                        }
                                }
                            },
                            onLongPress = {
                                clipboard.setText(AnnotatedString(message.body))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            },
                        )
                    },
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                statusText(message, progress),
                color = if (message.state == "failed") MaterialTheme.colorScheme.error else Muted,
                fontSize = 10.sp,
            )
        }
    }
}

/**
 * Bare URLs become underlined links. Hit testing is done by hand instead of with
 * LinkAnnotation: that annotation installs its own pointer input which swallows
 * the bubble's long-press, and copying a message matters as much as tapping a
 * link.
 */
private val URL_PATTERN = Regex("""https?://[^\s，。；：、！？（）【】「」《》""]+""")

private data class LinkSpan(val start: Int, val end: Int, val url: String)

private fun linkify(text: String, linkColor: Color): Pair<AnnotatedString, List<LinkSpan>> {
    val spans = ArrayList<LinkSpan>()
    val builder = buildAnnotatedString {
        var cursor = 0
        for (match in URL_PATTERN.findAll(text)) {
            if (match.range.first > cursor) append(text.substring(cursor, match.range.first))
            val raw = match.value
            val url = raw.trimEnd('.', ',', ')', ']', '}', '>', '。', '，', '）', '！', '？')
            if (url.isEmpty()) {
                append(raw)
                cursor = match.range.last + 1
                continue
            }
            val start = length
            append(url)
            spans += LinkSpan(start, start + url.length, url)
            addStyle(
                SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
                start,
                start + url.length,
            )
            val trailing = raw.substring(url.length)
            if (trailing.isNotEmpty()) append(trailing)
            cursor = match.range.last + 1
        }
        if (cursor < text.length) append(text.substring(cursor))
    }
    return builder to spans
}

private fun statusText(message: ChatMessage, progress: Int?): String = when {
    message.state == "failed" -> "发送失败"
    message.kind == "file" && message.outgoing && message.state == "sending" && progress != null ->
        "上传中 $progress%"
    message.kind == "file" && message.localPath == null && message.outgoing -> "加密上传中…"
    message.kind == "file" && message.localPath == null -> "下载中…"
    message.state == "sending" -> "发送中…"
    message.outgoing -> "已加密发送"
    else -> "已解密"
}

/** Downsamples on decode so a 50 MP photo does not land in memory at full size. */
private fun loadThumbnail(path: String, maxPixels: Int = 720): android.graphics.Bitmap? = runCatching {
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sample = 1
    while (bounds.outWidth / sample > maxPixels || bounds.outHeight / sample > maxPixels) sample *= 2
    val options = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
    android.graphics.BitmapFactory.decodeFile(path, options)
}.getOrNull()

private fun openAttachment(context: android.content.Context, message: ChatMessage) {
    val path = message.localPath ?: return
    val file = java.io.File(path)
    if (!file.exists()) return
    runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(
            context,
            context.packageName + ".files",
            file,
        )
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, message.mime ?: "application/octet-stream")
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(android.content.Intent.createChooser(intent, "打开附件"))
    }
}
