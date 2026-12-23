package app.callmeow.net

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the app alive in the background with a quiet notification, so the socket
 * stays connected and calls ring without Google push services.
 */
class MeowService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Prefs.loggedIn) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_CALL -> foreground(true, intent.getBooleanExtra("video", false), intent.getStringExtra("name") ?: "")
            else -> {
                if (!Prefs.keepConnected) {
                    // the user turned the background connection off: no service, no notification
                    foreground(false, false, "") // startForegroundService must still be answered
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    Store.start()
                    return START_NOT_STICKY
                }
                foreground(false, false, "")
            }
        }
        Store.start()
        Socket.poke()
        return START_STICKY
    }

    private fun foreground(inCall: Boolean, video: Boolean, name: String) {
        val n = if (inCall) Notifier.inCall(name) else Notifier.service()
        var type = 0
        if (Build.VERSION.SDK_INT >= 34) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (inCall) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (video) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
        } else if (Build.VERSION.SDK_INT >= 30) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (inCall) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                if (video) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
        } else if (Build.VERSION.SDK_INT >= 29) {
            type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        try {
            ServiceCompat.startForeground(this, Notifier.ID_SERVICE, n, type)
        } catch (e: Exception) {
            // e.g. the call types were refused: fall back to the plain connection notification
            try {
                val base = when {
                    Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    else -> 0
                }
                ServiceCompat.startForeground(this, Notifier.ID_SERVICE, Notifier.service(), base)
            } catch (_: Exception) {
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // keep running when the app is swiped away
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        const val ACTION_CALL = "call"
        const val ACTION_IDLE = "idle"

        fun start(c: Context) {
            if (!Prefs.loggedIn) return
            if (!Prefs.keepConnected) { // 0.8.2: also ends the service after a call
                stop(c)
                return
            }
            try {
                ContextCompat.startForegroundService(c, Intent(c, MeowService::class.java).setAction(ACTION_IDLE))
            } catch (_: Exception) {
            }
        }

        fun callMode(c: Context, video: Boolean, name: String) {
            try {
                ContextCompat.startForegroundService(
                    c, Intent(c, MeowService::class.java).setAction(ACTION_CALL).putExtra("video", video).putExtra("name", name),
                )
            } catch (_: Exception) {
            }
        }

        fun stop(c: Context) {
            c.stopService(Intent(c, MeowService::class.java))
        }
    }
}
