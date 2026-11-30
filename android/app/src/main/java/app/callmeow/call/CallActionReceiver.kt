package app.callmeow.call

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == DECLINE) CallManager.reject()
    }

    companion object {
        const val DECLINE = "app.callmeow.DECLINE"
    }
}
