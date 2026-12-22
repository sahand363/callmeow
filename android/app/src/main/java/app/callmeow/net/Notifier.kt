package app.callmeow.net

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.callmeow.MainActivity
import app.callmeow.R
import app.callmeow.call.CallActionReceiver
import app.callmeow.call.CallActivity
import app.callmeow.call.RoomActivity

object Notifier {
    const val CH_MESSAGES = "messages"
    const val CH_CALLS = "calls_v1"
    const val CH_SERVICE = "service"
    const val CH_MISSED = "missed"
    const val CH_SILENT = "silent" // muted chats and mute-everything: shows up, makes no sound
    const val CH_IN_CALL = "in_call" // the "in a call with…" line, kept apart so hiding CH_SERVICE never hides it
    const val ID_SERVICE = 1
    const val ID_CALL = 2
    const val ID_REQUEST = 3
    const val ID_ROOM = 4
    private const val ID_MISSED_BASE = 100_000

    private lateinit var ctx: Context
    private val nm get() = NotificationManagerCompat.from(ctx)

    fun init(c: Context) {
        ctx = c.applicationContext
        if (Build.VERSION.SDK_INT >= 26) {
            val m = ctx.getSystemService(NotificationManager::class.java)
            m.createNotificationChannel(NotificationChannel(CH_MESSAGES, ctx.getString(R.string.ch_messages), NotificationManager.IMPORTANCE_HIGH))
            m.createNotificationChannel(NotificationChannel(CH_CALLS, ctx.getString(R.string.ch_calls), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(null, null) // the meow is played by the app so it can loop and follow silent mode
                enableVibration(false)
                lockscreenVisibility = NotificationCompat.VISIBILITY_PUBLIC
            })
            m.createNotificationChannel(NotificationChannel(CH_MISSED, ctx.getString(R.string.ch_missed), NotificationManager.IMPORTANCE_DEFAULT))
            m.createNotificationChannel(NotificationChannel(CH_SILENT, ctx.getString(R.string.ch_silent), NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
            })
            m.createNotificationChannel(NotificationChannel(CH_SERVICE, ctx.getString(R.string.ch_service), NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                description = ctx.getString(R.string.ch_service_desc)
            })
            m.createNotificationChannel(NotificationChannel(CH_IN_CALL, ctx.getString(R.string.ch_in_call), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            })
        }
    }

    private fun notify(id: Int, n: android.app.Notification) {
        try {
            nm.notify(id, n)
        } catch (_: SecurityException) {
        }
    }

    private fun openApp(peer: Long = 0): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (peer != 0L) putExtra("chat", peer)
        }
        return PendingIntent.getActivity(ctx, peer.toInt(), i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun service(): android.app.Notification =
        NotificationCompat.Builder(ctx, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(ctx.getString(R.string.service_title))
            .setContentText(ctx.getString(R.string.service_text))
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .setContentIntent(openApp())
            .build()

    /** True when the user switched off the background-connection notification (the service keeps running). */
    fun serviceHidden(): Boolean {
        if (!nm.areNotificationsEnabled()) return true
        if (Build.VERSION.SDK_INT < 26) return false
        val ch = ctx.getSystemService(NotificationManager::class.java).getNotificationChannel(CH_SERVICE) ?: return false
        return ch.importance == NotificationManager.IMPORTANCE_NONE
    }

    /** Android's own screen for the background-connection notification, where it can be turned off. */
    fun serviceSettingsIntent(): Intent =
        if (Build.VERSION.SDK_INT >= 26) {
            Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, CH_SERVICE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun inCall(name: String): android.app.Notification =
        NotificationCompat.Builder(ctx, CH_IN_CALL)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(ctx.getString(R.string.in_call_with, name))
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setUsesChronometer(true)
            .setContentIntent(callIntent(false))
            .build()

    private val messageLines = HashMap<Long, MutableList<String>>()

    /** What a message looks like in a notification or the chat list. */
    fun preview(kind: String, body: String): String = when (kind) {
        "sticker" -> "\uD83D\uDC31 " + ctx.getString(R.string.sticker)
        "buzz" -> "\u26A1 BUZZ!"
        "image" -> "\uD83D\uDCF7 " + ctx.getString(R.string.photo)
        "file" -> "\uD83D\uDCCE " + body
        "voice" -> "\uD83C\uDFA4 " + ctx.getString(R.string.voice_message)
        else -> body
    }

    fun message(peer: Long, name: String, text: String, silent: Boolean = false) {
        val lines = synchronized(messageLines) { messageLines.getOrPut(peer) { mutableListOf() }.also { it.add(text); while (it.size > 6) it.removeAt(0) }.toList() }
        val style = NotificationCompat.InboxStyle()
        lines.forEach { style.addLine(it) }
        val n = NotificationCompat.Builder(ctx, if (silent) CH_SILENT else CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_paw)
            .setSilent(silent)
            .setContentTitle(name.ifBlank { ctx.getString(R.string.app_name) })
            .setContentText(text)
            .setStyle(style)
            .setNumber(lines.size)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openApp(peer))
            .build()
        notify(peer.toInt() + 1000, n)
    }

    fun cancelChat(peer: Long) {
        synchronized(messageLines) { messageLines.remove(peer) }
        nm.cancel(peer.toInt() + 1000)
    }

    fun friendRequest(name: String) {
        val n = NotificationCompat.Builder(ctx, CH_MESSAGES)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(ctx.getString(R.string.new_request))
            .setContentText(ctx.getString(R.string.wants_to_be_friends, name))
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build()
        notify(ID_REQUEST, n)
    }

    private fun callIntent(accept: Boolean): PendingIntent {
        val i = Intent(ctx, CallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            if (accept) putExtra(CallActivity.EXTRA_ACCEPT, true)
        }
        return PendingIntent.getActivity(ctx, if (accept) 11 else 10, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun incomingCall(name: String, video: Boolean, silent: Boolean = false) {
        val decline = PendingIntent.getBroadcast(
            ctx, 12, Intent(ctx, CallActionReceiver::class.java).setAction(CallActionReceiver.DECLINE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val b = NotificationCompat.Builder(ctx, if (silent) CH_SILENT else CH_CALLS)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(name)
            .setContentText(ctx.getString(if (video) R.string.incoming_video else R.string.incoming_voice))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(callIntent(false))
            .addAction(0, ctx.getString(R.string.decline), decline)
            .addAction(0, ctx.getString(R.string.accept), callIntent(true))
        // muted: no screen popping up, just a quiet notification to answer from
        if (!silent) b.setFullScreenIntent(callIntent(false), true) else b.setSilent(true)
        notify(ID_CALL, b.build())
    }

    fun cancelCall() = nm.cancel(ID_CALL)

    fun missedCall(peer: Long, name: String, video: Boolean) {
        val n = NotificationCompat.Builder(ctx, CH_MISSED)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(ctx.getString(R.string.missed_call))
            .setContentText(ctx.getString(if (video) R.string.missed_video_from else R.string.missed_voice_from, name))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setContentIntent(openApp(peer))
            .build()
        notify(ID_MISSED_BASE + peer.toInt(), n)
    }

    // ---------------------------------------------------------------- group calls (0.7.0)

    private fun roomIntent(accept: Boolean): PendingIntent {
        val i = Intent(ctx, RoomActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            if (accept) putExtra(RoomActivity.EXTRA_ACCEPT, true)
        }
        return PendingIntent.getActivity(ctx, if (accept) 21 else 20, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    fun incomingRoom(name: String, video: Boolean, silent: Boolean = false) {
        val decline = PendingIntent.getBroadcast(
            ctx, 22, Intent(ctx, CallActionReceiver::class.java).setAction(CallActionReceiver.DECLINE_ROOM),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val b = NotificationCompat.Builder(ctx, if (silent) CH_SILENT else CH_CALLS)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(ctx.getString(R.string.group_call_from, name))
            .setContentText(ctx.getString(if (video) R.string.incoming_group_video else R.string.incoming_group_voice))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(roomIntent(false))
            .addAction(0, ctx.getString(R.string.decline), decline)
            .addAction(0, ctx.getString(R.string.join), roomIntent(true))
        if (!silent) b.setFullScreenIntent(roomIntent(false), true) else b.setSilent(true)
        notify(ID_ROOM, b.build())
    }

    fun cancelRoom() = nm.cancel(ID_ROOM)

    fun missedRoom(name: String) {
        val n = NotificationCompat.Builder(ctx, CH_MISSED)
            .setSmallIcon(R.drawable.ic_paw)
            .setContentTitle(ctx.getString(R.string.missed_group_call))
            .setContentText(ctx.getString(R.string.missed_group_call_from, name))
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setContentIntent(openApp())
            .build()
        notify(ID_ROOM + 1, n)
    }
}
