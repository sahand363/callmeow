package app.callmeow.net

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import app.callmeow.R

/** What a received buzz feels like: a rattling vibration and one short meow (if the phone isn't on silent). */
object Buzz {
    fun feel(c: Context) {
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mode = am.ringerMode
        if (mode != AudioManager.RINGER_MODE_SILENT) {
            val v: Vibrator? =
                if (Build.VERSION.SDK_INT >= 31) (c.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
                else @Suppress("DEPRECATION") (c.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
            val pattern = longArrayOf(0, 90, 60, 90, 60, 90, 60, 220)
            if (Build.VERSION.SDK_INT >= 26) v?.vibrate(VibrationEffect.createWaveform(pattern, -1))
            else @Suppress("DEPRECATION") v?.vibrate(pattern, -1)
        }
        if (mode == AudioManager.RINGER_MODE_NORMAL) {
            try {
                MediaPlayer().apply {
                    setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build(),
                    )
                    val afd = c.resources.openRawResourceFd(R.raw.doorbell)
                    setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                    afd.close()
                    setOnCompletionListener { it.release() }
                    prepare()
                    start()
                }
            } catch (_: Exception) {
            }
        }
    }
}
