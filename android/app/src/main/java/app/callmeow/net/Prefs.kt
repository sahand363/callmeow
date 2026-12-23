package app.callmeow.net

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(c: Context) {
        sp = c.getSharedPreferences("meow", Context.MODE_PRIVATE)
    }

    var server: String
        get() = sp.getString("server", "") ?: ""
        set(v) = sp.edit().putString("server", v).apply()
    var token: String
        get() = sp.getString("token", "") ?: ""
        set(v) = sp.edit().putString("token", v).apply()
    var myId: Long
        get() = sp.getLong("my_id", 0)
        set(v) = sp.edit().putLong("my_id", v).apply()
    var myPhone: String
        get() = sp.getString("my_phone", "") ?: ""
        set(v) = sp.edit().putString("my_phone", v).apply()
    var myName: String
        get() = sp.getString("my_name", "") ?: ""
        set(v) = sp.edit().putString("my_name", v).apply()
    var askedBattery: Boolean
        get() = sp.getBoolean("asked_battery", false)
        set(v) = sp.edit().putBoolean("asked_battery", v).apply()

    /** 0.8.2: false = no background connection and no connection notification; calls ring only
     *  while the app is open (or still in memory). */
    var keepConnected: Boolean
        get() = sp.getBoolean("keep_connected", true)
        set(v) = sp.edit().putBoolean("keep_connected", v).apply()

    var ringtone: String
        get() = sp.getString("ringtone", "meow") ?: "meow"
        set(v) = sp.edit().putString("ringtone", v).apply()

    var recentEmoji: String
        get() = sp.getString("recent_emoji", "") ?: ""
        set(v) = sp.edit().putString("recent_emoji", v).apply()
    var recentStickers: String
        get() = sp.getString("recent_stickers", "") ?: ""
        set(v) = sp.edit().putString("recent_stickers", v).apply()

    // data usage counters (see DataUsage)
    var usageRx: Long
        get() = sp.getLong("usage_rx", 0)
        set(v) = sp.edit().putLong("usage_rx", v).apply()
    var usageTx: Long
        get() = sp.getLong("usage_tx", 0)
        set(v) = sp.edit().putLong("usage_tx", v).apply()
    var usageLastRx: Long
        get() = sp.getLong("usage_last_rx", -1)
        set(v) = sp.edit().putLong("usage_last_rx", v).apply()
    var usageLastTx: Long
        get() = sp.getLong("usage_last_tx", -1)
        set(v) = sp.edit().putLong("usage_last_tx", v).apply()
    var usageSince: Long
        get() = sp.getLong("usage_since", 0)
        set(v) = sp.edit().putLong("usage_since", v).apply()

    val loggedIn: Boolean get() = token.isNotEmpty() && server.isNotEmpty()

    fun logout() {
        sp.edit().remove("token").remove("my_id").remove("my_phone").remove("my_name").apply()
    }
}
