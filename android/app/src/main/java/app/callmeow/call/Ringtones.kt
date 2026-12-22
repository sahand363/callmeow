package app.callmeow.call

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import app.callmeow.R
import app.callmeow.net.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The ringtone for incoming calls (0.6.0): one of the built-in meows, recorded from real cats
 * (CC0 / public domain, see README), or the user's own sound of up to 30 seconds, recorded in
 * the app or picked from a file (WAV, MP3, OGG, M4A…).
 */
object Ringtones {
    data class Tone(val id: String, val res: Int, val label: Int)

    const val CUSTOM = "custom"
    const val MAX_MS = 30_000L

    val builtIn = listOf(
        Tone("meow", R.raw.meow, R.string.tone_classic),
        Tone("meow_young", R.raw.meow_young, R.string.tone_young),
        Tone("meow_tiny", R.raw.meow_tiny, R.string.tone_tiny),
        Tone("meow_soft", R.raw.meow_soft, R.string.tone_soft),
        Tone("meow_siamese", R.raw.meow_siamese, R.string.tone_siamese),
        Tone("meow_pleading", R.raw.meow_pleading, R.string.tone_pleading),
        Tone("meow_impatient", R.raw.meow_impatient, R.string.tone_impatient),
    )

    /** The chosen tone's id, for the settings screen. */
    val selected = MutableStateFlow("")

    fun current(): String {
        val id = Prefs.ringtone.ifBlank { "meow" }
        if (selected.value != id) selected.value = id
        return id
    }

    fun customFile(ctx: Context) = File(File(ctx.filesDir, "ringtone"), "custom")

    fun hasCustom(ctx: Context) = customFile(ctx).let { it.exists() && it.length() > 0 }

    fun select(id: String) {
        Prefs.ringtone = id
        selected.value = id
    }

    /** Points [mp] at [id] (the current tone by default); false when that tone can't be read. */
    fun setSource(ctx: Context, mp: MediaPlayer, id: String = current()): Boolean = runCatching {
        if (id == CUSTOM) {
            val f = customFile(ctx)
            if (!f.exists()) return@runCatching false
            mp.setDataSource(f.absolutePath)
        } else {
            val res = builtIn.firstOrNull { it.id == id }?.res ?: R.raw.meow
            val afd = ctx.resources.openRawResourceFd(res)
            mp.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
            afd.close()
        }
        true
    }.getOrDefault(false)

    enum class ImportResult { Ok, TooLong, NotAudio }

    fun durationOf(ctx: Context, uri: Uri): Long = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: -1L
        } finally {
            r.release()
        }
    }.getOrDefault(-1L)

    /** Copies a picked or recorded sound in as the custom ringtone (30 s at most) and selects it. */
    suspend fun import(ctx: Context, uri: Uri): ImportResult = withContext(Dispatchers.IO) {
        val ms = durationOf(ctx, uri)
        if (ms <= 0) return@withContext ImportResult.NotAudio
        if (ms > MAX_MS + 500) return@withContext ImportResult.TooLong // a little slack for rounding
        val dst = customFile(ctx)
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, "custom.tmp")
        val ok = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { inp -> tmp.outputStream().use { inp.copyTo(it) } } != null
        }.getOrDefault(false)
        if (!ok || !tmp.renameTo(dst)) {
            tmp.delete()
            return@withContext ImportResult.NotAudio
        }
        select(CUSTOM)
        ImportResult.Ok
    }

    // ---------------------------------------------------------------- preview in settings

    private var preview: MediaPlayer? = null
    val previewing = MutableStateFlow("")

    fun preview(ctx: Context, id: String) {
        val was = previewing.value
        stopPreview()
        if (was == id) return // second tap stops it
        val mp = MediaPlayer()
        try {
            mp.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
            )
            if (!setSource(ctx, mp, id)) throw IllegalStateException("no source")
            mp.setOnCompletionListener { stopPreview() }
            mp.prepare()
            mp.start()
            preview = mp
            previewing.value = id
        } catch (e: Exception) {
            runCatching { mp.release() }
        }
    }

    fun stopPreview() {
        preview?.let { runCatching { it.stop() }; runCatching { it.release() } }
        preview = null
        previewing.value = ""
    }
}
