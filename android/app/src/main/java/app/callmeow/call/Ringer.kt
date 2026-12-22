package app.callmeow.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import app.callmeow.R

/** Plays the meow: as a ringtone for incoming calls, softer as ringback while calling out. */
object Ringer {
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null

    private fun vib(c: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) (c.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        else @Suppress("DEPRECATION") (c.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)

    fun ring(c: Context) {
        stop()
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mode = am.ringerMode
        if (mode != AudioManager.RINGER_MODE_SILENT) {
            vibrator = vib(c)?.also { v ->
                val pattern = longArrayOf(0, 400, 300, 400, 1200)
                if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createWaveform(pattern, 0))
                else @Suppress("DEPRECATION") v.vibrate(pattern, 0)
            }
        }
        if (mode == AudioManager.RINGER_MODE_NORMAL) {
            play(c, AudioAttributes.USAGE_NOTIFICATION_RINGTONE, 1f, ringtone = true)
        }
    }

    fun ringback(c: Context) {
        stop()
        play(c, AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING, 0.35f)
    }

    private fun play(c: Context, usage: Int, volume: Float, ringtone: Boolean = false) {
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(usage)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                // incoming calls ring with the chosen tone (0.6.0); ringback stays the classic meow
                if (!ringtone || !Ringtones.setSource(c, this)) {
                    if (ringtone) reset()
                    val afd = c.resources.openRawResourceFd(R.raw.meow)
                    setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    afd.close()
                }
                isLooping = true
                setVolume(volume, volume)
                prepare()
                start()
            }
        } catch (_: Exception) {
            player = null
        }
    }

    fun stop() {
        try {
            player?.stop()
        } catch (_: Exception) {
        }
        player?.release()
        player = null
        vibrator?.cancel()
        vibrator = null
    }
}
