package app.callmeow.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ApiError(val code: String, val status: Int) : Exception(code)

object Api {
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val JSON = "application/json; charset=utf-8".toMediaType()

    fun base(server: String = Prefs.server): String = normalizeServer(server)

    /** "1.2.3.4:8443" -> "http://1.2.3.4:8443", keeps https:// when given. */
    fun normalizeServer(input: String): String {
        var s = input.trim().trimEnd('/')
        if (s.isEmpty()) return s
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://$s"
        return s
    }

    private fun call(b: Request.Builder): String {
        val t = Prefs.token
        if (t.isNotEmpty()) b.header("Authorization", "Bearer $t")
        http.newCall(b.build()).execute().use { r ->
            val s = r.body?.string() ?: ""
            if (!r.isSuccessful) {
                val e = runCatching { JSONObject(s).optString("error") }.getOrNull().orEmpty()
                if (r.code == 401 && Prefs.token.isNotEmpty() && e == "unauthorized") Store.onUnauthorized()
                throw ApiError(e.ifEmpty { "http_${r.code}" }, r.code)
            }
            return s
        }
    }

    suspend fun get(path: String, server: String = Prefs.server): String = withContext(Dispatchers.IO) {
        call(Request.Builder().url(base(server) + path))
    }

    suspend fun post(path: String, body: JSONObject, server: String = Prefs.server): String = withContext(Dispatchers.IO) {
        call(Request.Builder().url(base(server) + path).post(body.toString().toRequestBody(JSON)))
    }

    suspend fun obj(path: String, server: String = Prefs.server) = JSONObject(get(path, server))
    suspend fun arr(path: String) = JSONArray(get(path))
    suspend fun postObj(path: String, body: JSONObject, server: String = Prefs.server) = JSONObject(post(path, body, server))
}

fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
fun json(vararg pairs: Pair<String, Any?>): JSONObject = JSONObject().apply { pairs.forEach { put(it.first, it.second ?: JSONObject.NULL) } }
