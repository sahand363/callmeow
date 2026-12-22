package app.callmeow.net

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/** Records voice messages: AAC in an .m4a, small enough to send over a slow line (0.5.0). */
object VoiceRecorder {
    const val MIME = "audio/mp4"
    const val MAX_MS = 15 * 60 * 1000L // 15 minutes per message
    private const val MIN_MS = 700L // shorter than this is a slip of the finger

    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L

    /** Recording length so far, or -1 when not recording. */
    val elapsed = MutableStateFlow(-1L)
    /** Loudness 0..1 for the little level meter. */
    val level = MutableStateFlow(0f)
    private var ticker: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    val recording: Boolean get() = recorder != null

    /** The longest the current recording may get. */
    var maxMs = MAX_MS
        private set

    /**
     * Starts recording. Voice messages use the call microphone (echo-cancelled speech, small);
     * a ringtone ([music]) uses the plain microphone at a higher bitrate and stops at 30 s.
     */
    fun start(ctx: Context, limitMs: Long = MAX_MS, music: Boolean = false): Boolean {
        if (recorder != null) return true
        VoicePlayer.stop()
        val dir = File(ctx.cacheDir, "voice").apply { mkdirs() }
        val f = File(dir, "voice_${System.currentTimeMillis()}.m4a")
        maxMs = limitMs
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else @Suppress("DEPRECATION") MediaRecorder()
        return try {
            r.setAudioSource(if (music) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(if (music) 128_000 else 48_000)
            // a little past the limit: the app stops it itself at the limit, so stop() never
            // runs on a recorder that already stopped on its own
            r.setMaxDuration((limitMs + 2000).toInt())
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            recorder = r
            file = f
            startedAt = SystemClock.elapsedRealtime()
            elapsed.value = 0
            ticker = scope.launch {
                while (isActive && recorder != null) {
                    val e = SystemClock.elapsedRealtime() - startedAt
                    elapsed.value = e
                    level.value = runCatching { (recorder?.maxAmplitude ?: 0) / 32767f }.getOrDefault(0f).coerceIn(0f, 1f)
                    delay(100)
                }
            }
            true
        } catch (e: Exception) {
            runCatching { r.release() }
            f.delete()
            false
        }
    }

    /** Stops and returns the file and its length, or null when it was too short or failed. */
    fun finish(): Pair<File, Long>? {
        val r = recorder ?: return null
        val f = file
        val ms = SystemClock.elapsedRealtime() - startedAt
        val ok = runCatching { r.stop() }.isSuccess
        cleanup(r)
        if (!ok || f == null || ms < MIN_MS || f.length() == 0L) {
            f?.delete()
            return null
        }
        return f to ms.coerceAtMost(maxMs)
    }

    fun cancel() {
        val r = recorder ?: return
        runCatching { r.stop() }
        cleanup(r)
        file?.delete()
    }

    private fun cleanup(r: MediaRecorder) {
        runCatching { r.release() }
        recorder = null
        ticker?.cancel()
        ticker = null
        elapsed.value = -1
        level.value = 0f
    }
}

/** Plays one voice message at a time. */
object VoicePlayer {
    data class State(val key: String = "", val playing: Boolean = false, val positionMs: Long = 0, val durationMs: Long = 0)

    val state = MutableStateFlow(State())
    private var player: MediaPlayer? = null
    private var ticker: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Starts [key] (a message's ref or id) from [file], or pauses / resumes it when it is the current one. */
    fun toggle(ctx: Context, key: String, file: File) {
        val p = player
        val s = state.value
        if (p != null && s.key == key) {
            if (p.isPlaying) {
                p.pause()
                state.value = s.copy(playing = false)
            } else {
                p.start()
                state.value = s.copy(playing = true)
                tick()
            }
            return
        }
        stop()
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            mp.setDataSource(ctx, Uri.fromFile(file))
            mp.setOnCompletionListener { stop() }
            mp.setOnErrorListener { _, _, _ -> stop(); true }
            mp.prepare()
            mp.start()
            player = mp
            state.value = State(key, true, 0, mp.duration.toLong().coerceAtLeast(0))
            tick()
        } catch (e: Exception) {
            runCatching { mp.release() }
            state.value = State()
        }
    }

    fun seek(key: String, fraction: Float) {
        val p = player ?: return
        if (state.value.key != key) return
        val to = (fraction.coerceIn(0f, 1f) * p.duration).toInt()
        p.seekTo(to)
        state.value = state.value.copy(positionMs = to.toLong())
    }

    fun stop() {
        ticker?.cancel()
        ticker = null
        player?.let { runCatching { it.stop() }; runCatching { it.release() } }
        player = null
        state.value = State()
    }

    private fun tick() {
        ticker?.cancel()
        ticker = scope.launch {
            while (isActive) {
                val p = player ?: break
                val playing = runCatching { p.isPlaying }.getOrDefault(false)
                state.value = state.value.copy(positionMs = runCatching { p.currentPosition.toLong() }.getOrDefault(0), playing = playing)
                if (!playing) break
                delay(100)
            }
        }
    }

    fun format(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }
}
