package app.callmeow.net

import app.callmeow.MeowApp
import app.callmeow.call.CallManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/** In-memory state of the app, fed by REST on open and by the socket afterwards. */
object Store {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false

    val friends = MutableStateFlow<List<Friend>>(emptyList())
    val requests = MutableStateFlow<List<FriendReq>>(emptyList())
    val calls = MutableStateFlow<List<CallLog>>(emptyList())
    val typing = MutableStateFlow<Map<Long, Long>>(emptyMap())
    /** Saved Messages (0.8.0): bytes used and the space allowed, from /api/saved. */
    val saved = MutableStateFlow(0L to (200L shl 20))

    suspend fun refreshSaved() {
        runCatching {
            val o = Api.obj("/api/saved")
            saved.value = o.optLong("used") to o.optLong("quota", 200L shl 20)
        }
    }

    private fun refreshSavedSoon() {
        scope.launch { refreshSaved() }
    }
    val loggedOut = MutableStateFlow(false)

    /** Invisible mode and the mute-everything switch, both kept on the server. */
    val invisible = MutableStateFlow(false)
    val muteAllUntil = MutableStateFlow(0L)
    val mutedAll: Boolean get() = muteAllUntil.value > System.currentTimeMillis()

    /** Incoming buzzes (peer id), so an open chat can shake. */
    val buzzes = kotlinx.coroutines.flow.MutableSharedFlow<Long>(extraBufferCapacity = 4)
    /** Why our own buzz didn't go through ("muted", "too_soon"), for a short toast. */
    val buzzFailed = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** Whether messages and calls from this friend should arrive silently. */
    fun isSilenced(peer: Long): Boolean = mutedAll || (friend(peer)?.muted == true)
    private val chats = HashMap<Long, MutableStateFlow<List<Msg>>>()

    /** The chat on screen right now, so its messages are marked read and not notified. */
    @Volatile var openChat: Long = 0

    fun chat(peer: Long): MutableStateFlow<List<Msg>> = synchronized(chats) {
        chats.getOrPut(peer) { MutableStateFlow(emptyList()) }
    }

    fun friend(id: Long): Friend? = friends.value.firstOrNull { it.user.id == id }

    fun start() {
        loggedOut.value = false
        if (started) {
            Socket.start()
            return
        }
        started = true
        scope.launch { Socket.events.collect { handle(it) } }
        scope.launch {
            while (true) {
                runCatching { DataUsage.sample() }
                kotlinx.coroutines.delay(60_000)
            }
        }
        scope.launch {
            Socket.connected.collect { up ->
                if (up) {
                    refresh()
                    resendPending()
                    app.callmeow.call.RoomManager.onReconnect()
                }
            }
        }
        Socket.start()
    }

    fun stop() {
        Socket.stop()
    }

    fun refresh() {
        scope.launch {
            runCatching { friends.value = Api.arr("/api/friends").objects().map { Friend.from(it) }.sortedByDescending { it.lastAt } }
            runCatching { requests.value = Api.arr("/api/friends/requests").objects().map { FriendReq.from(it) } }
            runCatching {
                val me = Api.obj("/api/me")
                invisible.value = me.optBoolean("invisible")
                muteAllUntil.value = me.optLong("mute_all_until")
                Files.limits.value = FileLimits.from(me.optJSONObject("files"))
            }
        }
    }

    /** until: epoch ms, -1 = until turned back on, 0 = unmute. peer 0 = everything. */
    suspend fun mute(peer: Long, until: Long) {
        val r = Api.postObj("/api/mute", json("user_id" to peer, "until" to until))
        applyMute(peer, r.optLong("until"))
    }

    private fun applyMute(peer: Long, until: Long) {
        if (peer == 0L) muteAllUntil.value = until
        else friends.update { l -> l.map { if (it.user.id == peer) it.copy(mutedUntil = until) else it } }
    }

    suspend fun setInvisible(on: Boolean) {
        Api.post("/api/me", json("invisible" to on))
        invisible.value = on
        refresh()
    }

    fun refreshCalls() {
        scope.launch { runCatching { calls.value = Api.arr("/api/calls").objects().map { CallLog.from(it) } } }
    }

    /** Signs out on this phone: forgets the token and stops the background connection. */
    fun logout() {
        val token = Prefs.token
        scope.launch {
            runCatching { Api.post("/api/logout", json()) }
            onUnauthorizedNow()
        }
        if (token.isEmpty()) onUnauthorizedNow()
    }

    fun onUnauthorized() {
        scope.launch { onUnauthorizedNow() }
    }

    private fun onUnauthorizedNow() {
        run {
            Socket.stop()
            Prefs.logout()
            friends.value = emptyList()
            requests.value = emptyList()
            synchronized(chats) { chats.clear() }
            loggedOut.value = true
            MeowService.stop(MeowApp.instance)
        }
    }

    // ---------------------------------------------------------------- chat

    suspend fun loadChat(peer: Long) {
        val list = Api.arr("/api/messages?with=$peer&limit=200").objects().map { Msg.from(it) }.reversed()
        chat(peer).update { cur -> merge(list, cur.filter { it.pending }) }
        markRead(peer)
    }

    private fun merge(server: List<Msg>, pending: List<Msg>) =
        server.sortedBy { it.id } + pending.sortedBy { it.createdAt }

    fun sendText(peer: Long, body: String, replyTo: Long = 0) {
        val text = body.trim()
        if (text.isEmpty()) return
        val ref = UUID.randomUUID().toString()
        val m = Msg(-System.nanoTime(), Prefs.myId, peer, text, replyTo, System.currentTimeMillis(), 0, false, false, ref)
        chat(peer).update { it + m }
        if (!Socket.send(json("type" to "msg_send", "to" to peer, "body" to text, "reply_to" to replyTo, "ref" to ref))) {
            Socket.poke()
        }
        bumpFriend(peer, text, m.createdAt, unreadDelta = 0)
    }

    fun sendSticker(peer: Long, sticker: String) {
        val ref = UUID.randomUUID().toString()
        val m = Msg(-System.nanoTime(), Prefs.myId, peer, sticker, 0, System.currentTimeMillis(), 0, false, false, ref, kind = "sticker")
        chat(peer).update { it + m }
        if (!Socket.send(json("type" to "msg_send", "to" to peer, "body" to sticker, "kind" to "sticker", "ref" to ref))) Socket.poke()
        bumpFriend(peer, sticker, m.createdAt, unreadDelta = 0, kind = "sticker")
    }

    /**
     * Sends a photo (kind "image", shown as a picture) or any file. The server checks the size
     * and the weekly quota too; we check first so a too-big file fails before using data.
     */
    fun sendFile(ctx: android.content.Context, peer: Long, uri: android.net.Uri, asPhoto: Boolean, replyTo: Long = 0) {
        val p = Files.describe(ctx, uri)
        val lim = Files.limits.value
        if (lim.maxBytes > 0 && p.size > lim.maxBytes) {
            Files.errors.tryEmit(Files.UploadError("file_too_large", p.name, maxBytes = lim.maxBytes))
            return
        }
        if (peer == Prefs.myId) { // Saved Messages has its own space
            val (used, quota) = saved.value
            if (p.size > quota - used) {
                Files.errors.tryEmit(Files.UploadError("quota_exceeded", p.name, remaining = maxOf(quota - used, 0)))
                return
            }
        } else if (lim.weekRemaining >= 0 && p.size > lim.weekRemaining) {
            Files.errors.tryEmit(Files.UploadError("quota_exceeded", p.name, remaining = lim.weekRemaining, resetsAt = lim.resetsAt))
            return
        }
        val kind = if (asPhoto && p.mime.startsWith("image/")) "image" else "file"
        val ref = UUID.randomUUID().toString()
        val m = Msg(
            -System.nanoTime(), Prefs.myId, peer, p.name, replyTo, System.currentTimeMillis(), 0, false, false, ref,
            kind = kind, file = FileInfo(0, p.name, p.mime, p.size), localUri = uri.toString(),
        )
        chat(peer).update { it + m }
        bumpFriend(peer, p.name, m.createdAt, unreadDelta = 0, kind = kind)
        scope.launch {
            when (val r = Files.upload(ctx.applicationContext, peer, uri, p, kind, replyTo, ref)) {
                is Files.UploadResult.Ok -> {
                    insert(peer, r.message, ref)
                    refreshLimits()
                }
                is Files.UploadResult.Rejected -> {
                    chat(peer).update { l -> l.filterNot { it.ref == ref } }
                    Files.errors.tryEmit(r.error)
                    refreshLimits()
                }
                Files.UploadResult.Cancelled -> chat(peer).update { l -> l.filterNot { it.ref == ref } }
                Files.UploadResult.Failed -> {
                    chat(peer).update { l -> l.map { if (it.ref == ref) it.copy(failed = true) else it } }
                    Files.errors.tryEmit(Files.UploadError("upload_failed", p.name))
                }
            }
        }
    }

    /** Sends a recorded voice message (a file in our cache), the same way as a photo or file. */
    fun sendVoice(ctx: android.content.Context, peer: Long, file: java.io.File, durationMs: Long, replyTo: Long = 0) {
        val uri = android.net.Uri.fromFile(file)
        val p = Files.Picked(file.name, file.length(), VoiceRecorder.MIME)
        val lim = Files.limits.value
        if (peer != Prefs.myId && lim.weekRemaining >= 0 && p.size > lim.weekRemaining) {
            Files.errors.tryEmit(Files.UploadError("quota_exceeded", p.name, remaining = lim.weekRemaining, resetsAt = lim.resetsAt))
            file.delete()
            return
        }
        val ref = UUID.randomUUID().toString()
        val m = Msg(
            -System.nanoTime(), Prefs.myId, peer, p.name, replyTo, System.currentTimeMillis(), 0, false, false, ref,
            kind = "voice", file = FileInfo(0, p.name, p.mime, p.size, durationMs = durationMs), localUri = uri.toString(),
        )
        chat(peer).update { it + m }
        bumpFriend(peer, p.name, m.createdAt, unreadDelta = 0, kind = "voice")
        scope.launch {
            when (val r = Files.upload(ctx.applicationContext, peer, uri, p, "voice", replyTo, ref, durationMs)) {
                is Files.UploadResult.Ok -> {
                    insert(peer, r.message, ref)
                    refreshLimits()
                    file.delete() // the upload left a copy in the file cache under its server id
                }
                is Files.UploadResult.Rejected -> {
                    chat(peer).update { l -> l.filterNot { it.ref == ref } }
                    Files.errors.tryEmit(r.error)
                    refreshLimits()
                    file.delete()
                }
                Files.UploadResult.Cancelled -> {
                    chat(peer).update { l -> l.filterNot { it.ref == ref } }
                    file.delete()
                }
                Files.UploadResult.Failed -> {
                    chat(peer).update { l -> l.map { if (it.ref == ref) it.copy(failed = true) else it } }
                    Files.errors.tryEmit(Files.UploadError("upload_failed", p.name))
                }
            }
        }
    }

    private fun refreshLimits() {
        scope.launch { runCatching { Files.limits.value = FileLimits.from(Api.obj("/api/me").optJSONObject("files")) } }
    }

    /** Puts a message from the server into its chat, replacing our pending bubble with the same ref. */
    private fun insert(peer: Long, m: Msg, ref: String) {
        chat(peer).update { l ->
            val withoutPending = if (ref.isNotEmpty()) l.filterNot { it.ref == ref } else l
            if (withoutPending.any { it.id == m.id }) withoutPending
            else merge(withoutPending.filterNot { it.pending } + m, withoutPending.filter { it.pending })
        }
    }

    fun buzz(peer: Long) {
        if (!Socket.send(json("type" to "buzz", "to" to peer))) buzzFailed.tryEmit("offline")
    }

    private fun resendPending() {
        synchronized(chats) { chats.toMap() }.forEach { (peer, flow) ->
            // photos and files go over HTTP, not the socket: only text and stickers are resent
            flow.value.filter { it.pending && !it.isMedia && !it.failed }.forEach { m ->
                Socket.send(json("type" to "msg_send", "to" to peer, "body" to m.body, "kind" to m.kind, "reply_to" to m.replyTo, "ref" to m.ref))
            }
        }
    }

    fun edit(m: Msg, body: String) {
        val t = body.trim()
        if (t.isEmpty() || m.pending || !m.isText) return
        Socket.send(json("type" to "msg_edit", "id" to m.id, "body" to t))
    }

    fun delete(m: Msg) {
        val peer = if (m.from == Prefs.myId) m.to else m.from
        if (m.pending) {
            Files.cancel(m.ref)
            chat(peer).update { l -> l.filterNot { it.ref == m.ref } }
            return
        }
        Socket.send(json("type" to "msg_delete", "id" to m.id))
    }

    fun clearChat(peer: Long) {
        Socket.send(json("type" to "chat_clear", "with" to peer))
    }

    fun markRead(peer: Long) {
        val last = chat(peer).value.lastOrNull { it.from == peer && !it.pending } ?: return
        Socket.send(json("type" to "msg_read", "with" to peer, "up_to" to last.id))
        friends.update { l -> l.map { if (it.user.id == peer) it.copy(unread = 0) else it } }
        Notifier.cancelChat(peer)
    }

    private var lastTypingSent = 0L
    fun typing(peer: Long) {
        val now = System.currentTimeMillis()
        if (invisible.value) return // typing would give away that we're here
        if (now - lastTypingSent > 3000) {
            lastTypingSent = now
            Socket.send(json("type" to "typing", "to" to peer))
        }
    }

    private fun bumpFriend(peer: Long, text: String, at: Long, unreadDelta: Int, kind: String = "text") {
        friends.update { l ->
            l.map { if (it.user.id == peer) it.copy(lastMessage = text, lastKind = kind, lastAt = at, unread = it.unread + unreadDelta) else it }
                .sortedByDescending { it.lastAt }
        }
    }

    // ---------------------------------------------------------------- friends

    suspend fun addFriend(phone: String): Boolean {
        val r = Api.postObj("/api/friends/request", json("phone" to Phones.full(phone, Phones.myCode(MeowApp.instance))))
        if (r.optBoolean("friends")) refresh()
        return r.optBoolean("friends")
    }

    suspend fun respond(req: FriendReq, accept: Boolean, block: Boolean = false) {
        Api.post("/api/friends/respond", json("id" to req.id, "accept" to accept, "block" to block))
        requests.update { l -> l.filterNot { it.id == req.id } }
        if (accept) refresh()
    }

    suspend fun block(peer: Long, block: Boolean) {
        Api.post("/api/block", json("user_id" to peer, "block" to block))
        refresh()
    }

    suspend fun unfriend(peer: Long) {
        Api.post("/api/friends/remove", json("user_id" to peer))
        refresh()
    }

    // ---------------------------------------------------------------- socket events

    private fun peerOf(m: Msg) = if (m.from == Prefs.myId) m.to else m.from

    private fun handle(ev: JSONObject) {
        when (ev.optString("type")) {
            "msg_new" -> {
                val m = Msg.from(ev.getJSONObject("message"))
                val peer = peerOf(m)
                val ref = ev.optString("ref", "")
                insert(peer, m, ref)
                if (peer == Prefs.myId) { // my own Saved Messages: nothing to notify, no friend row
                    if (m.file != null) refreshSavedSoon()
                    return
                }
                val incoming = m.from == peer
                val viewing = openChat == peer && MeowApp.inForeground
                bumpFriend(peer, m.body, m.createdAt, if (incoming && !viewing) 1 else 0, m.kind)
                if (incoming) {
                    typing.update { it - peer }
                    val name = friend(peer)?.user?.display ?: ""
                    if (m.kind == "buzz" && ref.isEmpty()) {
                        buzzes.tryEmit(peer)
                        Buzz.feel(MeowApp.instance)
                    }
                    if (viewing) markRead(peer)
                    else Notifier.message(peer, name, Notifier.preview(m.kind, m.body), silent = isSilenced(peer))
                }
                if (friend(peer) == null) refresh()
            }
            "msg_edited" -> {
                val m = Msg.from(ev.getJSONObject("message"))
                chat(peerOf(m)).update { l -> l.map { if (it.id == m.id) m else it } }
            }
            "msg_deleted" -> {
                if (ev.optLong("peer_a") == ev.optLong("peer_b")) refreshSavedSoon()
                val id = ev.optLong("id")
                val a = ev.optLong("peer_a")
                val b = ev.optLong("peer_b")
                val peer = if (a == Prefs.myId) b else a
                chat(peer).value.firstOrNull { it.id == id }?.file?.let { Files.forget(MeowApp.instance, it.id) }
                chat(peer).update { l -> l.filterNot { it.id == id } }
                refresh()
            }
            "chat_cleared" -> {
                if (ev.optLong("peer_a") == ev.optLong("peer_b")) refreshSavedSoon()
                val a = ev.optLong("peer_a")
                val b = ev.optLong("peer_b")
                val peer = if (a == Prefs.myId) b else a
                chat(peer).value.mapNotNull { it.file }.forEach { Files.forget(MeowApp.instance, it.id) }
                chat(peer).update { l -> l.filter { it.pending } }
                refresh()
            }
            "msg_read" -> {
                val peer = ev.optLong("by")
                val upTo = ev.optLong("up_to")
                chat(peer).update { l -> l.map { if (it.from == Prefs.myId && !it.pending && it.id <= upTo) it.copy(read = true, delivered = true) else it } }
            }
            "read_sync" -> { // 0.9.0: read on another of my devices (web, Windows): clear it here too
                val peer = ev.optLong("with")
                friends.update { l -> l.map { if (it.user.id == peer) it.copy(unread = 0) else it } }
                Notifier.cancelChat(peer)
            }
            "msg_delivered" -> {
                val id = ev.optLong("id")
                synchronized(chats) { chats.values.toList() }.forEach { f ->
                    if (f.value.any { it.id == id }) f.update { l -> l.map { if (it.id == id) it.copy(delivered = true) else it } }
                }
            }
            "typing" -> {
                val from = ev.optLong("from")
                typing.update { it + (from to System.currentTimeMillis() + 4000) }
            }
            "presence" -> {
                val id = ev.optLong("user_id")
                val online = ev.optBoolean("online")
                val seen = ev.optLong("last_seen")
                friends.update { l -> l.map { if (it.user.id == id) it.copy(user = it.user.copy(online = online, lastSeen = seen)) else it } }
            }
            "friend_request" -> {
                refresh()
                val from = User.from(ev.optJSONObject("from"))
                Notifier.friendRequest(from.display)
            }
            "friend_added", "friend_removed", "presence_refresh" -> refresh()
            "mute_changed" -> applyMute(ev.optLong("user_id"), ev.optLong("until"))
            "buzz_failed" -> buzzFailed.tryEmit(ev.optString("reason"))
            "error" -> {
                val ref = ev.optString("ref", "")
                if (ref.isNotEmpty()) synchronized(chats) { chats.values.toList() }.forEach { f ->
                    f.update { l -> l.map { if (it.ref == ref) it.copy(failed = true) else it } }
                }
            }
            else -> when {
                ev.optString("type").startsWith("call_") -> CallManager.onEvent(ev)
                ev.optString("type").startsWith("room_") -> app.callmeow.call.RoomManager.onEvent(ev)
            }
        }
    }
}
