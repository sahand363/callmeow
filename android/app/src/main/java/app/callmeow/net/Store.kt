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
    val loggedOut = MutableStateFlow(false)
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
            Socket.connected.collect { up ->
                if (up) {
                    refresh()
                    resendPending()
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
        }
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

    private fun resendPending() {
        synchronized(chats) { chats.toMap() }.forEach { (peer, flow) ->
            flow.value.filter { it.pending }.forEach { m ->
                Socket.send(json("type" to "msg_send", "to" to peer, "body" to m.body, "reply_to" to m.replyTo, "ref" to m.ref))
            }
        }
    }

    fun edit(m: Msg, body: String) {
        val t = body.trim()
        if (t.isEmpty() || m.pending) return
        Socket.send(json("type" to "msg_edit", "id" to m.id, "body" to t))
    }

    fun delete(m: Msg) {
        val peer = if (m.from == Prefs.myId) m.to else m.from
        if (m.pending) {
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
        if (now - lastTypingSent > 3000) {
            lastTypingSent = now
            Socket.send(json("type" to "typing", "to" to peer))
        }
    }

    private fun bumpFriend(peer: Long, text: String, at: Long, unreadDelta: Int) {
        friends.update { l ->
            l.map { if (it.user.id == peer) it.copy(lastMessage = text, lastAt = at, unread = it.unread + unreadDelta) else it }
                .sortedByDescending { it.lastAt }
        }
    }

    // ---------------------------------------------------------------- friends

    suspend fun addFriend(phone: String): Boolean {
        val r = Api.postObj("/api/friends/request", json("phone" to phone))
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
                chat(peer).update { l ->
                    val withoutPending = if (ref.isNotEmpty()) l.filterNot { it.ref == ref } else l
                    if (withoutPending.any { it.id == m.id }) withoutPending
                    else merge(withoutPending.filterNot { it.pending } + m, withoutPending.filter { it.pending })
                }
                val incoming = m.from == peer
                val viewing = openChat == peer && MeowApp.inForeground
                bumpFriend(peer, m.body, m.createdAt, if (incoming && !viewing) 1 else 0)
                if (incoming) {
                    typing.update { it - peer }
                    if (viewing) markRead(peer)
                    else Notifier.message(peer, friend(peer)?.user?.display ?: "", m.body)
                }
                if (friend(peer) == null) refresh()
            }
            "msg_edited" -> {
                val m = Msg.from(ev.getJSONObject("message"))
                chat(peerOf(m)).update { l -> l.map { if (it.id == m.id) m else it } }
            }
            "msg_deleted" -> {
                val id = ev.optLong("id")
                val a = ev.optLong("peer_a")
                val b = ev.optLong("peer_b")
                val peer = if (a == Prefs.myId) b else a
                chat(peer).update { l -> l.filterNot { it.id == id } }
                refresh()
            }
            "chat_cleared" -> {
                val a = ev.optLong("peer_a")
                val b = ev.optLong("peer_b")
                val peer = if (a == Prefs.myId) b else a
                chat(peer).update { l -> l.filter { it.pending } }
                refresh()
            }
            "msg_read" -> {
                val peer = ev.optLong("by")
                val upTo = ev.optLong("up_to")
                chat(peer).update { l -> l.map { if (it.from == Prefs.myId && !it.pending && it.id <= upTo) it.copy(read = true, delivered = true) else it } }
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
            "friend_added", "friend_removed" -> refresh()
            "error" -> {
                val ref = ev.optString("ref", "")
                if (ref.isNotEmpty()) synchronized(chats) { chats.values.toList() }.forEach { f ->
                    f.update { l -> l.map { if (it.ref == ref) it.copy(failed = true) else it } }
                }
            }
            else -> if (ev.optString("type").startsWith("call_")) CallManager.onEvent(ev)
        }
    }
}
