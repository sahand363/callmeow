package app.callmeow.call

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import app.callmeow.MeowApp
import app.callmeow.net.Api
import app.callmeow.net.MeowService
import app.callmeow.net.Notifier
import app.callmeow.net.Prefs
import app.callmeow.net.Socket
import app.callmeow.net.Store
import app.callmeow.net.User
import app.callmeow.net.json
import app.callmeow.net.objects
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.UUID
import kotlin.coroutines.resume

enum class RoomState { Idle, Incoming, Joining, Active, Ended }

data class RoomMember(val user: User, val mic: Boolean, val cam: Boolean, val joinedAt: Long)

/** A group call as the server describes it (room_state). */
data class RoomInfo(
    val id: Long,
    val creator: Long,
    val video: Boolean,
    val max: Int,
    val members: List<RoomMember>,
    val invited: Set<Long>,
    val declined: Set<Long>,
) {
    companion object {
        fun from(o: JSONObject?): RoomInfo? {
            if (o == null || o.optLong("id") == 0L) return null
            val ms = o.optJSONArray("participants")?.objects().orEmpty().map {
                RoomMember(User.from(it.optJSONObject("user")), it.optBoolean("mic", true), it.optBoolean("cam"), it.optLong("joined_at"))
            }.sortedBy { it.joinedAt }
            fun set(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.optLong(it) }.toSet()
            return RoomInfo(
                o.optLong("id"), o.optLong("creator"), o.optBoolean("video"), o.optInt("max", 8), ms,
                set(o.optJSONArray("invited")), set(o.optJSONArray("declined")),
            )
        }
    }
}

data class RoomUi(
    val state: RoomState = RoomState.Idle,
    val room: RoomInfo? = null,
    val from: User? = null, // who invited me (incoming)
    val video: Boolean = false,
    val muted: Boolean = false,
    val camOn: Boolean = false,
    val speaker: Boolean = true,
    val pinned: Long = 0, // the big tile; 0 = the creator, or whoever came first
    val grid: Boolean = false, // everyone the same size
    val reconnecting: Boolean = false,
    val endReason: String = "",
    val startedAt: Long = 0,
)

/**
 * Group calls (0.7.0). The server is the other end of a single connection: this phone sends its
 * voice and camera once and receives everyone else's. The server always makes the offers; this
 * side only answers, so there is never a clash when people come and go.
 */
@SuppressLint("StaticFieldLeak")
object RoomManager {
    private lateinit var ctx: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val ui = MutableStateFlow(RoomUi())
    /** user id -> their camera */
    val remoteVideo = MutableStateFlow<Map<Long, VideoTrack>>(emptyMap())
    val localVideo = MutableStateFlow<VideoTrack?>(null)
    /** Group calls I was invited to that are still going, to join from Home. */
    val open = MutableStateFlow<Map<Long, RoomInfo>>(emptyMap())

    private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var capturer: CameraVideoCapturer? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private val pendingIce = mutableListOf<IceCandidate>()
    private var remoteSet = false
    private var ref = ""
    private var ringJob: Job? = null
    private var resetJob: Job? = null
    private val receivers = mutableMapOf<String, Long>() // receiver id -> user id
    private var audioRouted = false // CallManager.startAudio ran for this room

    // smaller than a 1:1 call: everyone receives everyone, so keep each stream light
    private const val CAP_W = 640
    private const val CAP_H = 360
    private const val CAP_FPS = 24
    private const val MAX_KBPS = 600

    fun init(c: Context) {
        ctx = c.applicationContext
    }

    val busy: Boolean get() = ui.value.state == RoomState.Joining || ui.value.state == RoomState.Active || ui.value.state == RoomState.Incoming
    val inRoom: Boolean get() = ui.value.state == RoomState.Joining || ui.value.state == RoomState.Active

    // ---------------------------------------------------------------- user actions

    /** Starts a group call with these friends (more can be added later). */
    fun create(friends: List<Long>, video: Boolean) {
        if (busy || CallManager.busy) return
        resetJob?.cancel()
        ref = UUID.randomUUID().toString()
        ui.value = RoomUi(state = RoomState.Joining, video = video, camOn = video, speaker = true)
        openScreen()
        if (!Socket.send(json("type" to "room_create", "ref" to ref, "video" to video, "invite" to JSONArray(friends)))) {
            end("offline")
        }
    }

    /** Joins (or joins again) a call I was invited to. */
    fun join(room: RoomInfo) {
        if (inRoom || CallManager.busy) return
        resetJob?.cancel()
        ringJob?.cancel()
        Ringer.stop()
        Notifier.cancelRoom()
        ui.value = RoomUi(state = RoomState.Joining, room = room, video = room.video, camOn = room.video, speaker = true)
        openScreen()
        scope.launch { connect(room.id) }
    }

    fun accept() {
        val r = ui.value.room ?: return
        if (ui.value.state != RoomState.Incoming) return
        ui.value = ui.value.copy(state = RoomState.Idle)
        join(r)
    }

    fun decline() {
        val r = ui.value.room
        if (ui.value.state != RoomState.Incoming || r == null) return
        Socket.send(json("type" to "room_decline", "room_id" to r.id))
        ringJob?.cancel()
        Ringer.stop()
        Notifier.cancelRoom()
        ui.value = RoomUi()
    }

    fun leave() {
        val r = ui.value.room
        if (r != null) Socket.send(json("type" to "room_leave", "room_id" to r.id))
        end("left")
    }

    fun invite(users: List<Long>) {
        val r = ui.value.room ?: return
        if (users.isNotEmpty()) Socket.send(json("type" to "room_invite", "room_id" to r.id, "users" to JSONArray(users)))
    }

    fun toggleMute() {
        val m = !ui.value.muted
        audioTrack?.setEnabled(!m)
        ui.update { it.copy(muted = m) }
        sendMedia()
    }

    fun toggleCamera() {
        val on = !ui.value.camOn
        if (on && videoTrack == null) {
            // a voice-only start: the camera joins now (the server renegotiates with everyone)
            ui.update { it.copy(camOn = true, video = true) }
            reconnectSoon()
            return
        }
        videoTrack?.setEnabled(on)
        try {
            if (on) capturer?.startCapture(CAP_W, CAP_H, CAP_FPS) else capturer?.stopCapture()
        } catch (_: Exception) {
        }
        ui.update { it.copy(camOn = on) }
        sendMedia()
    }

    fun switchCamera() {
        capturer?.switchCamera(null)
    }

    fun toggleSpeaker() {
        val on = !ui.value.speaker
        CallManager.setSpeaker(on)
        ui.update { it.copy(speaker = on) }
    }

    /** Makes someone the big tile (tap again to go back to the default). */
    fun pin(uid: Long) = ui.update { it.copy(pinned = if (it.pinned == uid) 0 else uid, grid = false) }

    fun toggleGrid() = ui.update { it.copy(grid = !it.grid) }

    private fun sendMedia() {
        val r = ui.value.room ?: return
        Socket.send(json("type" to "room_media", "room_id" to r.id, "mic" to !ui.value.muted, "cam" to (ui.value.camOn && videoTrack != null)))
    }

    // ---------------------------------------------------------------- server events

    fun onEvent(ev: JSONObject) {
        when (ev.optString("type")) {
            "room_created" -> if (ev.optString("ref") == ref && ui.value.state == RoomState.Joining) {
                val r = RoomInfo.from(ev.optJSONObject("room")) ?: return
                ui.update { it.copy(room = r) }
                scope.launch { connect(r.id) }
            }
            "room_error" -> {
                val mine = ev.optString("ref") == ref || ev.optLong("room_id") == ui.value.room?.id
                if (mine && inRoom) end(ev.optString("reason", "failed"))
            }
            "room_invite" -> {
                val r = RoomInfo.from(ev.optJSONObject("room")) ?: return
                open.update { it + (r.id to r) }
                if (busy || CallManager.busy) return // it stays on Home to join later
                val from = User.from(ev.optJSONObject("from"))
                resetJob?.cancel()
                ui.value = RoomUi(state = RoomState.Incoming, room = r, from = from, video = r.video, camOn = r.video)
                val silent = Store.isSilenced(from.id)
                if (!silent) Ringer.ring(ctx)
                Notifier.incomingRoom(from.display, r.video, silent)
                if (MeowApp.inForeground && !silent) openScreen()
                ringJob?.cancel()
                ringJob = scope.launch {
                    delay(45_000)
                    if (ui.value.state == RoomState.Incoming && ui.value.room?.id == r.id) {
                        Ringer.stop()
                        Notifier.cancelRoom()
                        Notifier.missedRoom(from.display)
                        ui.value = RoomUi()
                    }
                }
            }
            "room_state" -> {
                val r = RoomInfo.from(ev.optJSONObject("room")) ?: return
                val meIn = r.members.any { it.user.id == Prefs.myId }
                open.update { if (r.members.isEmpty()) it - r.id else it + (r.id to r) }
                if (ui.value.room?.id == r.id) {
                    ui.update { it.copy(room = r) }
                    // someone left: forget their camera
                    val ids = r.members.map { it.user.id }.toSet()
                    remoteVideo.update { m -> m.filterKeys { it in ids } }
                }
                if (!meIn && ui.value.state == RoomState.Incoming && ui.value.room?.id == r.id && r.members.isEmpty()) {
                    // everyone left before I answered
                    ringJob?.cancel(); Ringer.stop(); Notifier.cancelRoom(); ui.value = RoomUi()
                }
            }
            "room_closed" -> {
                val id = ev.optLong("room_id")
                open.update { it - id }
                if (ui.value.room?.id == id) {
                    if (ui.value.state == RoomState.Incoming) {
                        ringJob?.cancel(); Ringer.stop(); Notifier.cancelRoom(); ui.value = RoomUi()
                    } else if (inRoom) end("closed")
                }
            }
            "room_signal" -> if (ev.optLong("room_id") == ui.value.room?.id && inRoom) onSignal(ev.optJSONObject("data") ?: return)
        }
    }

    /** The socket came back: the server dropped us from the room when it went, so join again. */
    fun onReconnect() {
        if (!inRoom) {
            scope.launch { refreshOpen() }
            return
        }
        reconnectSoon()
    }

    private fun reconnectSoon() {
        val r = ui.value.room ?: return
        ui.update { it.copy(reconnecting = true) }
        scope.launch {
            releasePeer(keepRouting = true)
            connect(r.id)
        }
    }

    suspend fun refreshOpen() {
        runCatching {
            val arr = Api.arr("/api/rooms")
            open.value = (0 until arr.length()).mapNotNull { RoomInfo.from(arr.optJSONObject(it)) }.associateBy { it.id }
        }
    }

    private fun onSignal(d: JSONObject) {
        when (d.optString("kind")) {
            "offer" -> scope.launch {
                val p = pc ?: return@launch
                if (!setRemote(p, SessionDescription(SessionDescription.Type.OFFER, d.optString("sdp")))) return@launch
                val answer = create(p) ?: return@launch
                if (!setLocal(p, answer)) return@launch
                signal(json("kind" to "answer", "sdp" to answer.description))
            }
            "ice" -> {
                val c = IceCandidate(d.optString("mid"), d.optInt("index"), d.optString("candidate"))
                val p = pc
                if (p != null && remoteSet) p.addIceCandidate(c) else synchronized(pendingIce) { pendingIce.add(c) }
            }
        }
    }

    private fun signal(data: JSONObject) {
        val id = ui.value.room?.id ?: return
        Socket.send(json("type" to "room_signal", "room_id" to id, "data" to data))
    }

    // ---------------------------------------------------------------- WebRTC

    private suspend fun connect(roomId: Long) {
        if (!preparePeer()) {
            end("failed")
            return
        }
        MeowService.callMode(ctx, ui.value.video, ctx.getString(app.callmeow.R.string.group_call))
        if (!Socket.send(json("type" to "room_join", "room_id" to roomId))) {
            ui.update { it.copy(reconnecting = true) } // joins when the socket is back
        }
        sendMedia()
    }

    private suspend fun preparePeer(): Boolean {
        val ice = try {
            Api.obj("/api/ice?room=1")
        } catch (e: Exception) {
            return false
        }
        val servers = ice.optJSONArray("ice_servers")?.objects().orEmpty().map { s ->
            val urlsArr = s.optJSONArray("urls")
            val urls = if (urlsArr != null) (0 until urlsArr.length()).map { urlsArr.getString(it) } else listOf(s.optString("urls"))
            PeerConnection.IceServer.builder(urls).setUsername(s.optString("username", "")).setPassword(s.optString("credential", "")).createIceServer()
        }
        val f = CallManager.ensureFactory()
        val config = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceTransportsType = if (ice.optString("transport_policy") == "relay") PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            audioJitterBufferMaxPackets = 50
            audioJitterBufferFastAccelerate = true
        }
        remoteSet = false
        synchronized(pendingIce) { pendingIce.clear() }
        synchronized(receivers) { receivers.clear() }
        val p = f.createPeerConnection(config, observer) ?: return false
        pc = p
        audioSource = f.createAudioSource(MediaConstraints().apply {
            listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter").forEach {
                mandatory.add(MediaConstraints.KeyValuePair(it, "true"))
            }
        })
        audioTrack = f.createAudioTrack("room-audio", audioSource)
        if (!audioRouted) {
            CallManager.startAudio(true)
            audioRouted = true
        }
        CallManager.setSpeaker(ui.value.speaker)
        audioTrack?.let { t ->
            t.setEnabled(!ui.value.muted)
            val s = p.addTrack(t, listOf("me"))
            runCatching {
                val ap = s.parameters
                ap.encodings.forEach { it.bitratePriority = 4.0 }
                s.setParameters(ap)
            }
        }
        if (ui.value.video) startCamera(p)
        return true
    }

    private fun startCamera(p: PeerConnection) {
        val f = CallManager.ensureFactory()
        run {
            val en = Camera2Enumerator(ctx)
            val name = en.deviceNames.firstOrNull { en.isFrontFacing(it) } ?: en.deviceNames.firstOrNull() ?: return
            val cap = en.createCapturer(name, null) ?: return
            val helper = SurfaceTextureHelper.create("room-camera", CallManager.egl.eglBaseContext)
            val src = f.createVideoSource(false)
            cap.initialize(helper, ctx, src.capturerObserver)
            if (ui.value.camOn) runCatching { cap.startCapture(CAP_W, CAP_H, CAP_FPS) }
            capturer = cap
            textureHelper = helper
            videoSource = src
            videoTrack = f.createVideoTrack("room-video", src).also { it.setEnabled(ui.value.camOn) }
            localVideo.value = videoTrack
        }
        val sender = p.addTrack(videoTrack, listOf("me"))
        runCatching {
            val params = sender.parameters
            params.encodings.forEach {
                it.maxBitrateBps = MAX_KBPS * 1000
                it.maxFramerate = CAP_FPS
            }
            params.degradationPreference = RtpParameters.DegradationPreference.BALANCED
            sender.setParameters(params)
        }
    }

    private suspend fun create(p: PeerConnection): SessionDescription? = suspendCancellableCoroutine { cont ->
        p.createAnswer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) { if (cont.isActive) cont.resume(sdp) }
            override fun onCreateFailure(error: String?) { if (cont.isActive) cont.resume(null) }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }, MediaConstraints())
    }

    private suspend fun setLocal(p: PeerConnection, sdp: SessionDescription): Boolean = suspendCancellableCoroutine { cont ->
        p.setLocalDescription(setObserver { if (cont.isActive) cont.resume(it) }, sdp)
    }

    private suspend fun setRemote(p: PeerConnection, sdp: SessionDescription): Boolean {
        val ok = suspendCancellableCoroutine<Boolean> { cont ->
            p.setRemoteDescription(setObserver { if (cont.isActive) cont.resume(it) }, sdp)
        }
        if (ok) {
            remoteSet = true
            val queued = synchronized(pendingIce) { pendingIce.toList().also { pendingIce.clear() } }
            queued.forEach { p.addIceCandidate(it) }
        }
        return ok
    }

    private fun setObserver(done: (Boolean) -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetSuccess() = done(true)
        override fun onSetFailure(error: String?) = done(false)
    }

    private fun uidOf(streams: Array<out MediaStream>?): Long =
        streams?.firstOrNull()?.id?.removePrefix("u")?.toLongOrNull() ?: 0

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) {
            scope.launch { signal(json("kind" to "ice", "candidate" to c.sdp, "mid" to c.sdpMid, "index" to c.sdpMLineIndex)) }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            scope.launch {
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> ui.update {
                        it.copy(state = RoomState.Active, reconnecting = false, startedAt = if (it.startedAt == 0L) System.currentTimeMillis() else it.startedAt)
                    }
                    PeerConnection.PeerConnectionState.DISCONNECTED -> ui.update { it.copy(reconnecting = true) }
                    PeerConnection.PeerConnectionState.FAILED -> {
                        delay(2000)
                        if (pc?.connectionState() == PeerConnection.PeerConnectionState.FAILED && inRoom) reconnectSoon()
                    }
                    else -> {}
                }
            }
        }

        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>?) {
            val uid = uidOf(streams)
            if (uid == 0L) return
            synchronized(receivers) { receivers[receiver.id()] = uid }
            val t = receiver.track()
            if (t is VideoTrack) scope.launch { remoteVideo.update { it + (uid to t) } }
        }

        override fun onRemoveTrack(receiver: RtpReceiver) {
            val uid = synchronized(receivers) { receivers.remove(receiver.id()) } ?: return
            if (receiver.track() is VideoTrack) scope.launch { remoteVideo.update { it - uid } }
        }

        override fun onTrack(transceiver: RtpTransceiver) {}
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(d: DataChannel?) {}
        override fun onRenegotiationNeeded() {}
    }

    // ---------------------------------------------------------------- teardown

    private fun end(reason: String) {
        if (ui.value.state == RoomState.Idle || ui.value.state == RoomState.Ended) return
        ringJob?.cancel()
        Ringer.stop()
        Notifier.cancelRoom()
        releasePeer(keepRouting = false)
        ui.update { it.copy(state = RoomState.Ended, endReason = reason) }
        MeowService.start(ctx)
        resetJob = scope.launch {
            refreshOpen()
            delay(1200)
            if (ui.value.state == RoomState.Ended) ui.value = RoomUi()
        }
    }

    /** Lets go of the connection and the microphone/camera; [keepRouting] keeps the call audio mode (reconnecting). */
    private fun releasePeer(keepRouting: Boolean) {
        remoteVideo.value = emptyMap()
        localVideo.value = null
        runCatching { capturer?.stopCapture() }
        // same order as the WebRTC sample app: connection first, then sources
        pc?.dispose(); pc = null
        capturer?.dispose(); capturer = null
        videoSource?.dispose(); videoSource = null
        textureHelper?.dispose(); textureHelper = null
        audioSource?.dispose(); audioSource = null
        videoTrack = null
        audioTrack = null
        remoteSet = false
        synchronized(pendingIce) { pendingIce.clear() }
        if (!keepRouting && audioRouted) {
            CallManager.stopAudio()
            audioRouted = false
        }
    }

    private fun openScreen() {
        ctx.startActivity(Intent(ctx, RoomActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
