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
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material.icons.rounded.VolumeDown
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import app.callmeow.R
import app.callmeow.ui.Berry
import app.callmeow.ui.CatAvatar
import app.callmeow.ui.MeowTheme
import app.callmeow.ui.Mint
import kotlinx.coroutines.delay
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

class CallActivity : AppCompatActivity() {

    private var afterPermission: (() -> Unit)? = null
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val ok = res[Manifest.permission.RECORD_AUDIO] != false
        val action = afterPermission
        afterPermission = null
        if (ok) action?.invoke() else {
            if (CallManager.ui.value.state == CallState.Incoming) CallManager.reject() else CallManager.hangup()
        }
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
        setContent { MeowTheme { CallScreen(onAccept = { acceptWithPermission() }) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_ACCEPT, false) == true) acceptWithPermission()
        else if (CallManager.ui.value.state == CallState.Outgoing) ensurePermissions(CallManager.ui.value.video) {}
    }

    private fun acceptWithPermission() {
        ensurePermissions(CallManager.ui.value.video) { CallManager.accept() }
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

@Composable
private fun CallScreen(onAccept: () -> Unit) {
    val s by CallManager.ui.collectAsState()
    val local by CallManager.localVideo.collectAsState()
    val remote by CallManager.remoteVideo.collectAsState()
    val activity = androidx.compose.ui.platform.LocalContext.current as? CallActivity

    LaunchedEffect(s.state) {
        if (s.state == CallState.Idle) activity?.finish()
    }

    val showRemoteVideo = s.video && remote != null && s.remoteCamOn && s.state == CallState.Active
    Box(
        Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF2B1D12), Color(0xFF120D09)))),
    ) {
        if (showRemoteVideo) VideoView(remote, mirror = false, modifier = Modifier.fillMaxSize())

        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!showRemoteVideo) {
                Spacer(Modifier.height(64.dp))
                Pulse(active = s.state == CallState.Incoming || s.state == CallState.Outgoing) {
                    CatAvatar(seed = s.peer?.id ?: 0, size = 132.dp)
                }
                Spacer(Modifier.height(24.dp))
            }
            Text(s.peer?.display ?: "", color = Color.White, fontSize = if (showRemoteVideo) 20.sp else 28.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text(statusText(s), color = Color.White.copy(alpha = 0.7f), fontSize = 15.sp)
            if (s.state == CallState.Active && s.rttMs >= 0) {
                Text(
                    "${s.rttMs} ms" + if (s.route.isNotEmpty()) " · ${s.route}" else "",
                    color = Color.White.copy(alpha = 0.45f),
                    fontSize = 12.sp,
                )
            }
            if (s.state == CallState.Active && (s.bytesUp > 0 || s.bytesDown > 0)) {
                // data this call has used so far
                Text(
                    "\u2191 ${app.callmeow.net.DataUsage.format(s.bytesUp)}   \u2193 ${app.callmeow.net.DataUsage.format(s.bytesDown)}",
                    color = Color.White.copy(alpha = 0.45f),
                    fontSize = 12.sp,
                )
            }
            Spacer(Modifier.weight(1f))

            when (s.state) {
                CallState.Incoming -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    RoundButton(Icons.Rounded.CallEnd, Berry, stringResource(R.string.decline)) { CallManager.reject() }
                    RoundButton(if (s.video) Icons.Rounded.Videocam else Icons.Rounded.Call, Mint, stringResource(R.string.accept)) { onAccept() }
                }
                CallState.Ended -> {}
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        SmallButton(if (s.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic, s.muted) { CallManager.toggleMute() }
                        SmallButton(if (s.speaker) Icons.Rounded.VolumeUp else Icons.Rounded.VolumeDown, s.speaker) { CallManager.toggleSpeaker() }
                        if (s.video) {
                            SmallButton(if (s.camOn) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff, !s.camOn) { CallManager.toggleCamera() }
                            SmallButton(Icons.Rounded.Cameraswitch, false) { CallManager.switchCamera() }
                        }
                    }
                    Spacer(Modifier.height(28.dp))
                    RoundButton(Icons.Rounded.CallEnd, Berry, null) { CallManager.hangup() }
                }
            }
            Spacer(Modifier.height(16.dp))
        }

        if (s.video && local != null && s.camOn && s.state != CallState.Ended) {
            Box(
                Modifier
                    .safeDrawingPadding()
                    .padding(16.dp)
                    .align(Alignment.TopEnd)
                    .size(110.dp, 160.dp)
                    .clip(RoundedCornerShape(18.dp)),
            ) {
                VideoView(local, mirror = true, overlay = true, modifier = Modifier.fillMaxSize())
            }
        }
    }
}

@Composable
private fun statusText(s: CallUi): String {
    val now = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(s.state) {
        while (s.state == CallState.Active) {
            now.longValue = System.currentTimeMillis()
            delay(1000)
        }
    }
    return when (s.state) {
        CallState.Outgoing -> stringResource(if (s.ringing) R.string.ringing else R.string.calling)
        CallState.Incoming -> stringResource(if (s.video) R.string.incoming_video else R.string.incoming_voice)
        CallState.Connecting -> stringResource(R.string.connecting)
        CallState.Active -> if (s.reconnecting) stringResource(R.string.reconnecting) else {
            val sec = ((now.longValue - s.startedAt) / 1000).coerceAtLeast(0)
            "%d:%02d".format(sec / 60, sec % 60)
        }
        CallState.Ended -> stringResource(
            when (s.endReason) {
                "busy" -> R.string.end_busy
                "rejected" -> R.string.end_rejected
                "missed" -> R.string.end_missed
                "offline", "failed" -> R.string.end_failed
                "not_allowed" -> R.string.end_not_allowed
                else -> R.string.end_ended
            },
        )
        CallState.Idle -> ""
    }
}

@Composable
private fun Pulse(active: Boolean, content: @Composable () -> Unit) {
    val t = rememberInfiniteTransition(label = "pulse")
    val sc by t.animateFloat(1f, if (active) 1.06f else 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "s")
    Box(Modifier.scale(sc)) { content() }
}

@Composable
private fun RoundButton(icon: ImageVector, color: Color, label: String?, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(72.dp)
                .clip(CircleShape)
                .background(color)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, tint = Color.White, modifier = Modifier.size(32.dp)) }
        if (label != null) {
            Spacer(Modifier.height(8.dp))
            Text(label, color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp)
        }
    }
}

@Composable
private fun SmallButton(icon: ImageVector, active: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(56.dp)
            .clip(CircleShape)
            .background(if (active) Color.White else Color.White.copy(alpha = 0.14f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (active) Color(0xFF2B1D12) else Color.White, modifier = Modifier.size(26.dp)) }
}

@Composable
private fun VideoView(track: VideoTrack?, mirror: Boolean, modifier: Modifier, overlay: Boolean = false) {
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
        if (v != null) try { track?.addSink(v) } catch (_: Exception) {}
        onDispose {
            if (v != null) try { track?.removeSink(v) } catch (_: Exception) {}
        }
    }
}
