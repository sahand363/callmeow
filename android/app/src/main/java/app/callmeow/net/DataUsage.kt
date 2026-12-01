package app.callmeow.net

import android.net.TrafficStats
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Everything CallMeow sent and received (chats, calls, updates), kept across restarts.
 * Android counts per app since the phone booted, so we add up the differences and start
 * over from zero after a reboot.
 */
object DataUsage {
    data class Totals(val rx: Long, val tx: Long, val since: Long)

    val totals = MutableStateFlow(Totals(0, 0, 0))

    @Synchronized
    fun sample(): Totals {
        val uid = Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        if (Prefs.usageSince == 0L) Prefs.usageSince = System.currentTimeMillis()
        if (rx >= 0 && tx >= 0) { // -1 = unsupported on this phone
            val lastRx = Prefs.usageLastRx
            val lastTx = Prefs.usageLastTx
            if (lastRx >= 0 && lastTx >= 0) {
                Prefs.usageRx += if (rx >= lastRx) rx - lastRx else rx
                Prefs.usageTx += if (tx >= lastTx) tx - lastTx else tx
            }
            Prefs.usageLastRx = rx
            Prefs.usageLastTx = tx
        }
        return Totals(Prefs.usageRx, Prefs.usageTx, Prefs.usageSince).also { totals.value = it }
    }

    fun reset() {
        sample()
        Prefs.usageRx = 0
        Prefs.usageTx = 0
        Prefs.usageSince = System.currentTimeMillis()
        totals.value = Totals(0, 0, Prefs.usageSince)
    }

    fun format(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
        else -> "%.2f GB".format(bytes / 1073741824.0)
    }
}
