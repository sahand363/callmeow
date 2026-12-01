package app.callmeow.net

import org.json.JSONObject

data class User(
    val id: Long,
    val phone: String,
    val name: String,
    val avatar: String,
    val online: Boolean,
    val lastSeen: Long,
) {
    val display: String get() = name.ifBlank { phone }

    companion object {
        fun from(o: JSONObject?): User = User(
            id = o?.optLong("id") ?: 0,
            phone = o?.optString("phone") ?: "",
            name = o?.optString("name") ?: "",
            avatar = o?.optString("avatar") ?: "",
            online = o?.optBoolean("online") ?: false,
            lastSeen = o?.optLong("last_seen") ?: 0,
        )
    }
}

data class Friend(
    val user: User,
    val blocked: Boolean,
    val unread: Int,
    val lastMessage: String,
    val lastAt: Long,
    val lastKind: String = "text",
    val mutedUntil: Long = 0,
) {
    val muted: Boolean get() = mutedUntil > System.currentTimeMillis()

    companion object {
        fun from(o: JSONObject) = Friend(
            user = User.from(o),
            blocked = o.optBoolean("blocked"),
            unread = o.optInt("unread"),
            lastMessage = o.optString("last_message"),
            lastAt = o.optLong("last_at"),
            lastKind = o.optString("last_kind", "text").ifBlank { "text" },
            mutedUntil = o.optLong("muted_until"),
        )
    }
}

data class Msg(
    val id: Long,
    val from: Long,
    val to: Long,
    val body: String,
    val replyTo: Long,
    val createdAt: Long,
    val editedAt: Long,
    val delivered: Boolean,
    val read: Boolean,
    val ref: String? = null,
    val failed: Boolean = false,
    val kind: String = "text", // text | sticker | buzz
) {
    val pending: Boolean get() = id < 0
    val isText: Boolean get() = kind == "text"

    companion object {
        fun from(o: JSONObject) = Msg(
            id = o.optLong("id"),
            from = o.optLong("from"),
            to = o.optLong("to"),
            body = o.optString("body"),
            replyTo = o.optLong("reply_to"),
            createdAt = o.optLong("created_at"),
            editedAt = o.optLong("edited_at"),
            delivered = o.optBoolean("delivered"),
            read = o.optBoolean("read"),
            kind = o.optString("kind", "text").ifBlank { "text" },
        )
    }
}

data class FriendReq(val id: Long, val from: User, val createdAt: Long) {
    companion object {
        fun from(o: JSONObject) = FriendReq(o.optLong("id"), User.from(o.optJSONObject("from")), o.optLong("created_at"))
    }
}

data class CallLog(
    val id: Long,
    val caller: Long,
    val callee: Long,
    val video: Boolean,
    val status: String,
    val startedAt: Long,
    val answeredAt: Long,
    val endedAt: Long,
) {
    companion object {
        fun from(o: JSONObject) = CallLog(
            o.optLong("id"), o.optLong("caller"), o.optLong("callee"), o.optBoolean("video"),
            o.optString("status"), o.optLong("started_at"), o.optLong("answered_at"), o.optLong("ended_at"),
        )
    }
}
