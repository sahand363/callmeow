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
    val kind: String = "text", // text | sticker | buzz | image | file | voice
    val file: FileInfo? = null, // image, file and voice messages; body is the file name
    val localUri: String? = null, // our own photo/file while it uploads
) {
    val pending: Boolean get() = id < 0
    val isText: Boolean get() = kind == "text"
    val isMedia: Boolean get() = kind == "image" || kind == "file" || kind == "voice"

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
            file = o.optJSONObject("file")?.let { FileInfo.from(it) },
        )
    }
}

/** A photo or file kept on the server. expired = deleted after the retention period. */
data class FileInfo(
    val id: Long,
    val name: String,
    val mime: String,
    val size: Long,
    val expired: Boolean = false,
    val durationMs: Long = 0, // voice messages
) {
    val isImage: Boolean get() = mime.startsWith("image/")

    companion object {
        fun from(o: JSONObject) = FileInfo(
            o.optLong("id"), o.optString("name"), o.optString("mime", "application/octet-stream"),
            o.optLong("size"), o.optBoolean("expired"), o.optLong("duration_ms"),
        )
    }
}

/** The server's upload limits for this user, from /api/me (0 = not known yet). */
data class FileLimits(val maxBytes: Long = 0, val weekQuota: Long = 0, val weekRemaining: Long = -1, val resetsAt: Long = 0) {
    companion object {
        fun from(o: JSONObject?) = if (o == null) FileLimits() else FileLimits(
            o.optLong("max_bytes"), o.optLong("week_quota"), o.optLong("week_remaining", -1), o.optLong("resets_at"),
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
