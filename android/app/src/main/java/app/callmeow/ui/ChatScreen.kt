package app.callmeow.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.callmeow.MeowApp
import app.callmeow.R
import app.callmeow.net.Msg
import app.callmeow.net.Notifier
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.offset
import androidx.compose.material.icons.rounded.EmojiEmotions
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import app.callmeow.net.Files
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.Bookmark
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.unit.IntOffset
import app.callmeow.net.Prefs
import app.callmeow.net.Store
import app.callmeow.net.User
import app.callmeow.net.VoicePlayer
import app.callmeow.net.VoiceRecorder
import app.callmeow.call.CallManager
import app.callmeow.call.CallState
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.compose.material.icons.rounded.Mic
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(peer: Long, back: () -> Unit, call: (User, Boolean) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val friends by Store.friends.collectAsState()
    val friend = friends.firstOrNull { it.user.id == peer }
    val saved = peer == app.callmeow.net.Prefs.myId // Saved Messages (0.8.0): a chat with myself
    val user = friend?.user ?: User(peer, "", if (saved) stringResource(R.string.saved_messages) else "", "", false, 0)
    val savedSpace by Store.saved.collectAsState()
    val messages by Store.chat(peer).collectAsState()
    val typingMap by Store.typing.collectAsState()
    var text by remember { mutableStateOf("") }
    var replyTo by remember { mutableStateOf<Msg?>(null) }
    var editing by remember { mutableStateOf<Msg?>(null) }
    var menu by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val list = rememberLazyListState()
    val clock = remember { mutableLongStateOf(System.currentTimeMillis()) }
    var panel by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val shake = remember { Animatable(0f) }
    var attachMenu by remember { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<Msg?>(null) }
    var uploadError by remember { mutableStateOf<Files.UploadError?>(null) }
    val save = rememberSaveAction()
    // the system pickers (ACTION_GET_CONTENT): no Google Play services involved
    val pickPhotos = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        uris.take(10).forEach { Store.sendFile(ctx, peer, it, asPhoto = true, replyTo = replyTo?.id ?: 0) }
        if (uris.isNotEmpty()) replyTo = null
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        uris.take(10).forEach { Store.sendFile(ctx, peer, it, asPhoto = false, replyTo = replyTo?.id ?: 0) }
        if (uris.isNotEmpty()) replyTo = null
    }
    val recElapsed by VoiceRecorder.elapsed.collectAsState()
    val recLevel by VoiceRecorder.level.collectAsState()
    val recording = recElapsed >= 0
    fun startRecording() {
        if (CallManager.ui.value.state != CallState.Idle) {
            Toast.makeText(ctx, R.string.voice_busy_in_call, Toast.LENGTH_SHORT).show()
            return
        }
        keyboard?.hide()
        panel = false
        if (!VoiceRecorder.start(ctx)) Toast.makeText(ctx, R.string.voice_record_failed, Toast.LENGTH_SHORT).show()
    }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startRecording() else Toast.makeText(ctx, R.string.voice_need_mic, Toast.LENGTH_LONG).show()
    }
    fun sendRecording() {
        val r = VoiceRecorder.finish()
        if (r == null) {
            Toast.makeText(ctx, R.string.voice_too_short, Toast.LENGTH_SHORT).show()
            return
        }
        Store.sendVoice(ctx, peer, r.first, r.second, replyTo?.id ?: 0)
        replyTo = null
    }
    // a recording reaching the 15 minute cap is sent as it is
    LaunchedEffect(recElapsed >= VoiceRecorder.maxMs) { if (recElapsed >= VoiceRecorder.maxMs && recording) sendRecording() }
    // leaving the chat throws away an unsent recording and stops playback
    DisposableEffect(peer) { onDispose { VoiceRecorder.cancel(); VoicePlayer.stop() } }
    LaunchedEffect(peer) {
        Files.errors.collect { e ->
            if (e.code == "upload_failed") Toast.makeText(ctx, ctx.getString(R.string.err_upload_failed, e.name), Toast.LENGTH_LONG).show()
            else uploadError = e
        }
    }

    // a buzz from this friend shakes the whole chat, Yahoo style
    LaunchedEffect(peer) {
        Store.buzzes.collect { from ->
            if (from == peer) {
                repeat(6) { i ->
                    shake.animateTo(if (i % 2 == 0) 18f else -18f, androidx.compose.animation.core.tween(45))
                }
                shake.animateTo(0f, androidx.compose.animation.core.tween(45))
            }
        }
    }
    LaunchedEffect(peer) {
        Store.buzzFailed.collect { reason ->
            val msg = when (reason) {
                "muted" -> ctx.getString(R.string.buzz_muted, user.display)
                "too_soon" -> ctx.getString(R.string.buzz_too_soon)
                else -> ctx.getString(R.string.buzz_failed)
            }
            Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
        }
    }

    DisposableEffect(peer) {
        Store.openChat = peer
        onDispose { if (Store.openChat == peer) Store.openChat = 0 }
    }
    LaunchedEffect(peer) { runCatching { Store.loadChat(peer) } }
    LaunchedEffect(peer) { if (saved) Store.refreshSaved() }
    LaunchedEffect(messages.size) {
        if (MeowApp.inForeground) Store.markRead(peer)
        if (messages.isNotEmpty()) list.animateScrollToItem(0)
    }
    LaunchedEffect(typingMap) {
        while ((typingMap[peer] ?: 0) > System.currentTimeMillis()) {
            clock.longValue = System.currentTimeMillis()
            delay(500)
        }
        clock.longValue = System.currentTimeMillis()
    }
    val isTyping = (typingMap[peer] ?: 0) > clock.longValue

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.back)) } },
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (saved) SavedAvatar(40.dp) else CatAvatar(peer, 40.dp, online = user.online)
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(user.display, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (saved) SavedSpace(savedSpace.first, savedSpace.second)
                            else Text(
                                when {
                                    isTyping -> stringResource(R.string.typing)
                                    user.online -> stringResource(R.string.online)
                                    user.lastSeen > 0 -> stringResource(R.string.last_seen, DateUtils.getRelativeTimeSpanString(user.lastSeen).toString())
                                    else -> ""
                                },
                                fontSize = 12.sp,
                                color = if (isTyping || user.online) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                actions = {
                    if (friend != null && !friend.blocked && !saved) {
                        IconButton(onClick = { Store.buzz(peer) }) { Icon(Icons.Rounded.Vibration, stringResource(R.string.buzz)) }
                        IconButton(onClick = { call(user, false) }) { Icon(Icons.Rounded.Call, stringResource(R.string.voice_call)) }
                        IconButton(onClick = { call(user, true) }) { Icon(Icons.Rounded.Videocam, stringResource(R.string.video_call)) }
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, null) }
                        DropdownMenu(menu, { menu = false }) {
                            if (!saved) DropdownMenuItem(
                                text = { Text(stringResource(if (friend?.blocked == true) R.string.unblock else R.string.block)) },
                                onClick = { menu = false; confirm = if (friend?.blocked == true) "unblock" else "block" },
                            )
                            DropdownMenuItem(text = { Text(stringResource(R.string.clear_chat)) }, onClick = { menu = false; confirm = "clear" })
                            if (!saved) DropdownMenuItem(text = { Text(stringResource(R.string.remove_friend)) }, onClick = { menu = false; confirm = "remove" })
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
    ) { pad ->
        Column(
            Modifier
                .padding(pad)
                .fillMaxSize()
                .offset { IntOffset(shake.value.dp.roundToPx(), 0) }
                .imePadding(),
        ) {
            val reversed = messages.asReversed()
            LazyColumn(
                Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                state = list,
                reverseLayout = true,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(reversed, key = { it.ref ?: it.id.toString() }) { m ->
                    Bubble(
                        m = m,
                        quoted = if (m.replyTo != 0L) messages.firstOrNull { it.id == m.replyTo } else null,
                        peerName = user.display,
                        onReply = { replyTo = m; editing = null },
                        onEdit = { editing = m; replyTo = null; text = m.body; panel = false },
                        onDelete = { Store.delete(m) },
                        onCopy = { copy(ctx, m.body) },
                        onSave = save,
                        onView = { viewing = it },
                    )
                }
            }

            if (friend?.blocked == true) {
                Banner(stringResource(R.string.you_blocked)) { scope.launch { runCatching { Store.block(peer, false) } } }
                Spacer(Modifier.navigationBarsPadding())
                return@Column
            }

            val bar = editing ?: replyTo
            if (bar != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                        .padding(start = 14.dp, end = 4.dp, top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(if (editing != null) Icons.Rounded.Edit else Icons.AutoMirrored.Rounded.Reply, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(if (editing != null) R.string.editing else R.string.replying),
                            color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        )
                        Text(Notifier.preview(bar.kind, bar.body), maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                    }
                    IconButton(onClick = {
                        if (editing != null) text = ""
                        editing = null
                        replyTo = null
                    }) { Icon(Icons.Rounded.Close, null) }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer)
                    .navigationBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                IconButton(
                    onClick = {
                        if (panel) {
                            panel = false
                            keyboard?.show()
                        } else {
                            keyboard?.hide()
                            panel = true
                        }
                    },
                    modifier = Modifier.padding(bottom = 4.dp),
                ) {
                    Icon(
                        if (panel) Icons.Rounded.Keyboard else Icons.Rounded.EmojiEmotions,
                        stringResource(R.string.emoji),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box(Modifier.padding(bottom = 4.dp)) {
                    IconButton(onClick = { attachMenu = true }) {
                        Icon(Icons.Rounded.AttachFile, stringResource(R.string.attach), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    DropdownMenu(attachMenu, { attachMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.attach_photo)) },
                            leadingIcon = { Icon(Icons.Rounded.Image, null) },
                            onClick = { attachMenu = false; pickPhotos.launch("image/*") },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.attach_file)) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, null) },
                            onClick = { attachMenu = false; pickFiles.launch("*/*") },
                        )
                        if (!saved) DropdownMenuItem(
                            text = { Text(stringResource(R.string.buzz_menu)) },
                            leadingIcon = { Icon(Icons.Rounded.Vibration, null) },
                            onClick = { attachMenu = false; Store.buzz(peer) },
                        )
                    }
                }
                if (recording) {
                    Row(
                        Modifier
                            .weight(1f)
                            .height(56.dp)
                            .clip(RoundedCornerShape(24.dp))
                            .background(MaterialTheme.colorScheme.background)
                            .padding(start = 6.dp, end = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { VoiceRecorder.cancel() }) {
                            Icon(Icons.Rounded.Delete, stringResource(R.string.voice_cancel), tint = Berry)
                        }
                        Box(
                            Modifier
                                .size((10 + 8 * recLevel).dp)
                                .clip(CircleShape)
                                .background(Berry),
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(VoicePlayer.format(recElapsed), fontSize = 16.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            stringResource(R.string.voice_recording), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else TextField(
                    value = text,
                    onValueChange = {
                        text = it
                        if (it.isNotEmpty()) Store.typing(peer)
                    },
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { if (it.isFocused) panel = false },
                    placeholder = { Text(stringResource(R.string.message_hint)) },
                    maxLines = 5,
                    shape = RoundedCornerShape(24.dp),
                    colors = TextFieldDefaults.colors(
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                        focusedContainerColor = MaterialTheme.colorScheme.background,
                        unfocusedContainerColor = MaterialTheme.colorScheme.background,
                    ),
                )
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier
                        .padding(bottom = 4.dp)
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (text.isBlank() && editing != null) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary)
                        .combinedClickableCompat {
                            val e = editing
                            when {
                                recording -> sendRecording()
                                text.isBlank() && e == null -> {
                                    // empty box: the button records a voice message
                                    if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) startRecording()
                                    else askMic.launch(Manifest.permission.RECORD_AUDIO)
                                }
                                text.isBlank() -> Unit
                                else -> {
                                    if (e != null) Store.edit(e, text) else Store.sendText(peer, text, replyTo?.id ?: 0)
                                    text = ""
                                    editing = null
                                    replyTo = null
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    val micMode = !recording && text.isBlank() && editing == null
                    Icon(
                        when {
                            editing != null -> Icons.Rounded.Done
                            micMode -> Icons.Rounded.Mic
                            else -> Icons.AutoMirrored.Rounded.Send
                        },
                        stringResource(if (micMode) R.string.voice_record else R.string.send),
                        tint = Color.White,
                    )
                }
            }
            if (panel) {
                EmojiStickerPanel(
                    onEmoji = { e -> text += e },
                    onSticker = { st ->
                        Store.sendSticker(peer, st)
                        replyTo = null
                    },
                    modifier = Modifier.navigationBarsPadding(),
                )
            }
        }
    }
    androidx.activity.compose.BackHandler(enabled = panel) { panel = false }
    viewing?.let { ImageViewer(it, onDismiss = { viewing = null }, onSave = save) }
    uploadError?.let { UploadErrorDialog(it, saved = saved) { uploadError = null } }

    confirm?.let { what ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = {
                Text(
                    stringResource(
                        when (what) {
                            "block" -> R.string.confirm_block
                            "unblock" -> R.string.confirm_unblock
                            "clear" -> R.string.confirm_clear
                            else -> R.string.confirm_remove
                        },
                        user.display,
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch {
                        runCatching {
                            when (what) {
                                "block" -> Store.block(peer, true)
                                "unblock" -> Store.block(peer, false)
                                "clear" -> Store.clearChat(peer)
                                "remove" -> {
                                    Store.unfriend(peer)
                                    back()
                                }
                            }
                        }
                    }
                }) { Text(stringResource(R.string.yes)) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private fun copy(ctx: Context, s: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("message", s))
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(onClick: () -> Unit): Modifier = this.combinedClickable(onClick = onClick)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    m: Msg,
    quoted: Msg?,
    peerName: String,
    onReply: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onCopy: () -> Unit,
    onSave: (Msg) -> Unit,
    onView: (Msg) -> Unit,
) {
    val mine = m.from == Prefs.myId
    if (m.isMedia) {
        val q = quoted?.let { (if (it.from == Prefs.myId) stringResource(R.string.you) else peerName) + ": " + Notifier.preview(it.kind, it.body) }
        MediaBubble(m, mine, q, onReply, onDelete, onSave, onView)
        return
    }
    var open by remember { mutableStateOf(false) }
    var askDelete by remember { mutableStateOf(false) }
    if (m.kind == "buzz") {
        // a buzz is a little centered line, not a bubble
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.Center) {
            Text(
                "\u26A1 " + stringResource(if (mine) R.string.you_buzzed else R.string.buzzed_you) + "  " +
                    DateUtils.formatDateTime(LocalContext.current, m.createdAt, DateUtils.FORMAT_SHOW_TIME),
                color = Berry,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(Berry.copy(alpha = 0.12f))
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            )
        }
        return
    }
    if (m.kind == "sticker") {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
            Box {
                Column(
                    Modifier.combinedClickable(onClick = { open = true }, onLongClick = { open = true }),
                    horizontalAlignment = if (mine) Alignment.End else Alignment.Start,
                ) {
                    StickerImage(m.body, 150.dp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            DateUtils.formatDateTime(LocalContext.current, m.createdAt, DateUtils.FORMAT_SHOW_TIME),
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp,
                        )
                        if (mine) {
                            Spacer(Modifier.width(4.dp))
                            Icon(
                                when {
                                    m.failed -> Icons.Rounded.ErrorOutline
                                    m.pending -> Icons.Rounded.Schedule
                                    m.read -> Icons.Rounded.DoneAll
                                    else -> Icons.Rounded.Done
                                },
                                null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
                DropdownMenu(open, { open = false }) {
                    if (!m.pending) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.reply)) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Reply, null) },
                            onClick = { open = false; onReply() },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.delete_for_everyone), color = Berry) },
                        leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = Berry) },
                        onClick = { open = false; askDelete = true },
                    )
                }
            }
        }
        if (askDelete) DeleteDialog({ askDelete = false }, onDelete)
        return
    }
    val bg = if (mine) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg = if (mine) Color.White else MaterialTheme.colorScheme.onSurface
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Box {
            Column(
                Modifier
                    .widthIn(max = 300.dp)
                    .clip(
                        RoundedCornerShape(
                            topStart = 18.dp, topEnd = 18.dp,
                            bottomStart = if (mine) 18.dp else 4.dp,
                            bottomEnd = if (mine) 4.dp else 18.dp,
                        ),
                    )
                    .background(bg)
                    .combinedClickable(onClick = { open = true }, onLongClick = { open = true })
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                if (quoted != null) {
                    Row(
                        Modifier
                            .padding(bottom = 4.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(fg.copy(alpha = 0.12f))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Column {
                            Text(
                                if (quoted.from == Prefs.myId) stringResource(R.string.you) else peerName,
                                color = fg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            )
                            Text(Notifier.preview(quoted.kind, quoted.body), color = fg.copy(alpha = 0.85f), fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Text(m.body, color = fg, fontSize = 16.sp)
                Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    if (m.editedAt > 0) Text(stringResource(R.string.edited) + " · ", color = fg.copy(alpha = 0.7f), fontSize = 11.sp)
                    Text(
                        DateUtils.formatDateTime(LocalContext.current, m.createdAt, DateUtils.FORMAT_SHOW_TIME),
                        color = fg.copy(alpha = 0.7f), fontSize = 11.sp,
                    )
                    if (mine) {
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            when {
                                m.failed -> Icons.Rounded.ErrorOutline
                                m.pending -> Icons.Rounded.Schedule
                                m.read -> Icons.Rounded.DoneAll
                                else -> Icons.Rounded.Done
                            },
                            null,
                            Modifier.size(14.dp),
                            tint = if (m.read) Color.White else fg.copy(alpha = 0.7f),
                        )
                    }
                }
            }
            DropdownMenu(open, { open = false }) {
                if (!m.pending) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.reply)) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Reply, null) },
                        onClick = { open = false; onReply() },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.copy)) },
                    leadingIcon = { Icon(Icons.Rounded.ContentCopy, null) },
                    onClick = { open = false; onCopy() },
                )
                if (mine && !m.pending) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.edit)) },
                        leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                        onClick = { open = false; onEdit() },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.delete_for_everyone), color = Berry) },
                    leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = Berry) },
                    onClick = { open = false; askDelete = true },
                )
            }
        }
    }
    if (askDelete) DeleteDialog({ askDelete = false }, onDelete)
}

@Composable
internal fun DeleteDialog(close: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(R.string.delete_question)) },
        text = { Text(stringResource(R.string.delete_explain)) },
        confirmButton = { TextButton(onClick = { close(); onDelete() }) { Text(stringResource(R.string.delete), color = Berry) } },
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}


/** The Saved Messages picture: a bookmark instead of a cat. */
@Composable
fun SavedAvatar(size: androidx.compose.ui.unit.Dp) {
    Box(
        Modifier
            .size(size)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(MaterialTheme.colorScheme.primary),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Rounded.Bookmark, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(size * 0.55f))
    }
}

/** "12.3 MB of 200 MB" with a thin bar that turns red near the end. */
@Composable
private fun SavedSpace(used: Long, quota: Long) {
    val frac = if (quota > 0) (used.toFloat() / quota).coerceIn(0f, 1f) else 0f
    Column(Modifier.width(160.dp)) {
        Text(
            stringResource(R.string.saved_space, app.callmeow.net.DataUsage.format(used), app.callmeow.net.DataUsage.format(quota)),
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(3.dp))
        androidx.compose.material3.LinearProgressIndicator(
            progress = { frac },
            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
            color = if (frac > 0.9f) Berry else MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
        )
    }
}
