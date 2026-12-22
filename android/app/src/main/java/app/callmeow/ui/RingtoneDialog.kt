package app.callmeow.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import app.callmeow.R
import app.callmeow.call.Ringtones
import app.callmeow.net.VoicePlayer
import app.callmeow.net.VoiceRecorder
import kotlinx.coroutines.launch

/** The label of the current ringtone, for the settings row. */
@Composable
fun ringtoneLabel(): String {
    val sel by Ringtones.selected.collectAsState()
    val id = sel.ifBlank { Ringtones.current() }
    return if (id == Ringtones.CUSTOM) stringResource(R.string.tone_custom)
    else stringResource(Ringtones.builtIn.firstOrNull { it.id == id }?.label ?: R.string.tone_classic)
}

/** Pick a built-in meow, record one, or choose a sound file (30 s at most). */
@Composable
fun RingtoneDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val sel by Ringtones.selected.collectAsState()
    val playing by Ringtones.previewing.collectAsState()
    var hasCustom by remember { mutableStateOf(Ringtones.hasCustom(ctx)) }
    var recording by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { Ringtones.current() }
    DisposableEffect(Unit) { onDispose { Ringtones.stopPreview() } }

    fun imported(r: Ringtones.ImportResult) {
        when (r) {
            Ringtones.ImportResult.Ok -> {
                hasCustom = true
                Toast.makeText(ctx, R.string.tone_saved, Toast.LENGTH_SHORT).show()
            }
            Ringtones.ImportResult.TooLong -> Toast.makeText(ctx, R.string.tone_too_long, Toast.LENGTH_LONG).show()
            Ringtones.ImportResult.NotAudio -> Toast.makeText(ctx, R.string.tone_not_audio, Toast.LENGTH_LONG).show()
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch { imported(Ringtones.import(ctx, uri)) }
    }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) recording = true else Toast.makeText(ctx, R.string.voice_need_mic, Toast.LENGTH_LONG).show()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.ringtone)) },
        text = {
            Column {
                LazyColumn(Modifier.heightIn(max = 340.dp)) {
                    val ids = Ringtones.builtIn.map { it.id to it.label } +
                        if (hasCustom) listOf(Ringtones.CUSTOM to R.string.tone_custom) else emptyList()
                    items(ids, key = { it.first }) { (id, label) ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { Ringtones.select(id); Ringtones.preview(ctx, id) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = sel == id, onClick = { Ringtones.select(id); Ringtones.preview(ctx, id) })
                            Text(stringResource(label), Modifier.weight(1f))
                            IconButton(onClick = { Ringtones.preview(ctx, id) }) {
                                Icon(
                                    if (playing == id) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                                    stringResource(if (playing == id) R.string.pause else R.string.play),
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.width(8.dp))
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        Ringtones.stopPreview()
                        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) recording = true
                        else askMic.launch(Manifest.permission.RECORD_AUDIO)
                    }, Modifier.weight(1f)) {
                        Icon(Icons.Rounded.Mic, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.tone_record), fontSize = 13.sp)
                    }
                    OutlinedButton(onClick = { Ringtones.stopPreview(); pick.launch("audio/*") }, Modifier.weight(1f)) {
                        Icon(Icons.Rounded.AudioFile, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.tone_file), fontSize = 13.sp)
                    }
                }
                Text(
                    stringResource(R.string.tone_hint), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.done)) } },
    )

    if (recording) RecordToneDialog(
        onDone = { uri ->
            recording = false
            if (uri != null) scope.launch { imported(Ringtones.import(ctx, uri)) }
        },
    )
}

@Composable
private fun RecordToneDialog(onDone: (Uri?) -> Unit) {
    val ctx = LocalContext.current
    val elapsed by VoiceRecorder.elapsed.collectAsState()
    val level by VoiceRecorder.level.collectAsState()
    var take by remember { mutableStateOf<java.io.File?>(null) }
    val active = elapsed >= 0
    fun stop() {
        take = VoiceRecorder.finish()?.first
        if (take == null) Toast.makeText(ctx, R.string.voice_too_short, Toast.LENGTH_SHORT).show()
    }
    LaunchedEffect(elapsed >= Ringtones.MAX_MS) { if (active && elapsed >= Ringtones.MAX_MS) stop() }
    DisposableEffect(Unit) { onDispose { VoiceRecorder.cancel(); VoicePlayer.stop() } }

    AlertDialog(
        onDismissRequest = { },
        title = { Text(stringResource(R.string.tone_record)) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Box(
                    Modifier
                        .size((56 + 24 * level).dp)
                        .clip(CircleShape)
                        .background(if (active) Berry else MaterialTheme.colorScheme.primary)
                        .clickable {
                            when {
                                active -> stop()
                                else -> {
                                    take?.delete()
                                    take = null
                                    if (!VoiceRecorder.start(ctx, Ringtones.MAX_MS, music = true)) {
                                        Toast.makeText(ctx, R.string.voice_record_failed, Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(if (active) Icons.Rounded.Stop else Icons.Rounded.Mic, null, tint = androidx.compose.ui.graphics.Color.White)
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    if (active) VoicePlayer.format(elapsed) + " / " + VoicePlayer.format(Ringtones.MAX_MS)
                    else stringResource(if (take != null) R.string.tone_recorded else R.string.tone_tap_to_record),
                    modifier = Modifier.padding(top = 12.dp),
                )
                if (active) {
                    LinearProgressIndicator(
                        progress = { (elapsed.toFloat() / Ringtones.MAX_MS).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                }
                take?.let { f ->
                    TextButton(onClick = { VoicePlayer.toggle(ctx, "tone", f) }, modifier = Modifier.padding(top = 4.dp)) {
                        Icon(Icons.Rounded.PlayArrow, null)
                        Text(stringResource(R.string.play))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = take != null && !active, onClick = {
                VoicePlayer.stop()
                onDone(take?.let { Uri.fromFile(it) })
            }) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            TextButton(onClick = {
                VoiceRecorder.cancel()
                take?.delete()
                onDone(null)
            }) { Text(stringResource(R.string.cancel)) }
        },
    )
}
