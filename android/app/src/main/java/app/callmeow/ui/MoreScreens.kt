package app.callmeow.ui

import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.material.icons.rounded.DataUsage
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Switch
import app.callmeow.net.DataUsage
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.MusicNote
import app.callmeow.net.Notifier
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.os.LocaleListCompat
import app.callmeow.BuildConfig
import app.callmeow.MainActivity
import app.callmeow.R
import app.callmeow.net.Api
import app.callmeow.net.ApiError
import app.callmeow.net.MeowService
import app.callmeow.net.Prefs
import app.callmeow.net.Store
import app.callmeow.net.json
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SimpleTop(title: String, back: () -> Unit) {
    TopAppBar(
        navigationIcon = { IconButton(onClick = back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.back)) } },
        title = { Text(title, fontWeight = FontWeight.SemiBold) },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@Composable
fun RequestsScreen(back: () -> Unit) {
    val requests by Store.requests.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) { Store.refresh() }
    Scaffold(topBar = { SimpleTop(stringResource(R.string.requests), back) }) { pad ->
        if (requests.isEmpty()) {
            Column(Modifier.padding(pad)) { Empty(stringResource(R.string.no_requests)) }
            return@Scaffold
        }
        LazyColumn(Modifier.padding(pad).fillMaxSize()) {
            items(requests, key = { it.id }) { r ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CatAvatar(r.from.id, 50.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(r.from.display, fontWeight = FontWeight.SemiBold)
                        if (r.from.name.isNotBlank()) Text(r.from.phone, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { scope.launch { runCatching { Store.respond(r, accept = false, block = true) } } }) {
                        Icon(Icons.Rounded.Block, stringResource(R.string.block), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(onClick = { scope.launch { runCatching { Store.respond(r, accept = false) } } }) {
                        Icon(Icons.Rounded.Close, stringResource(R.string.decline), tint = Berry)
                    }
                    FilledIconButton(
                        onClick = { scope.launch { runCatching { Store.respond(r, accept = true) } } },
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = Mint),
                    ) { Icon(Icons.Rounded.Check, stringResource(R.string.accept)) }
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(back: () -> Unit, activity: MainActivity) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(Prefs.myName) }
    var editName by remember { mutableStateOf(false) }
    var changePass by remember { mutableStateOf(false) }
    var pickLang by remember { mutableStateOf(false) }
    var confirmLogout by remember { mutableStateOf(false) }
    var batteryNeeded by remember { mutableStateOf(activity.batteryOptimized) }
    // re-read when coming back from Android's notification settings
    var serviceHidden by remember { mutableStateOf(Notifier.serviceHidden()) }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) serviceHidden = Notifier.serviceHidden()
        }
        lifecycle.lifecycle.addObserver(obs)
        onDispose { lifecycle.lifecycle.removeObserver(obs) }
    }
    val invisible by Store.invisible.collectAsState()
    val usage by DataUsage.totals.collectAsState()
    var confirmReset by remember { mutableStateOf(false) }
    var pickTone by remember { mutableStateOf(false) }
    var keepConnected by remember { mutableStateOf(Prefs.keepConnected) }
    var confirmNoBg by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { runCatching { DataUsage.sample() } }

    Scaffold(topBar = { SimpleTop(stringResource(R.string.settings), back) }) { pad ->
        Column(
            Modifier
                .padding(pad)
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                CatAvatar(Prefs.myId, 96.dp)
                Spacer(Modifier.height(12.dp))
                Text(name.ifBlank { Prefs.myPhone }, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Text(Prefs.myPhone, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Item(Icons.Rounded.Edit, stringResource(R.string.your_name), name) { editName = true }
            Item(Icons.Rounded.Key, stringResource(R.string.change_password), null) { changePass = true }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { scope.launch { runCatching { Store.setInvisible(!invisible) } } }
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.VisibilityOff, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.invisible), fontSize = 16.sp)
                    Text(
                        stringResource(if (invisible) R.string.invisible_on else R.string.invisible_off),
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(invisible, { on -> scope.launch { runCatching { Store.setInvisible(on) } } })
            }
            Item(
                Icons.Rounded.DataUsage,
                stringResource(R.string.data_usage),
                stringResource(R.string.data_usage_line, DataUsage.format(usage.tx), DataUsage.format(usage.rx)) + "\n" +
                    stringResource(R.string.data_usage_since, shortTime(if (usage.since > 0) usage.since else System.currentTimeMillis())),
            ) { confirmReset = true }
            Item(
                Icons.Rounded.Language, stringResource(R.string.language),
                stringResource(if (currentLang() == "fa") R.string.lang_fa else R.string.lang_en),
            ) { pickLang = true }
            if (batteryNeeded) {
                Item(Icons.Rounded.BatteryChargingFull, stringResource(R.string.battery_title), stringResource(R.string.battery_text)) {
                    activity.askBattery()
                    batteryNeeded = false
                }
            }
            Item(Icons.Rounded.MusicNote, stringResource(R.string.ringtone), ringtoneLabel()) { pickTone = true }
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { if (keepConnected) confirmNoBg = true else { Prefs.keepConnected = true; keepConnected = true; MeowService.start(ctx) } }
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.NotificationsOff, null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.keep_connected), fontSize = 16.sp)
                    Text(
                        stringResource(if (keepConnected) R.string.keep_connected_on else R.string.keep_connected_off),
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(keepConnected, { on ->
                    if (!on) confirmNoBg = true else { Prefs.keepConnected = true; keepConnected = true; MeowService.start(ctx) }
                })
            }
            if (keepConnected) Item(
                Icons.Rounded.NotificationsOff, stringResource(R.string.hide_service_title),
                stringResource(if (serviceHidden) R.string.hide_service_off else R.string.hide_service_text),
            ) { runCatching { ctx.startActivity(Notifier.serviceSettingsIntent()) } }
            Item(Icons.Rounded.Dns, stringResource(R.string.server), Prefs.server.removePrefix("http://").removePrefix("https://"), onClick = null)
            Item(Icons.Rounded.Phone, stringResource(R.string.version), BuildConfig.VERSION_NAME, onClick = null)
            HorizontalDivider(color = MaterialTheme.colorScheme.outline)
            Item(Icons.AutoMirrored.Rounded.Logout, stringResource(R.string.logout), null, danger = true) { confirmLogout = true }
            Spacer(Modifier.height(24.dp))
            Text(
                stringResource(R.string.background_note),
                modifier = Modifier.padding(horizontal = 24.dp),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(32.dp))
        }
    }

    if (pickTone) RingtoneDialog { pickTone = false }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.data_reset_question)) },
            confirmButton = { TextButton(onClick = { confirmReset = false; DataUsage.reset() }) { Text(stringResource(R.string.reset)) } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (editName) {
        var v by remember { mutableStateOf(name) }
        AlertDialog(
            onDismissRequest = { editName = false },
            title = { Text(stringResource(R.string.your_name)) },
            text = { OutlinedTextField(v, { v = it.take(40) }, singleLine = true, shape = RoundedCornerShape(14.dp)) },
            confirmButton = {
                TextButton(onClick = {
                    editName = false
                    scope.launch {
                        runCatching {
                            Api.post("/api/me", json("name" to v.trim()))
                            Prefs.myName = v.trim()
                            name = v.trim()
                        }
                    }
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { editName = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (changePass) {
        var old by remember { mutableStateOf("") }
        var new by remember { mutableStateOf("") }
        var err by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { changePass = false },
            title = { Text(stringResource(R.string.change_password)) },
            text = {
                Column {
                    OutlinedTextField(
                        old, { old = it }, singleLine = true, label = { Text(stringResource(R.string.current_password)) },
                        visualTransformation = PasswordVisualTransformation(), shape = RoundedCornerShape(14.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        new, { new = it }, singleLine = true, label = { Text(stringResource(R.string.new_password)) },
                        visualTransformation = PasswordVisualTransformation(), shape = RoundedCornerShape(14.dp),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    )
                    if (err.isNotEmpty()) Text(err, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        try {
                            Api.post("/api/me", json("old_password" to old, "new_password" to new))
                            changePass = false
                        } catch (e: Exception) {
                            err = ctx.getString(
                                when ((e as? ApiError)?.code) {
                                    "wrong_password" -> R.string.err_wrong_password
                                    "weak_password" -> R.string.err_weak_password
                                    else -> R.string.err_generic
                                },
                            )
                        }
                    }
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { changePass = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (pickLang) {
        AlertDialog(
            onDismissRequest = { pickLang = false },
            title = { Text(stringResource(R.string.language)) },
            text = {
                Column {
                    listOf("en" to R.string.lang_en, "fa" to R.string.lang_fa).forEach { (tag, label) ->
                        Text(
                            stringResource(label),
                            fontSize = 17.sp,
                            fontWeight = if (currentLang() == tag) FontWeight.Bold else FontWeight.Normal,
                            color = if (currentLang() == tag) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    pickLang = false
                                    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
                                }
                                .padding(vertical = 14.dp),
                        )
                    }
                }
            },
            confirmButton = {},
        )
    }

    if (confirmNoBg) {
        AlertDialog(
            onDismissRequest = { confirmNoBg = false },
            title = { Text(stringResource(R.string.keep_connected_q)) },
            text = { Text(stringResource(R.string.keep_connected_q_text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmNoBg = false; Prefs.keepConnected = false; keepConnected = false; MeowService.stop(ctx)
                }) { Text(stringResource(R.string.keep_connected_turn_off), color = Berry) }
            },
            dismissButton = { TextButton(onClick = { confirmNoBg = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (confirmLogout) {
        AlertDialog(
            onDismissRequest = { confirmLogout = false },
            title = { Text(stringResource(R.string.logout_question)) },
            confirmButton = { TextButton(onClick = { confirmLogout = false; Store.logout() }) { Text(stringResource(R.string.logout), color = Berry) } },
            dismissButton = { TextButton(onClick = { confirmLogout = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

private fun currentLang(): String {
    val l = AppCompatDelegate.getApplicationLocales()
    return if (!l.isEmpty && l[0]?.language == "fa") "fa" else "en"
}

@Composable
private fun Item(icon: ImageVector, title: String, value: String?, danger: Boolean = false, onClick: (() -> Unit)?) {
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (danger) Berry else MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(18.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, color = if (danger) Berry else MaterialTheme.colorScheme.onSurface)
            if (!value.isNullOrBlank()) Text(value, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
