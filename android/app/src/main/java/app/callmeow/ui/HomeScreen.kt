package app.callmeow.ui

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallMade
import androidx.compose.material.icons.rounded.CallMissed
import androidx.compose.material.icons.rounded.CallReceived
import androidx.compose.material.icons.rounded.Pets
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.callmeow.BuildConfig
import app.callmeow.MainActivity
import app.callmeow.R
import app.callmeow.net.Api
import app.callmeow.net.ApiError
import app.callmeow.net.CallLog
import app.callmeow.net.Friend
import app.callmeow.net.Prefs
import app.callmeow.net.Socket
import app.callmeow.net.Store
import app.callmeow.net.User
import app.callmeow.net.Notifier
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    openChat: (Long) -> Unit,
    openRequests: () -> Unit,
    openSettings: () -> Unit,
    call: (User, Boolean) -> Unit,
    activity: MainActivity,
) {
    val friends by Store.friends.collectAsState()
    val requests by Store.requests.collectAsState()
    val connected by Socket.connected.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    var update by remember { mutableStateOf("") }
    val muteAll by Store.muteAllUntil.collectAsState()
    var muteDialog by remember { mutableStateOf(false) }
    var newGroup by remember { mutableStateOf(false) }
    val openRooms by app.callmeow.call.RoomManager.open.collectAsState()
    val roomUi by app.callmeow.call.RoomManager.ui.collectAsState()
    val scope = rememberCoroutineScope()
    val mutedNow = muteAll > System.currentTimeMillis()

    LaunchedEffect(Unit) {
        app.callmeow.call.RoomManager.refreshOpen()
        Store.refresh()
        runCatching {
            val info = Api.obj("/api/app")
            val v = info.optString("apk_version").removePrefix("v")
            if (v.isNotEmpty() && newer(v, BuildConfig.VERSION_NAME)) update = info.optString("apk_url")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Pets, null, tint = MaterialTheme.colorScheme.primary)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.app_name), fontWeight = FontWeight.Bold)
                    }
                },
                actions = {
                    IconButton(onClick = {
                        if (mutedNow) scope.launch { runCatching { Store.mute(0, 0) } } else muteDialog = true
                    }) {
                        Icon(
                            if (mutedNow) Icons.Rounded.NotificationsOff else Icons.Rounded.Notifications,
                            stringResource(if (mutedNow) R.string.unmute else R.string.mute_all),
                            tint = if (mutedNow) Berry else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    IconButton(onClick = { newGroup = true }) {
                        Icon(Icons.Rounded.Groups, stringResource(R.string.new_group_call))
                    }
                    IconButton(onClick = openRequests) {
                        BadgedBox(badge = { if (requests.isNotEmpty()) Badge { Text(requests.size.toString()) } }) {
                            Icon(Icons.Rounded.People, stringResource(R.string.requests))
                        }
                    }
                    IconButton(onClick = openSettings) { Icon(Icons.Rounded.Settings, stringResource(R.string.settings)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
        floatingActionButton = {
            if (tab == 0) {
                ExtendedFloatingActionButton(
                    onClick = { adding = true },
                    icon = { Icon(Icons.Rounded.PersonAdd, null) },
                    text = { Text(stringResource(R.string.add_friend)) },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                )
            }
        },
    ) { pad ->
        Column(Modifier.padding(pad)) {
            if (!connected) Banner(stringResource(R.string.connecting_server))
            if (mutedNow) {
                Banner(
                    if (muteAll >= (1L shl 61)) stringResource(R.string.mute_all_forever)
                    else stringResource(R.string.mute_all_until, shortTime(muteAll)),
                ) { scope.launch { runCatching { Store.mute(0, 0) } } }
            }
            if (update.isNotEmpty()) {
                Banner(stringResource(R.string.update_available)) { activity.openUrl(Api.base() + update) }
            }
            if (requests.isNotEmpty()) {
                Banner(stringResource(R.string.pending_requests, requests.size), onClick = openRequests)
            }
            // group calls still going that I can join (again)
            if (roomUi.state == app.callmeow.call.RoomState.Idle || roomUi.state == app.callmeow.call.RoomState.Ended) {
                openRooms.values.filter { r -> r.members.isNotEmpty() && r.members.none { it.user.id == app.callmeow.net.Prefs.myId } }.forEach { r ->
                    Banner(stringResource(R.string.group_call_going, r.members.joinToString(", ") { it.user.display })) {
                        activity.withCallPermissions(r.video) { app.callmeow.call.RoomManager.join(r) }
                    }
                }
            }
            TabRow(selectedTabIndex = tab, containerColor = MaterialTheme.colorScheme.background) {
                Tab(tab == 0, { tab = 0 }, text = { Text(stringResource(R.string.chats)) })
                Tab(tab == 1, { tab = 1; Store.refreshCalls() }, text = { Text(stringResource(R.string.calls)) })
            }
            if (tab == 0) ChatList(friends, openChat) else CallList(friends, call)
        }
    }

    if (adding) AddFriendDialog { adding = false }
    if (newGroup) {
        app.callmeow.call.FriendPicker(
            title = stringResource(R.string.new_group_call),
            confirm = stringResource(R.string.invite),
            limit = 15,
            withMode = true,
            onDismiss = { newGroup = false },
        ) { ids, video ->
            newGroup = false
            activity.withCallPermissions(video) { app.callmeow.call.RoomManager.create(ids, video) }
        }
    }
    if (muteDialog) {
        MuteDialog(stringResource(R.string.mute_all), { muteDialog = false }) { until ->
            scope.launch { runCatching { Store.mute(0, until) } }
        }
    }
}

/** Pick how long to mute: 1 hour, 8 hours, or until turned back on (-1). */
@Composable
fun MuteDialog(title: String, close: () -> Unit, pick: (Long) -> Unit) {
    AlertDialog(
        onDismissRequest = close,
        icon = { Icon(Icons.Rounded.NotificationsOff, null, tint = MaterialTheme.colorScheme.primary) },
        title = { Text(title) },
        text = {
            Column {
                Text(stringResource(R.string.mute_explain), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                listOf(
                    R.string.mute_1h to System.currentTimeMillis() + 3_600_000L,
                    R.string.mute_8h to System.currentTimeMillis() + 8 * 3_600_000L,
                    R.string.mute_forever to -1L,
                ).forEach { (label, until) ->
                    Text(
                        stringResource(label),
                        fontSize = 16.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { close(); pick(until) }
                            .padding(vertical = 12.dp, horizontal = 8.dp),
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}

/** True when version a is newer than b ("0.2.0" > "0.1.9"). */
private fun newer(a: String, b: String): Boolean {
    fun parts(s: String) = s.split('.', '-').map { it.toIntOrNull() ?: 0 }
    val x = parts(a)
    val y = parts(b)
    for (i in 0 until maxOf(x.size, y.size)) {
        val d = (x.getOrElse(i) { 0 }) - (y.getOrElse(i) { 0 })
        if (d != 0) return d > 0
    }
    return false
}

@Composable
fun Banner(text: String, onClick: (() -> Unit)? = null) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.primaryContainer)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(text, color = MaterialTheme.colorScheme.onPrimaryContainer, fontSize = 14.sp)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatList(friends: List<Friend>, openChat: (Long) -> Unit) {
    val scope = rememberCoroutineScope()
    var menuFor by remember { mutableStateOf<Long?>(null) }
    var muteFor by remember { mutableStateOf<Friend?>(null) }
    muteFor?.let { f ->
        MuteDialog(stringResource(R.string.mute_chat_title, f.user.display), { muteFor = null }) { until ->
            scope.launch { runCatching { Store.mute(f.user.id, until) } }
        }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        // Saved Messages (0.8.0), always first
        item(key = "saved") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { openChat(app.callmeow.net.Prefs.myId) }
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SavedAvatar(52.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.saved_messages), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(stringResource(R.string.saved_messages_hint), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp, maxLines = 1)
                }
            }
        }
        if (friends.isEmpty()) item(key = "empty") { Empty(stringResource(R.string.no_friends)) }
        items(friends, key = { it.user.id }) { f ->
            Box {
            DropdownMenu(menuFor == f.user.id, { menuFor = null }) {
                if (f.muted) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.unmute)) },
                        leadingIcon = { Icon(Icons.Rounded.Notifications, null) },
                        onClick = { menuFor = null; scope.launch { runCatching { Store.mute(f.user.id, 0) } } },
                    )
                } else {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.mute)) },
                        leadingIcon = { Icon(Icons.Rounded.NotificationsOff, null) },
                        onClick = { menuFor = null; muteFor = f },
                    )
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .combinedClickable(onClick = { openChat(f.user.id) }, onLongClick = { menuFor = f.user.id })
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CatAvatar(f.user.id, 52.dp, online = f.user.online)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            f.user.display, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                        )
                        if (f.muted) {
                            Spacer(Modifier.width(4.dp))
                            Icon(Icons.Rounded.NotificationsOff, stringResource(R.string.muted), Modifier.size(15.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    val typing by Store.typing.collectAsState()
                    val isTyping = (typing[f.user.id] ?: 0) > System.currentTimeMillis()
                    Text(
                        when {
                            f.blocked -> stringResource(R.string.blocked)
                            isTyping -> stringResource(R.string.typing)
                            else -> Notifier.preview(f.lastKind, f.lastMessage)
                        },
                        color = if (isTyping) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 14.sp,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    if (f.lastAt > 0) Text(shortTime(f.lastAt), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (f.unread > 0) {
                        Spacer(Modifier.height(4.dp))
                        Box(
                            Modifier
                                .clip(CircleShape)
                                .background(if (f.muted) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary)
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                        ) { Text(f.unread.toString(), color = MaterialTheme.colorScheme.onPrimary, fontSize = 12.sp) }
                    }
                }
            }
            }
        }
        item { Spacer(Modifier.height(96.dp)) }
    }
}

@Composable
private fun CallList(friends: List<Friend>, call: (User, Boolean) -> Unit) {
    val calls by Store.calls.collectAsState()
    LaunchedEffect(Unit) { Store.refreshCalls() }
    if (calls.isEmpty()) {
        Empty(stringResource(R.string.no_calls))
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(calls, key = { it.id }) { c ->
            val out = c.caller == Prefs.myId
            val peerId = if (out) c.callee else c.caller
            val peer = friends.firstOrNull { it.user.id == peerId }?.user
            val missed = !out && (c.status == "missed" || c.status == "rejected")
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CatAvatar(peerId, 46.dp)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        peer?.display ?: stringResource(R.string.unknown),
                        fontWeight = FontWeight.SemiBold,
                        color = if (missed) Berry else MaterialTheme.colorScheme.onSurface,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            when {
                                missed -> Icons.Rounded.CallMissed
                                out -> Icons.Rounded.CallMade
                                else -> Icons.Rounded.CallReceived
                            },
                            null,
                            Modifier.size(15.dp),
                            tint = if (missed) Berry else Mint,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(callLine(c), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (peer != null) {
                    IconButton(onClick = { call(peer, c.video) }) {
                        Icon(if (c.video) Icons.Rounded.Videocam else Icons.Rounded.Call, null, tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
    }
}

@Composable
private fun callLine(c: CallLog): String {
    val t = shortTime(c.startedAt)
    if (c.answeredAt > 0 && c.endedAt > c.answeredAt) {
        val sec = (c.endedAt - c.answeredAt) / 1000
        return "$t · %d:%02d".format(sec / 60, sec % 60)
    }
    return t
}

@Composable
fun Empty(text: String) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CatAvatar(3, 96.dp)
        Spacer(Modifier.height(16.dp))
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 15.sp)
    }
}

@Composable
fun shortTime(ms: Long): String {
    val ctx = LocalContext.current
    return if (DateUtils.isToday(ms)) DateUtils.formatDateTime(ctx, ms, DateUtils.FORMAT_SHOW_TIME)
    else DateUtils.formatDateTime(ctx, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
}

@Composable
private fun AddFriendDialog(close: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var phone by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = close,
        icon = { Icon(Icons.Rounded.Pets, null, tint = MaterialTheme.colorScheme.primary) },
        title = { Text(stringResource(R.string.add_friend)) },
        text = {
            Column {
                Text(stringResource(R.string.add_friend_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(12.dp))
                if (!sent) {
                    OutlinedTextField(
                        phone, { phone = it }, singleLine = true,
                        label = { Text(stringResource(R.string.phone_number)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                        shape = RoundedCornerShape(14.dp),
                    )
                }
                if (msg.isNotEmpty()) Text(msg, modifier = Modifier.padding(top = 10.dp), color = if (sent) Mint else MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && (sent || phone.isNotBlank()),
                onClick = {
                    if (sent) {
                        close()
                        return@TextButton
                    }
                    busy = true
                    scope.launch {
                        try {
                            val nowFriends = Store.addFriend(phone)
                            sent = true
                            msg = ctx.getString(if (nowFriends) R.string.now_friends else R.string.request_sent)
                        } catch (e: Exception) {
                            msg = ctx.getString(
                                when ((e as? ApiError)?.code) {
                                    "not_found" -> R.string.err_not_found
                                    "self" -> R.string.err_self
                                    "already_friends" -> R.string.err_already_friends
                                    null -> R.string.err_server_unreachable
                                    else -> R.string.err_generic
                                },
                            )
                        } finally {
                            busy = false
                        }
                    }
                },
            ) { Text(stringResource(if (sent) R.string.done else R.string.send_request)) }
        },
        dismissButton = { if (!sent) TextButton(onClick = close) { Text(stringResource(R.string.cancel)) } },
    )
}
