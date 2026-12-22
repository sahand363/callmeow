package app.callmeow.call

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            DECLINE -> CallManager.reject()
            DECLINE_ROOM -> RoomManager.decline()
        }
    }

    companion object {
        const val DECLINE = "app.callmeow.DECLINE"
        const val DECLINE_ROOM = "app.callmeow.DECLINE_ROOM"
    }
}
