package app.callmeow.call

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.VolumeDown
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import app.callmeow.R
import app.callmeow.net.Prefs
import app.callmeow.net.Store
import app.callmeow.net.User
import app.callmeow.ui.Berry
import app.callmeow.ui.CatAvatar
import app.callmeow.ui.MeowTheme
import app.callmeow.ui.Mint
import kotlin.math.ceil
import kotlin.math.min
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

/** The group call screen (0.7.0). */
class RoomActivity : AppCompatActivity() {

    private var afterPermission: (() -> Unit)? = null
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val ok = res[Manifest.permission.RECORD_AUDIO] != false
        val action = afterPermission
        afterPermission = null
        if (ok) action?.invoke() else if (RoomManager.ui.value.state == RoomState.Incoming) RoomManager.decline() else RoomManager.leave()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        handle(intent)
        setContent { MeowTheme { RoomScreen(onAccept = { acceptWithPermission() }) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_ACCEPT, false) == true) acceptWithPermission()
    }

    private fun acceptWithPermission() {
        ensurePermissions(RoomManager.ui.value.video) { RoomManager.accept() }
    }

    private fun ensurePermissions(video: Boolean, then: () -> Unit) {
        val need = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (video) add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) then() else {
            afterPermission = then
            permissions.launch(need.toTypedArray())
        }
    }

    companion object {
        const val EXTRA_ACCEPT = "accept"
    }
}

/** One person on screen. */
private data class Tile(val user: User, val me: Boolean, val mic: Boolean, val cam: Boolean, val track: VideoTrack?)

@Composable
private fun RoomScreen(onAccept: () -> Unit) {
    val s by RoomManager.ui.collectAsState()
    val local by RoomManager.localVideo.collectAsState()
    val remote by RoomManager.remoteVideo.collectAsState()
    val activity = LocalContext.current as? RoomActivity
    var adding by remember { mutableStateOf(false) }

    LaunchedEffect(s.state) {
        if (s.state == RoomState.Idle) activity?.finish()
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF2B1D12), Color(0xFF120D09)))),
    ) {
        if (s.state == RoomState.Incoming) {
            IncomingRoom(s, onAccept)
            return@Box
        }
        val room = s.room
        val me = Prefs.myId
        val tiles = buildList {
            room?.members?.forEach { m ->
                if (m.user.id == me) return@forEach
                add(Tile(m.user, false, m.mic, m.cam, remote[m.user.id]))
            }
            val meUser = room?.members?.firstOrNull { it.user.id == me }?.user ?: User(me, "", "", "", true, 0)
            add(Tile(meUser, true, !s.muted, s.camOn && local != null, local))
        }
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
        ) {
            Header(s, tiles.size) { adding = true }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp),
            ) {
                Stage(tiles, s, room?.creator ?: 0)
            }
            Controls(s)
        }
    }

    if (adding) {
        val room = s.room
        val inRoom = room?.members?.map { it.user.id }?.toSet().orEmpty()
        val pending = room?.invited.orEmpty() - room?.declined.orEmpty() - inRoom
        FriendPicker(
            title = stringResource(R.string.add_people),
            confirm = stringResource(R.string.invite),
            exclude = inRoom + Prefs.myId,
            already = pending,
            limit = (room?.max ?: 8) - inRoom.size,
            onDismiss = { adding = false },
        ) { ids, _ ->
            adding = false
            RoomManager.invite(ids)
        }
    }
}

@Composable
private fun Header(s: RoomUi, count: Int, add: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.group_call), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(
                when {
                    s.state == RoomState.Ended -> stringResource(R.string.call_ended)
                    s.reconnecting -> stringResource(R.string.reconnecting)
                    s.state == RoomState.Joining -> stringResource(R.string.connecting)
                    count <= 1 -> stringResource(R.string.waiting_for_others)
                    else -> stringResource(R.string.people_in_call, count, s.room?.max ?: 8)
                },
                color = Color.White.copy(alpha = 0.7f), fontSize = 13.sp,
            )
        }
        if (s.state != RoomState.Ended && count < (s.room?.max ?: 8)) {
            SmallButton(Icons.Rounded.PersonAdd, false, add)
        }
    }
}

/**
 * Lays the tiles out for the number of people: alone, full screen; two, the other person full
 * with me small in the corner; more, the main person big with everyone else in a strip (tap one
 * to make them big), or everyone the same size in a grid that fills the screen.
 */
@Composable
private fun Stage(tiles: List<Tile>, s: RoomUi, creator: Long) {
    val others = tiles.filter { !it.me }
    val mine = tiles.first { it.me }
    when {
        others.isEmpty() -> TileView(mine, Modifier.fillMaxSize(), big = true)
        s.grid -> Grid(tiles)
        others.size == 1 && s.pinned == 0L -> Box(Modifier.fillMaxSize()) {
            TileView(others[0], Modifier.fillMaxSize(), big = true)
            TileView(
                mine,
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
                    .size(104.dp, 148.dp),
                overlay = true,
            ) { RoomManager.pin(mine.user.id) }
        }
        else -> {
            val main = tiles.firstOrNull { it.user.id == s.pinned }
                ?: others.firstOrNull { it.user.id == creator }
                ?: others.first()
            val rest = tiles.filter { it !== main }
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TileView(main, Modifier.weight(1f).fillMaxWidth(), big = true, pinned = s.pinned == main.user.id) { RoomManager.pin(main.user.id) }
                LazyRow(Modifier.fillMaxWidth().height(132.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(rest, key = { it.user.id }) { t ->
                        TileView(t, Modifier.fillMaxHeight().aspectRatio(0.75f)) { RoomManager.pin(t.user.id) }
                    }
                }
            }
        }
    }
}

/** Everyone the same size, as big as the screen allows. */
@Composable
private fun Grid(tiles: List<Tile>) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val n = tiles.size
        val landscape = maxWidth > maxHeight
        // pick the column count whose tiles come out closest to the camera's shape
        val cols = (1..n).minBy { c ->
            val rows = ceil(n / c.toFloat())
            val w = maxWidth.value / c
            val h = maxHeight.value / rows
            val ratio = w / h
            val want = if (landscape) 1.33f else 0.75f
            kotlin.math.abs(kotlin.math.ln(ratio / want)) + (rows * c - n) * 0.05f
        }
        val rows = ceil(n / cols.toFloat()).toInt()
        val tileW = (maxWidth - 6.dp * (cols - 1)) / cols
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (r in 0 until rows) {
                val row = tiles.drop(r * cols).take(cols)
                Row(
                    Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                ) {
                    row.forEach { t ->
                        TileView(t, Modifier.fillMaxHeight().width(tileW)) { RoomManager.pin(t.user.id) }
                    }
                }
            }
        }
    }
}

@Composable
private fun TileView(t: Tile, modifier: Modifier, big: Boolean = false, pinned: Boolean = false, overlay: Boolean = false, onTap: (() -> Unit)? = null) {
    Box(
        modifier
            .clip(RoundedCornerShape(if (big) 20.dp else 14.dp))
            .background(Color.White.copy(alpha = 0.06f))
            .then(if (pinned) Modifier.border(2.dp, Mint, RoundedCornerShape(20.dp)) else Modifier)
            .then(if (onTap != null) Modifier.clickable(onClick = onTap) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        if (t.cam && t.track != null) {
            TileVideo(t.track, mirror = t.me, overlay = overlay, modifier = Modifier.fillMaxSize())
        } else {
            BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CatAvatar(seed = t.user.id, size = min(maxWidth.value, maxHeight.value).times(0.42f).dp)
            }
        }
        Row(
            Modifier
                .align(Alignment.BottomStart)
                .padding(8.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!t.mic) {
                Icon(Icons.Rounded.MicOff, null, tint = Berry, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
            }
            if (pinned) {
                Icon(Icons.Rounded.PushPin, null, tint = Color.White, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(
                if (t.me) stringResource(R.string.you) else t.user.display,
                color = Color.White, fontSize = if (big) 14.sp else 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Controls(s: RoomUi) {
    if (s.state == RoomState.Ended) {
        Spacer(Modifier.height(96.dp))
        return
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SmallButton(if (s.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, s.muted) { RoomManager.toggleMute() }
        SmallButton(if (s.camOn) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff, !s.camOn) { RoomManager.toggleCamera() }
        if (s.camOn) SmallButton(Icons.Rounded.Cameraswitch, false) { RoomManager.switchCamera() }
        SmallButton(if (s.speaker) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeDown, s.speaker) { RoomManager.toggleSpeaker() }
        SmallButton(if (s.grid) Icons.Rounded.ViewAgenda else Icons.Rounded.GridView, false) { RoomManager.toggleGrid() }
        Box(
            Modifier
                .size(60.dp)
                .clip(CircleShape)
                .background(Berry)
                .clickable { RoomManager.leave() },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Rounded.CallEnd, stringResource(R.string.leave), tint = Color.White, modifier = Modifier.size(28.dp)) }
    }
}

@Composable
private fun IncomingRoom(s: RoomUi, onAccept: () -> Unit) {
    val room = s.room
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(Modifier.height(64.dp))
        CatAvatar(seed = s.from?.id ?: 0, size = 132.dp)
        Spacer(Modifier.height(24.dp))
        Text(s.from?.display ?: "", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(
            stringResource(if (s.video) R.string.incoming_group_video else R.string.incoming_group_voice),
            color = Color.White.copy(alpha = 0.7f), fontSize = 15.sp,
        )
        val names = room?.members?.map { it.user.display }.orEmpty()
        if (names.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(
                stringResource(R.string.in_call_now, names.joinToString("، ")),
                color = Color.White.copy(alpha = 0.55f), fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            BigButton(Icons.Rounded.CallEnd, Berry, stringResource(R.string.decline)) { RoomManager.decline() }
            BigButton(if (s.video) Icons.Rounded.Videocam else Icons.Rounded.Call, Mint, stringResource(R.string.join)) { onAccept() }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun BigButton(icon: ImageVector, color: Color, label: String, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(72.dp).clip(CircleShape).background(color).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, label, tint = Color.White, modifier = Modifier.size(32.dp)) }
        Spacer(Modifier.height(8.dp))
        Text(label, color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp)
    }
}

@Composable
private fun SmallButton(icon: ImageVector, active: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(50.dp)
            .clip(CircleShape)
            .background(if (active) Color.White else Color.White.copy(alpha = 0.14f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (active) Color(0xFF2B1D12) else Color.White, modifier = Modifier.size(24.dp)) }
}

@Composable
private fun TileVideo(track: VideoTrack, mirror: Boolean, modifier: Modifier, overlay: Boolean = false) {
    val view = remember { mutableStateOf<SurfaceViewRenderer?>(null) }
    AndroidView(
        modifier = modifier,
        factory = { c ->
            SurfaceViewRenderer(c).apply {
                init(CallManager.egl.eglBaseContext, null)
                setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                setEnableHardwareScaler(true)
                setMirror(mirror)
                if (overlay) setZOrderMediaOverlay(true)
                view.value = this
            }
        },
        onRelease = { it.release() },
    )
    DisposableEffect(track, view.value) {
        val v = view.value
        if (v != null) runCatching { track.addSink(v) }
        onDispose { if (v != null) runCatching { track.removeSink(v) } }
    }
}

/**
 * Pick friends for a group call. [already] are invited and still deciding (shown ticked, can't
 * be picked again); [limit] is how many more fit. The callback gets the picks and whether video
 * was chosen ([withMode] shows separate voice and video buttons).
 */
@Composable
fun FriendPicker(
    title: String,
    confirm: String,
    exclude: Set<Long> = emptySet(),
    already: Set<Long> = emptySet(),
    limit: Int,
    withMode: Boolean = false,
    onDismiss: () -> Unit,
    onPick: (List<Long>, Boolean) -> Unit,
) {
    val friends by Store.friends.collectAsState()
    val list = friends.filter { !it.blocked && it.user.id !in exclude }
    val picked = remember { mutableStateListOf<Long>() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                if (list.isEmpty()) Text(stringResource(R.string.no_friends))
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    items(list, key = { it.user.id }) { f ->
                        val id = f.user.id
                        val isAlready = id in already
                        val full = picked.size >= limit && id !in picked
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !isAlready && !full) { if (id in picked) picked.remove(id) else picked.add(id) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CatAvatar(seed = id, size = 36.dp, online = f.user.online)
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(f.user.display, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (isAlready) Text(stringResource(R.string.invited), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Checkbox(checked = isAlready || id in picked, onCheckedChange = null, enabled = !isAlready && !full)
                        }
                    }
                }
                if (picked.size >= limit && limit > 0) {
                    Text(stringResource(R.string.group_full_hint, limit), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        confirmButton = {
            if (withMode) {
                Row {
                    TextButton(enabled = picked.isNotEmpty(), onClick = { onPick(picked.toList(), false) }) {
                        Icon(Icons.Rounded.Call, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.voice))
                    }
                    TextButton(enabled = picked.isNotEmpty(), onClick = { onPick(picked.toList(), true) }) {
                        Icon(Icons.Rounded.Videocam, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(stringResource(R.string.video))
                    }
                }
            } else {
                TextButton(enabled = picked.isNotEmpty(), onClick = { onPick(picked.toList(), false) }) { Text(confirm) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
