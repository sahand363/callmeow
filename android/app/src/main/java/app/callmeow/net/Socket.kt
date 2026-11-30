package app.callmeow.net

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/** One persistent WebSocket to the user's server: chat, presence and call signaling. */
object Socket {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var ws: WebSocket? = null
    private var wanted = false
    private var backoff = 1000L
    private var retryJob: Job? = null

    val events = MutableSharedFlow<JSONObject>(extraBufferCapacity = 512)
    val connected = MutableStateFlow(false)

    @Synchronized
    fun start() {
        wanted = true
        if (ws == null) connect()
    }

    @Synchronized
    fun stop() {
        wanted = false
        retryJob?.cancel()
        ws?.close(1000, null)
        ws = null
        connected.value = false
    }

    /** Reconnect now (network came back, app opened). */
    @Synchronized
    fun poke() {
        if (!wanted) return
        if (ws == null) {
            retryJob?.cancel()
            backoff = 1000
            connect()
        }
    }

    @Synchronized
    private fun connect() {
        if (!wanted || !Prefs.loggedIn) return
        val url = Api.base().replaceFirst("http", "ws") + "/ws?token=" + Prefs.token
        val req = try {
            Request.Builder().url(url).build()
        } catch (e: IllegalArgumentException) {
            return
        }
        ws = Api.http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (webSocket !== ws) return
                backoff = 1000
                connected.value = true
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching { JSONObject(text) }.getOrNull()?.let { events.tryEmit(it) }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 401) {
                    Store.onUnauthorized()
                    return
                }
                dropped(webSocket)
            }
        })
    }

    @Synchronized
    private fun dropped(w: WebSocket) {
        if (w !== ws) return
        ws = null
        connected.value = false
        if (!wanted) return
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(20_000)
            connect()
        }
    }

    fun send(o: JSONObject): Boolean = ws?.send(o.toString()) ?: false
}
