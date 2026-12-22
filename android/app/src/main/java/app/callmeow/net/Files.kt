package app.callmeow.net

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** Upload and download of photos and files, with progress, cancel and a small on-disk cache. */
object Files {
    /** Images up to this size load by themselves; bigger ones wait for a tap (data saving). */
    const val AUTO_DOWNLOAD_BYTES = 15L * 1024 * 1024

    data class UploadError(val code: String, val name: String, val maxBytes: Long = 0, val remaining: Long = 0, val resetsAt: Long = 0)

    /** ref of a pending message -> upload progress 0..1 */
    val uploads = MutableStateFlow<Map<String, Float>>(emptyMap())
    /** file id -> download progress 0..1 */
    val downloads = MutableStateFlow<Map<Long, Float>>(emptyMap())
    /** files the server says are gone (expired or deleted) */
    val expired = MutableStateFlow<Set<Long>>(emptySet())
    val errors = MutableSharedFlow<UploadError>(extraBufferCapacity = 8)
    val limits = MutableStateFlow(FileLimits())

    private val calls = ConcurrentHashMap<String, Call>()
    private val bitmaps = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private val http: OkHttpClient by lazy {
        Api.http.newBuilder().writeTimeout(120, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()
    }

    // ------------------------------------------------------------------ local files

    data class Picked(val name: String, val size: Long, val mime: String)

    fun describe(ctx: Context, uri: Uri): Picked {
        var name = ""
        var size = -1L
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni) ?: ""
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        val mime = ctx.contentResolver.getType(uri)
            ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
        if (name.isBlank()) name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "file"
        return Picked(name, size, mime)
    }

    private fun safeName(n: String) = n.replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), "_").take(120).ifBlank { "file" }

    /** Where a downloaded file lives: cache/files/<id>/<name>, so apps we hand it to see the real name. */
    fun cached(ctx: Context, f: FileInfo): File = File(File(ctx.cacheDir, "files/${f.id}"), safeName(f.name))

    fun forget(ctx: Context, fileId: Long) {
        File(ctx.cacheDir, "files/$fileId").deleteRecursively()
        bitmaps.snapshot().keys.filter { it.startsWith("$fileId:") }.forEach { bitmaps.remove(it) }
    }

    // ------------------------------------------------------------------ upload

    private class StreamBody(
        private val ctx: Context,
        private val uri: Uri,
        private val type: MediaType?,
        private val size: Long,
        private val tee: File?,
        private val progress: (Float) -> Unit,
    ) : RequestBody() {
        override fun contentType() = type
        override fun contentLength() = size
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            val inp = ctx.contentResolver.openInputStream(uri) ?: throw IOException("can't read file")
            val out = tee?.let { it.parentFile?.mkdirs(); FileOutputStream(it) }
            inp.use {
                out.use { o ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var last = 0L
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        o?.write(buf, 0, n)
                        done += n
                        if (size > 0 && done - last > 64 * 1024) {
                            last = done
                            progress((done.toFloat() / size).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            progress(1f)
        }
    }

    sealed class UploadResult {
        data class Ok(val message: Msg) : UploadResult()
        data class Rejected(val error: UploadError) : UploadResult()
        object Cancelled : UploadResult()
        object Failed : UploadResult()
    }

    /** Streams the file to the server, which writes the message and sends it to the friend. */
    suspend fun upload(ctx: Context, peer: Long, uri: Uri, p: Picked, kind: String, replyTo: Long, ref: String, durationMs: Long = 0): UploadResult =
        withContext(Dispatchers.IO) {
            uploads.update { it + (ref to 0f) }
            // keep a copy of our own photos and voice messages so they don't have to come back down from the server
            val tee = if (kind == "image" || kind == "voice") File(ctx.cacheDir, "files/up/$ref") else null
            try {
                val url = (Api.base() + "/api/files").toHttpUrl().newBuilder()
                    .addQueryParameter("to", peer.toString())
                    .addQueryParameter("kind", kind)
                    .addQueryParameter("name", p.name)
                    .addQueryParameter("reply_to", replyTo.toString())
                    .addQueryParameter("ref", ref)
                    .apply { if (kind == "voice") addQueryParameter("duration_ms", durationMs.toString()) }
                    .build()
                val body = StreamBody(ctx, uri, p.mime.toMediaTypeOrNull(), p.size, tee) { f -> uploads.update { it + (ref to f) } }
                val call = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer ${Prefs.token}").post(body).build())
                calls[ref] = call
                call.execute().use { r ->
                    val s = r.body?.string().orEmpty()
                    val o = runCatching { JSONObject(s) }.getOrNull() ?: JSONObject()
                    when {
                        r.isSuccessful -> {
                            val m = Msg.from(o.getJSONObject("message"))
                            m.file?.let { f -> tee?.let { t -> cached(ctx, f).also { it.parentFile?.mkdirs(); t.renameTo(it) } } }
                            UploadResult.Ok(m)
                        }
                        r.code == 413 || r.code == 507 -> UploadResult.Rejected(
                            UploadError(
                                o.optString("error").ifBlank { if (r.code == 413) "file_too_large" else "server_disk_full" },
                                p.name, o.optLong("max_bytes"), o.optLong("remaining_bytes"), o.optLong("resets_at"),
                            ),
                        )
                        r.code == 401 -> { Store.onUnauthorized(); UploadResult.Failed }
                        else -> UploadResult.Rejected(UploadError(o.optString("error").ifBlank { "upload_failed" }, p.name))
                    }
                }
            } catch (e: Exception) {
                if (calls[ref]?.isCanceled() == true) UploadResult.Cancelled else UploadResult.Failed
            } finally {
                calls.remove(ref)
                uploads.update { it - ref }
                tee?.delete()
            }
        }

    fun cancel(ref: String?) {
        if (ref != null) calls[ref]?.cancel()
    }

    // ------------------------------------------------------------------ download

    /** Downloads (resuming a partial download) into the cache and returns the file, or null. */
    suspend fun fetch(ctx: Context, f: FileInfo): File? = withContext(Dispatchers.IO) {
        val dst = cached(ctx, f)
        if (dst.exists() && dst.length() == f.size) return@withContext dst
        if (f.expired || f.id in expired.value) return@withContext null
        if (f.id in downloads.value) return@withContext null // already on its way
        downloads.update { it + (f.id to 0f) }
        val part = File(dst.parentFile, dst.name + ".part")
        try {
            dst.parentFile?.mkdirs()
            val have = if (part.exists()) part.length() else 0L
            val b = Request.Builder().url(Api.base() + "/api/files/${f.id}").header("Authorization", "Bearer ${Prefs.token}")
            if (have > 0) b.header("Range", "bytes=$have-")
            http.newCall(b.build()).execute().use { r ->
                if (r.code == 410 || r.code == 404) {
                    expired.update { it + f.id }
                    return@withContext null
                }
                if (!r.isSuccessful) return@withContext null
                val append = r.code == 206
                val body = r.body ?: return@withContext null
                FileOutputStream(part, append).use { out ->
                    body.byteStream().use { inp ->
                        val buf = ByteArray(64 * 1024)
                        var done = if (append) have else 0L
                        var last = 0L
                        while (true) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (f.size > 0 && done - last > 128 * 1024) {
                                last = done
                                downloads.update { it + (f.id to (done.toFloat() / f.size).coerceIn(0f, 1f)) }
                            }
                        }
                    }
                }
            }
            if (part.renameTo(dst)) dst else null
        } catch (e: Exception) {
            null
        } finally {
            downloads.update { it - f.id }
        }
    }

    // ------------------------------------------------------------------ images

    private fun decode(open: () -> InputStream?, maxPx: Int, rotation: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxPx || bounds.outHeight / (sample * 2) >= maxPx) sample *= 2
        val bmp = open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) } ?: return null
        val big = maxOf(bmp.width, bmp.height)
        val scaled = if (big > maxPx) {
            val k = maxPx.toFloat() / big
            Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt().coerceAtLeast(1), (bmp.height * k).toInt().coerceAtLeast(1), true)
        } else bmp
        if (rotation == 0) return scaled
        return Bitmap.createBitmap(scaled, 0, 0, scaled.width, scaled.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
    }

    private fun rotationOf(open: () -> InputStream?): Int = runCatching {
        open()?.use { s ->
            when (ExifInterface(s).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } ?: 0
    }.getOrDefault(0)

    /**
     * A downscaled picture for a message: our own pending photo straight from the phone,
     * otherwise from the cache, downloading it first when small enough (or when [force]).
     */
    suspend fun image(ctx: Context, m: Msg, maxPx: Int, force: Boolean = false): Bitmap? = withContext(Dispatchers.IO) {
        val f = m.file
        val key = "${f?.id ?: m.ref}:$maxPx"
        bitmaps.get(key)?.let { return@withContext it }
        val open: () -> InputStream? = when {
            m.localUri != null -> { -> ctx.contentResolver.openInputStream(Uri.parse(m.localUri)) }
            f != null -> {
                val local = cached(ctx, f)
                val file = if (local.exists() && local.length() == f.size) local
                else if (force || f.size <= AUTO_DOWNLOAD_BYTES) fetch(ctx, f) else null
                if (file == null) return@withContext null
                ({ file.inputStream() })
            }
            else -> return@withContext null
        }
        runCatching { decode(open, maxPx, rotationOf(open)) }.getOrNull()?.also { bitmaps.put(key, it) }
    }

    // ------------------------------------------------------------------ open / save

    fun openIntent(ctx: Context, f: FileInfo, file: File): Intent {
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
        val type = f.mime.ifBlank { "application/octet-stream" }
        return Intent.createChooser(
            Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            f.name,
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Android 10+: straight into Downloads/CallMeow without any permission. False on older phones. */
    suspend fun saveToDownloads(ctx: Context, f: FileInfo, file: File): Boolean = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return@withContext false
        val r = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, f.name)
            put(MediaStore.Downloads.MIME_TYPE, f.mime.ifBlank { "application/octet-stream" })
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/CallMeow")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = r.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@withContext false
        val ok = runCatching { r.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } != null }.getOrDefault(false)
        if (ok) r.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        else r.delete(uri, null, null)
        ok
    }

    /** Older phones: the user picked a place with the system "save as" screen. */
    suspend fun copyTo(ctx: Context, file: File, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        runCatching { ctx.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } } != null }.getOrDefault(false)
    }
}
