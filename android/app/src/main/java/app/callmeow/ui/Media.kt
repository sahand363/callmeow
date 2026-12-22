package app.callmeow.ui

import android.content.Context
import android.os.Build
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Done
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.HideImage
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.foundation.layout.height
import android.net.Uri
import app.callmeow.net.VoicePlayer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.callmeow.R
import app.callmeow.net.DataUsage
import app.callmeow.net.FileInfo
import app.callmeow.net.Files
import app.callmeow.net.Msg
import kotlinx.coroutines.launch
import java.io.File

/** Saves a photo or file: Android 10+ straight to Downloads/CallMeow, older phones via "save as". */
@Composable
fun rememberSaveAction(): (Msg) -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var waiting by remember { mutableStateOf<File?>(null) }
    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val src = waiting
        waiting = null
        if (uri != null && src != null) scope.launch {
            toast(ctx, if (Files.copyTo(ctx, src, uri)) R.string.saved else R.string.save_failed)
        }
    }
    return remember(ctx) {
        { m: Msg ->
            val f = m.file
            if (f != null && !m.pending) scope.launch {
                val file = Files.fetch(ctx, f)
                when {
                    file == null -> toast(ctx, if (f.id in Files.expired.value) R.string.file_expired else R.string.download_failed)
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                        toast(ctx, if (Files.saveToDownloads(ctx, f, file)) R.string.saved_to_downloads else R.string.save_failed)
                    else -> {
                        waiting = file
                        saveAs.launch(f.name)
                    }
                }
            }
        }
    }
}

private fun toast(ctx: Context, res: Int) = Toast.makeText(ctx, res, Toast.LENGTH_SHORT).show()

/** Opens a received file with another app, downloading it first. */
private fun openFile(ctx: Context, scope: kotlinx.coroutines.CoroutineScope, f: FileInfo) {
    scope.launch {
        val file = Files.fetch(ctx, f)
        if (file == null) {
            toast(ctx, if (f.id in Files.expired.value) R.string.file_expired else R.string.download_failed)
            return@launch
        }
        runCatching { ctx.startActivity(Files.openIntent(ctx, f, file)) }.onFailure { toast(ctx, R.string.no_app_to_open) }
    }
}

@Composable
private fun StatusIcon(m: Msg, tint: Color) {
    Icon(
        when {
            m.failed -> Icons.Rounded.ErrorOutline
            m.pending -> Icons.Rounded.Schedule
            m.read -> Icons.Rounded.DoneAll
            else -> Icons.Rounded.Done
        },
        null, Modifier.size(14.dp), tint = tint,
    )
}

/** A photo or file message: picture preview or file card, with upload/download progress. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaBubble(
    m: Msg,
    mine: Boolean,
    quoted: String?,
    onReply: () -> Unit,
    onDelete: () -> Unit,
    onSave: (Msg) -> Unit,
    onView: (Msg) -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val f = m.file
    val expiredIds by Files.expired.collectAsState()
    val uploads by Files.uploads.collectAsState()
    val downloads by Files.downloads.collectAsState()
    val expired = f == null || f.expired || f.id in expiredIds
    val upProgress = m.ref?.let { uploads[it] }
    val downProgress = f?.let { downloads[it.id] }
    var open by remember { mutableStateOf(false) }
    var askDelete by remember { mutableStateOf(false) }
    val time = DateUtils.formatDateTime(ctx, m.createdAt, DateUtils.FORMAT_SHOW_TIME)

    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Box {
            val shape = RoundedCornerShape(
                topStart = 18.dp, topEnd = 18.dp,
                bottomStart = if (mine) 18.dp else 4.dp,
                bottomEnd = if (mine) 4.dp else 18.dp,
            )
            val bg = if (mine) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHigh
            val fg = if (mine) Color.White else MaterialTheme.colorScheme.onSurface
            if (m.kind == "image" && !expired) {
                var force by remember { mutableIntStateOf(0) }
                var bmp by remember(f?.id, m.ref) { mutableStateOf<ImageBitmap?>(null) }
                LaunchedEffect(f?.id, m.localUri, force) {
                    bmp = Files.image(ctx, m, 720, force = force > 0)?.asImageBitmap()
                }
                Column(
                    Modifier
                        .widthIn(max = 260.dp)
                        .clip(shape)
                        .background(bg)
                        .combinedClickable(
                            onClick = {
                                when {
                                    bmp != null && !m.pending -> onView(m)
                                    bmp == null && downProgress == null && !m.pending -> force++
                                }
                            },
                            onLongClick = { open = true },
                        ),
                ) {
                    if (quoted != null) Quote(quoted, fg)
                    Box(contentAlignment = Alignment.Center) {
                        val b = bmp
                        if (b != null) {
                            Image(
                                b, stringResource(R.string.photo),
                                Modifier.widthIn(min = 120.dp, max = 260.dp).aspectRatio((b.width.toFloat() / b.height).coerceIn(0.5f, 2f)),
                                contentScale = ContentScale.Crop,
                            )
                        } else {
                            Box(Modifier.size(220.dp, 160.dp), contentAlignment = Alignment.Center) {
                                if (downProgress == null && !m.pending) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(Icons.Rounded.Download, null, tint = fg)
                                        Text(DataUsage.format(f?.size ?: 0), color = fg, fontSize = 12.sp)
                                    }
                                }
                            }
                        }
                        ProgressOverlay(upProgress, downProgress, onCancel = { Files.cancel(m.ref) })
                        TimeChip(time, m, mine, Modifier.align(Alignment.BottomEnd))
                    }
                }
            } else if (m.kind == "voice" && !expired) {
                Column(
                    Modifier
                        .widthIn(min = 220.dp, max = 290.dp)
                        .clip(shape)
                        .background(bg)
                        .combinedClickable(onClick = {}, onLongClick = { open = true })
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    if (quoted != null) Quote(quoted, fg)
                    VoiceRow(m, fg, upProgress, downProgress)
                    Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                        Text(time, color = fg.copy(alpha = 0.7f), fontSize = 11.sp)
                        if (mine) {
                            Spacer(Modifier.width(4.dp))
                            StatusIcon(m, if (m.read) Color.White else fg.copy(alpha = 0.7f))
                        }
                    }
                }
            } else {
                Column(
                    Modifier
                        .widthIn(min = 200.dp, max = 290.dp)
                        .clip(shape)
                        .background(bg)
                        .combinedClickable(
                            onClick = { if (!m.pending && !expired && downProgress == null) f?.let { openFile(ctx, scope, it) } },
                            onLongClick = { open = true },
                        )
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                ) {
                    if (quoted != null) Quote(quoted, fg)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.size(44.dp).clip(CircleShape).background(fg.copy(alpha = 0.15f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            val p = upProgress ?: downProgress
                            when {
                                p != null -> {
                                    CircularProgressIndicator(progress = { p }, Modifier.size(40.dp), color = fg, strokeWidth = 3.dp)
                                    if (upProgress != null) {
                                        IconButton(onClick = { Files.cancel(m.ref) }, Modifier.size(40.dp)) {
                                            Icon(Icons.Rounded.Close, stringResource(R.string.cancel), tint = fg, modifier = Modifier.size(18.dp))
                                        }
                                    }
                                }
                                expired -> Icon(
                                    when (m.kind) {
                                        "image" -> Icons.Rounded.HideImage
                                        "voice" -> Icons.Rounded.MicOff
                                        else -> Icons.AutoMirrored.Rounded.InsertDriveFile
                                    },
                                    null, tint = fg.copy(alpha = 0.6f),
                                )
                                m.kind == "image" -> Icon(Icons.Rounded.Image, null, tint = fg)
                                else -> Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, null, tint = fg)
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f, fill = false)) {
                            Text(if (m.kind == "voice") stringResource(R.string.voice_message) else m.body.ifBlank { f?.name.orEmpty() }, color = fg, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(
                                if (expired) stringResource(R.string.file_expired) else DataUsage.format(f?.size ?: 0),
                                color = fg.copy(alpha = 0.75f), fontSize = 12.sp,
                            )
                        }
                    }
                    Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                        Text(time, color = fg.copy(alpha = 0.7f), fontSize = 11.sp)
                        if (mine) {
                            Spacer(Modifier.width(4.dp))
                            StatusIcon(m, if (m.read) Color.White else fg.copy(alpha = 0.7f))
                        }
                    }
                }
            }
            DropdownMenu(open, { open = false }) {
                if (!m.pending) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.reply)) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Reply, null) },
                        onClick = { open = false; onReply() },
                    )
                }
                if (!m.pending && !expired) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.save)) },
                        leadingIcon = { Icon(Icons.Rounded.Download, null) },
                        onClick = { open = false; onSave(m) },
                    )
                }
                DropdownMenuItem(
                    text = { Text(stringResource(if (m.pending && !m.failed) R.string.cancel_upload else R.string.delete_for_everyone), color = Berry) },
                    leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = Berry) },
                    onClick = {
                        open = false
                        if (m.pending) onDelete() else askDelete = true
                    },
                )
            }
        }
    }
    if (askDelete) DeleteDialog({ askDelete = false }, onDelete)
}

/** Play / pause, a seek bar and the time of a voice message. */
@Composable
private fun VoiceRow(m: Msg, fg: Color, upProgress: Float?, downProgress: Float?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val f = m.file
    val key = f?.id?.takeIf { it > 0 }?.toString() ?: m.ref.orEmpty()
    val player by VoicePlayer.state.collectAsState()
    val current = player.key == key && key.isNotEmpty()
    val total = if (current && player.durationMs > 0) player.durationMs else (f?.durationMs ?: 0)
    val pos = if (current) player.positionMs else 0
    var loading by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(44.dp).clip(CircleShape).background(fg.copy(alpha = 0.15f)), contentAlignment = Alignment.Center) {
            val p = upProgress ?: downProgress
            when {
                upProgress != null -> {
                    CircularProgressIndicator(progress = { upProgress }, Modifier.size(40.dp), color = fg, strokeWidth = 3.dp)
                    IconButton(onClick = { Files.cancel(m.ref) }, Modifier.size(40.dp)) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.cancel), tint = fg, modifier = Modifier.size(18.dp))
                    }
                }
                p != null || loading -> CircularProgressIndicator(Modifier.size(36.dp), color = fg, strokeWidth = 3.dp)
                else -> IconButton(
                    onClick = {
                        val local = m.localUri?.let { Uri.parse(it).path }?.let { File(it) }?.takeIf { it.exists() }
                        if (local != null) {
                            VoicePlayer.toggle(ctx, key, local)
                        } else if (f != null && f.id > 0) {
                            loading = true
                            scope.launch {
                                val file = Files.fetch(ctx, f)
                                loading = false
                                if (file == null) toast(ctx, if (f.id in Files.expired.value) R.string.file_expired else R.string.download_failed)
                                else VoicePlayer.toggle(ctx, key, file)
                            }
                        }
                    },
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        if (current && player.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        stringResource(if (current && player.playing) R.string.pause else R.string.play),
                        tint = fg,
                    )
                }
            }
        }
        Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f)) {
            Slider(
                value = if (total > 0) (pos.toFloat() / total).coerceIn(0f, 1f) else 0f,
                onValueChange = { v -> if (current) VoicePlayer.seek(key, v) },
                enabled = current,
                colors = SliderDefaults.colors(
                    thumbColor = fg, activeTrackColor = fg, inactiveTrackColor = fg.copy(alpha = 0.3f),
                    disabledThumbColor = fg.copy(alpha = 0.7f), disabledActiveTrackColor = fg.copy(alpha = 0.7f),
                    disabledInactiveTrackColor = fg.copy(alpha = 0.3f),
                ),
                modifier = Modifier.height(28.dp),
            )
            Text(
                if (current) VoicePlayer.format(pos) + " / " + VoicePlayer.format(total) else VoicePlayer.format(total),
                color = fg.copy(alpha = 0.8f), fontSize = 12.sp,
            )
        }
    }
}

@Composable
private fun Quote(text: String, fg: Color) {
    Text(
        text, color = fg.copy(alpha = 0.85f), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .padding(6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(fg.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
    )
}

@Composable
private fun ProgressOverlay(up: Float?, down: Float?, onCancel: () -> Unit) {
    val p = up ?: down ?: return
    Box(Modifier.size(52.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(progress = { p }, Modifier.size(46.dp), color = Color.White, strokeWidth = 3.dp)
        if (up != null) {
            IconButton(onClick = onCancel) { Icon(Icons.Rounded.Close, stringResource(R.string.cancel), tint = Color.White) }
        }
    }
}

@Composable
private fun TimeChip(time: String, m: Msg, mine: Boolean, modifier: Modifier) {
    Row(
        modifier
            .padding(6.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black.copy(alpha = 0.4f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(time, color = Color.White, fontSize = 11.sp)
        if (mine) {
            Spacer(Modifier.width(4.dp))
            StatusIcon(m, Color.White)
        }
    }
}

/** Full-screen photo with pinch to zoom. */
@Composable
fun ImageViewer(m: Msg, onDismiss: () -> Unit, onSave: (Msg) -> Unit) {
    val ctx = LocalContext.current
    var bmp by remember(m.id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(m.id) { bmp = Files.image(ctx, m, 2048, force = true)?.asImageBitmap() }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            val b = bmp
            if (b == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            } else {
                Image(
                    b, stringResource(R.string.photo),
                    Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                scale = (scale * zoom).coerceIn(1f, 6f)
                                offset = if (scale == 1f) Offset.Zero else offset + pan
                            }
                        }
                        .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                    contentScale = ContentScale.Fit,
                )
            }
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, stringResource(R.string.close), tint = Color.White) }
                IconButton(onClick = { onSave(m) }) { Icon(Icons.Rounded.Download, stringResource(R.string.save), tint = Color.White) }
            }
        }
    }
}

/** Why an upload didn't go through, in plain words. */
@Composable
fun UploadErrorDialog(e: Files.UploadError, saved: Boolean = false, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val text = when {
        saved && e.code == "quota_exceeded" -> stringResource(R.string.err_saved_full, DataUsage.format(e.remaining))
        else -> when (e.code) {
        "file_too_large" -> stringResource(R.string.err_file_too_large, e.name, DataUsage.format(e.maxBytes))
        "quota_exceeded" -> stringResource(
            R.string.err_quota,
            DataUsage.format(e.remaining),
            if (e.resetsAt > 0) DateUtils.formatDateTime(ctx, e.resetsAt, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE) else "—",
        )
        "server_disk_full" -> stringResource(R.string.err_disk_full)
        else -> stringResource(R.string.err_upload_failed, e.name)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Text("\uD83D\uDE3F", fontSize = 32.sp) },
        title = { Text(stringResource(if (e.code == "quota_exceeded") R.string.err_quota_title else R.string.err_upload_title)) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) } },
    )
}
