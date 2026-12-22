package app.callmeow

import android.app.Activity
import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import app.callmeow.call.CallManager
import app.callmeow.net.MeowService
import app.callmeow.net.Notifier
import app.callmeow.net.Prefs
import app.callmeow.net.Socket
import app.callmeow.net.Store

class MeowApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        Prefs.init(this)
        Notifier.init(this)
        CallManager.init(this)
        app.callmeow.call.RoomManager.init(this)
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) { started++ }
            override fun onActivityStopped(a: Activity) { started-- }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
        if (Prefs.loggedIn) {
            Store.start()
            MeowService.start(this)
        }
        // reconnect right away when the network comes back or changes (Wi-Fi <-> mobile)
        try {
            val cm = getSystemService(ConnectivityManager::class.java)
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Socket.poke()
                }
            })
        } catch (_: Exception) {
        }
    }

    companion object {
        lateinit var instance: MeowApp
            private set
        private var started = 0
        val inForeground: Boolean get() = started > 0
    }
}
