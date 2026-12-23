package app.callmeow.call

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import app.callmeow.MeowApp
import app.callmeow.net.Api
import app.callmeow.net.MeowService
import app.callmeow.net.Notifier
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
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID
import kotlin.coroutines.resume

enum class CallState { Idle, Outgoing, Incoming, Connecting, Active, Ended }

data class CallUi(
    val state: CallState = CallState.Idle,
    val peer: User? = null,
    val video: Boolean = false,
    val callId: Long = 0,
    val ringing: Boolean = false,
    val muted: Boolean = false,
    val speaker: Boolean = false,
    val camOn: Boolean = true,
    val remoteCamOn: Boolean = true,
    val startedAt: Long = 0,
    val endReason: String = "",
    val reconnecting: Boolean = false,
    val rttMs: Int = -1,
    val route: String = "",
    val bytesUp: Long = 0, // this call so far
    val bytesDown: Long = 0,
)

/** One call at a time: signaling over the socket, media over WebRTC through the user's TURN server. */
@SuppressLint("StaticFieldLeak")
object CallManager {
    private lateinit var ctx: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val ui = MutableStateFlow(CallUi())
    val localVideo = MutableStateFlow<VideoTrack?>(null)
    val remoteVideo = MutableStateFlow<VideoTrack?>(null)

    val egl: EglBase by lazy { EglBase.create() }
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var videoSender: RtpSender? = null
    private var capturer: CameraVideoCapturer? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private val pendingIce = mutableListOf<IceCandidate>()
    private var remoteSet = false
    private var ref: String = ""
    private var acceptedHere = false
    /** true on the side that sent the first offer; only it sends the ICE-restart offer (0.8.2) */
    private var isOfferer = false
    private var maxKbps = 1200
    private var statsJob: Job? = null

    // 540p is the sweet spot on mobile links: sharp on a phone screen, about half the bits of 720p,
    // so the uplink doesn't queue up (queueing is what turns into a second of delay).
    private const val CAP_W = 960
    private const val CAP_H = 540
    private const val CAP_FPS = 30
    private var proximity: PowerManager.WakeLock? = null
    private var prevAudioMode = AudioManager.MODE_NORMAL
    private var resetJob: Job? = null

    fun init(c: Context) {
        ctx = c.applicationContext
        keepalive()
    }

    private var keepaliveJob: Job? = null

    /** While a call is live, tell the server every 10 s. If the server already ended the call
     *  (a lost hang-up), it answers with call_ended and this side cleans up too. */
    private fun keepalive() {
        if (keepaliveJob != null) return
        keepaliveJob = scope.launch {
            while (true) {
                delay(10_000)
                val s = ui.value
                if (s.callId != 0L && (s.state == CallState.Connecting || s.state == CallState.Active)) {
                    Socket.send(json("type" to "call_ping", "call_id" to s.callId))
                }
            }
        }
    }

    val busy: Boolean get() = ui.value.state != CallState.Idle && ui.value.state != CallState.Ended

    // ---------------------------------------------------------------- user actions

    fun startOutgoing(peer: User, video: Boolean) {
        if (busy || RoomManager.busy) return
        resetJob?.cancel()
        ref = UUID.randomUUID().toString()
        acceptedHere = true
        ui.value = CallUi(state = CallState.Outgoing, peer = peer, video = video, speaker = video, camOn = video)
        Ringer.ringback(ctx)
        MeowService.callMode(ctx, video, peer.display)
        openCallScreen()
        scope.launch {
            if (!preparePeer(video)) {
                finish("failed", notifyPeer = false)
                return@launch
            }
            if (!Socket.send(json("type" to "call_invite", "to" to peer.id, "video" to video, "ref" to ref))) {
                finish("offline", notifyPeer = false)
            }
        }
    }

    fun accept() {
        val s = ui.value
        if (s.state != CallState.Incoming) return
        acceptedHere = true
        Ringer.stop()
        Notifier.cancelCall()
        ui.update { it.copy(state = CallState.Connecting, speaker = it.video) }
        MeowService.callMode(ctx, s.video, s.peer?.display ?: "")
        scope.launch {
            if (!preparePeer(s.video)) {
                hangup()
                return@launch
            }
            Socket.send(json("type" to "call_accept", "call_id" to s.callId))
        }
    }

    fun reject() {
        val s = ui.value
        if (s.state == CallState.Incoming) Socket.send(json("type" to "call_reject", "call_id" to s.callId))
        finish("rejected", notifyPeer = false)
    }

    fun hangup() {
        val s = ui.value
        if (s.callId != 0L) Socket.send(json("type" to "call_end", "call_id" to s.callId))
        finish("ended", notifyPeer = false)
    }

    fun toggleMute() {
        val m = !ui.value.muted
        audioTrack?.setEnabled(!m)
        ui.update { it.copy(muted = m) }
    }

    fun toggleCamera() {
        if (!ui.value.video) return
        val on = !ui.value.camOn
        videoTrack?.setEnabled(on)
        try {
            if (on) capturer?.startCapture(CAP_W, CAP_H, CAP_FPS) else capturer?.stopCapture()
        } catch (_: Exception) {
        }
        ui.update { it.copy(camOn = on) }
        signal(json("kind" to "cam", "on" to on))
    }

    fun switchCamera() {
        capturer?.switchCamera(null)
    }

    fun toggleSpeaker() {
        val on = !ui.value.speaker
        setSpeaker(on)
        ui.update { it.copy(speaker = on) }
    }

    // ---------------------------------------------------------------- server events

    fun onEvent(ev: JSONObject) {
        val id = ev.optLong("call_id")
        val s = ui.value
        when (ev.optString("type")) {
            "call_ringing" -> if (ev.optString("ref") == ref && s.state == CallState.Outgoing) {
                ui.update { it.copy(callId = id, ringing = ev.optBoolean("online")) }
            }
            "call_failed" -> if (ev.optString("ref") == ref) finish(ev.optString("reason", "failed"), notifyPeer = false)
            "call_incoming" -> {
                if (busy) return // the server already tells a second caller we're busy
                if (RoomManager.busy) { // in a group call: say no right away instead of ringing out
                    Socket.send(json("type" to "call_reject", "call_id" to id))
                    return
                }
                resetJob?.cancel()
                acceptedHere = false
                isOfferer = false
                val from = User.from(ev.optJSONObject("from"))
                val video = ev.optBoolean("video")
                ui.value = CallUi(state = CallState.Incoming, peer = from, video = video, callId = id, camOn = video)
                val silent = app.callmeow.net.Store.isSilenced(from.id)
                if (!silent) Ringer.ring(ctx)
                Notifier.incomingCall(from.display, video, silent)
                if (MeowApp.inForeground && !silent) openCallScreen()
            }
            "call_accepted" -> if (id == s.callId && s.state == CallState.Outgoing) {
                Ringer.stop()
                ui.update { it.copy(state = CallState.Connecting) }
                isOfferer = true
                scope.launch { makeOffer() }
            }
            "call_taken" -> if (id == s.callId && s.state == CallState.Incoming && !acceptedHere) {
                // answered on another phone of mine
                finish("taken", notifyPeer = false)
            }
            "call_ended" -> if (id == s.callId) {
                val status = ev.optString("status")
                if (s.state == CallState.Incoming && status == "missed") {
                    s.peer?.let { Notifier.missedCall(it.id, it.display, s.video) }
                }
                finish(status, notifyPeer = false)
            }
            "call_signal" -> if (id == s.callId) onSignal(ev.optJSONObject("data") ?: return)
        }
    }

    private fun onSignal(d: JSONObject) {
        when (d.optString("kind")) {
            "offer" -> scope.launch {
                val p = pc ?: return@launch
                if (!setRemote(p, SessionDescription(SessionDescription.Type.OFFER, d.optString("sdp")))) return@launch
                val answer = create(p, offer = false) ?: return@launch
                if (!setLocal(p, answer)) return@launch
                signal(json("kind" to "answer", "sdp" to answer.description))
            }
            "answer" -> scope.launch {
                val p = pc ?: return@launch
                setRemote(p, SessionDescription(SessionDescription.Type.ANSWER, d.optString("sdp")))
            }
            "ice" -> {
                val c = IceCandidate(d.optString("mid"), d.optInt("index"), d.optString("candidate"))
                val p = pc
                if (p != null && remoteSet) p.addIceCandidate(c) else synchronized(pendingIce) { pendingIce.add(c) }
            }
            "cam" -> ui.update { it.copy(remoteCamOn = d.optBoolean("on", true)) }
        }
    }

    private fun signal(data: JSONObject) {
        val id = ui.value.callId
        if (id != 0L) Socket.send(json("type" to "call_signal", "call_id" to id, "data" to data))
    }

    // ---------------------------------------------------------------- WebRTC

    internal fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx).createInitializationOptions())
        // WebRTC's own echo canceller (AEC3) instead of the phone's: many phones' built-in AEC
        // mutes your voice while the other side talks (half-duplex). AEC3 keeps both directions open.
        val adm = JavaAudioDeviceModule.builder(ctx)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .createAudioDeviceModule()
        val f = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        adm.release()
        factory = f
        return f
    }

    private suspend fun preparePeer(video: Boolean): Boolean {
        val ice = try {
            // the peer tells the server whether to meet on a relay (0.6.0)
            Api.obj("/api/ice?peer=" + (ui.value.peer?.id ?: 0))
        } catch (e: Exception) {
            return false
        }
        maxKbps = ice.optInt("max_video_kbps", 1200).coerceIn(300, 8000)
        val servers = ice.optJSONArray("ice_servers")?.objects().orEmpty().map { s ->
            val urlsArr = s.optJSONArray("urls")
            val urls = if (urlsArr != null) (0 until urlsArr.length()).map { urlsArr.getString(it) } else listOf(s.optString("urls"))
            PeerConnection.IceServer.builder(urls)
                .setUsername(s.optString("username", ""))
                .setPassword(s.optString("credential", ""))
                .createIceServer()
        }
        val f = ensureFactory()
        val config = PeerConnection.RTCConfiguration(servers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            iceTransportsType = if (ice.optString("transport_policy") == "relay") PeerConnection.IceTransportsType.RELAY else PeerConnection.IceTransportsType.ALL
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            // Cap the audio jitter buffer at ~1 s (default is ~4 s) and let it shrink quickly after a
            // burst, so a bad moment doesn't leave the whole call lagging. It still grows when the
            // network is jittery, which keeps audio from breaking up.
            audioJitterBufferMaxPackets = 50
            audioJitterBufferFastAccelerate = true
        }
        remoteSet = false
        synchronized(pendingIce) { pendingIce.clear() }
        val p = f.createPeerConnection(config, observer) ?: return false
        pc = p

        audioSource = f.createAudioSource(MediaConstraints().apply {
            listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter").forEach {
                mandatory.add(MediaConstraints.KeyValuePair(it, "true"))
            }
        })
        audioTrack = f.createAudioTrack("meow-audio", audioSource).also { t ->
            val aSender = p.addTrack(t, listOf("meow"))
            try {
                // voice first: when bandwidth is short, video gives way before audio does
                val ap = aSender.parameters
                ap.encodings.forEach { it.bitratePriority = 4.0 }
                aSender.setParameters(ap)
            } catch (_: Exception) {
            }
        }

        if (video) startCamera(f, p)
        startAudio(video)
        return true
    }

    private fun startCamera(f: PeerConnectionFactory, p: PeerConnection) {
        val en = Camera2Enumerator(ctx)
        val name = en.deviceNames.firstOrNull { en.isFrontFacing(it) } ?: en.deviceNames.firstOrNull() ?: return
        val cap = en.createCapturer(name, null) ?: return
        val helper = SurfaceTextureHelper.create("meow-camera", egl.eglBaseContext)
        val src = f.createVideoSource(false)
        cap.initialize(helper, ctx, src.capturerObserver)
        try {
            cap.startCapture(CAP_W, CAP_H, CAP_FPS)
        } catch (_: Exception) {
        }
        val track = f.createVideoTrack("meow-video", src)
        val sender = p.addTrack(track, listOf("meow"))
        try {
            val params = sender.parameters
            params.encodings.forEach {
                it.maxBitrateBps = maxKbps * 1000
                it.maxFramerate = CAP_FPS
            }
            params.degradationPreference = RtpParameters.DegradationPreference.BALANCED
            sender.setParameters(params)
        } catch (_: Exception) {
        }
        capturer = cap
        textureHelper = helper
        videoSource = src
        videoTrack = track
        videoSender = sender
        localVideo.value = track
    }

    private suspend fun makeOffer() {
        val p = pc ?: return
        val offer = create(p, offer = true) ?: return
        if (setLocal(p, offer)) signal(json("kind" to "offer", "sdp" to offer.description))
    }

    private fun constraints(): MediaConstraints = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", ui.value.video.toString()))
    }

    private suspend fun create(p: PeerConnection, offer: Boolean): SessionDescription? = suspendCancellableCoroutine { cont ->
        val obs = object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) { if (cont.isActive) cont.resume(sdp) }
            override fun onCreateFailure(error: String?) { if (cont.isActive) cont.resume(null) }
            override fun onSetSuccess() {}
            override fun onSetFailure(error: String?) {}
        }
        if (offer) p.createOffer(obs, constraints()) else p.createAnswer(obs, constraints())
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

    private val observer = object : PeerConnection.Observer {
        override fun onIceCandidate(c: IceCandidate) {
            scope.launch { signal(json("kind" to "ice", "candidate" to c.sdp, "mid" to c.sdpMid, "index" to c.sdpMLineIndex)) }
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            scope.launch {
                when (newState) {
                    PeerConnection.PeerConnectionState.CONNECTED -> {
                        ui.update {
                            it.copy(state = CallState.Active, reconnecting = false, startedAt = if (it.startedAt == 0L) System.currentTimeMillis() else it.startedAt)
                        }
                        startStats()
                    }
                    PeerConnection.PeerConnectionState.DISCONNECTED -> ui.update { it.copy(reconnecting = true) }
                    PeerConnection.PeerConnectionState.FAILED -> {
                        // 0.8.2: a real ICE restart. restartIce() alone does nothing here because
                        // onRenegotiationNeeded is unused, so the offerer sends a fresh offer itself.
                        ui.update { it.copy(reconnecting = true) }
                        if (isOfferer) {
                            pc?.restartIce()
                            makeOffer()
                        }
                        delay(20_000)
                        if (pc?.connectionState() == PeerConnection.PeerConnectionState.FAILED) hangup()
                    }
                    else -> {}
                }
            }
        }

        override fun onTrack(transceiver: RtpTransceiver) {
            val t = transceiver.receiver.track()
            if (t is VideoTrack) scope.launch { remoteVideo.value = t }
        }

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

    // ---------------------------------------------------------------- link stats

    /** Every 2 s: round-trip time and how media travels, shown small on the call screen. */
    private fun startStats() {
        if (statsJob?.isActive == true) return
        statsJob = scope.launch {
            while (true) {
                val p = pc ?: break
                p.getStats { report ->
                    val all = report.statsMap
                    val pair = all.values.firstOrNull {
                        it.type == "candidate-pair" && it.members["state"] == "succeeded" && it.members["nominated"] == true
                    } ?: return@getStats
                    val rtt = (pair.members["currentRoundTripTime"] as? Number)?.toDouble()
                    val local = all[pair.members["localCandidateId"] as? String]
                    val type = local?.members?.get("candidateType") as? String
                    val proto = (local?.members?.get("relayProtocol") ?: local?.members?.get("protocol")) as? String
                    val route = when (type) {
                        "relay" -> "relay ${proto?.uppercase() ?: ""}".trim()
                        null -> ""
                        else -> "direct ${proto?.uppercase() ?: ""}".trim()
                    }
                    // bytes over the active path; summed over every transport in case of a switch
                    var up = 0L
                    var down = 0L
                    all.values.filter { it.type == "transport" }.forEach {
                        up += (it.members["bytesSent"] as? Number)?.toLong() ?: 0
                        down += (it.members["bytesReceived"] as? Number)?.toLong() ?: 0
                    }
                    if (up == 0L && down == 0L) {
                        up = (pair.members["bytesSent"] as? Number)?.toLong() ?: 0
                        down = (pair.members["bytesReceived"] as? Number)?.toLong() ?: 0
                    }
                    scope.launch {
                        ui.update {
                            it.copy(
                                rttMs = rtt?.let { r -> (r * 1000).toInt() } ?: -1, route = route,
                                bytesUp = maxOf(it.bytesUp, up), bytesDown = maxOf(it.bytesDown, down),
                            )
                        }
                    }
                }
                delay(2000)
            }
        }
    }

    // ---------------------------------------------------------------- audio routing

    private fun audio() = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    internal fun startAudio(video: Boolean) {
        val am = audio()
        prevAudioMode = am.mode
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        setSpeaker(video)
        if (!video) {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                proximity = pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "callmeow:proximity").also { it.acquire(4 * 60 * 60 * 1000L) }
            }
        }
    }

    internal fun setSpeaker(on: Boolean) {
        val am = audio()
        if (Build.VERSION.SDK_INT >= 31) {
            if (on) {
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { am.setCommunicationDevice(it) }
            } else {
                am.clearCommunicationDevice()
            }
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = on
        }
        if (on) proximity?.let { if (it.isHeld) it.release() }
    }

    internal fun stopAudio() {
        val am = audio()
        if (Build.VERSION.SDK_INT >= 31) {
            am.clearCommunicationDevice()
        } else {
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
        }
        am.mode = prevAudioMode
        proximity?.let { if (it.isHeld) it.release() }
        proximity = null
    }

    // ---------------------------------------------------------------- teardown

    private fun finish(reason: String, notifyPeer: Boolean) {
        if (ui.value.state == CallState.Idle || ui.value.state == CallState.Ended) return
        Ringer.stop()
        Notifier.cancelCall()
        release()
        ui.update { it.copy(state = CallState.Ended, endReason = reason) }
        MeowService.start(ctx) // back to the quiet connection notification
        Store.refreshCalls()
        resetJob = scope.launch {
            delay(1500)
            if (ui.value.state == CallState.Ended) ui.value = CallUi()
        }
    }

    private fun release() {
        statsJob?.cancel(); statsJob = null
        localVideo.value = null
        remoteVideo.value = null
        try {
            capturer?.stopCapture()
        } catch (_: Exception) {
        }
        // same order as the WebRTC sample app: connection first, then sources
        pc?.dispose(); pc = null
        capturer?.dispose(); capturer = null
        videoSource?.dispose(); videoSource = null
        textureHelper?.dispose(); textureHelper = null
        audioSource?.dispose(); audioSource = null
        videoTrack = null
        audioTrack = null
        videoSender = null
        remoteSet = false
        synchronized(pendingIce) { pendingIce.clear() }
        stopAudio()
    }

    private fun openCallScreen() {
        ctx.startActivity(Intent(ctx, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
