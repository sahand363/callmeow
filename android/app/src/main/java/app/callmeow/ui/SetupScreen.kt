package app.callmeow.ui

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.callmeow.R
import app.callmeow.net.Api
import app.callmeow.net.ApiError
import app.callmeow.net.Phones
import app.callmeow.net.Prefs
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import app.callmeow.net.json
import kotlinx.coroutines.launch
import org.json.JSONObject

private enum class Step { Server, Phone, Login, Register }

@Composable
fun SetupScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(if (Prefs.server.isEmpty()) Step.Server else Step.Phone) }
    var server by remember { mutableStateOf(Prefs.server.removePrefix("http://")) }
    var phone by remember { mutableStateOf("") }
    // the country code: from the SIM / network / phone region, changeable (0.5.0)
    var region by remember { mutableStateOf(Phones.guessRegion(ctx)) }
    var pickCountry by remember { mutableStateOf(false) }
    val cc = Phones.byRegion[region].orEmpty()
    val fullPhone = Phones.full(phone, cc)
    var name by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var pass2 by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var smsRequired by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    fun errText(e: Throwable): String = when ((e as? ApiError)?.code) {
        "wrong_credentials" -> ctx.getString(R.string.err_wrong_password)
        "phone_taken" -> ctx.getString(R.string.err_phone_taken)
        "invalid_phone" -> ctx.getString(R.string.err_invalid_phone)
        "weak_password" -> ctx.getString(R.string.err_weak_password)
        "registration_closed" -> ctx.getString(R.string.err_registration_closed)
        "invalid_code" -> ctx.getString(R.string.err_invalid_code)
        "banned" -> ctx.getString(R.string.err_banned)
        null -> ctx.getString(R.string.err_server_unreachable)
        else -> ctx.getString(R.string.err_generic)
    }

    fun go(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = ""
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                error = errText(e)
            } finally {
                busy = false
            }
        }
    }

    fun saveSession(r: JSONObject) {
        val u = r.getJSONObject("user")
        Prefs.token = r.getString("token")
        Prefs.myId = u.optLong("id")
        Prefs.myPhone = u.optString("phone")
        Prefs.myName = u.optString("name")
        onDone()
    }

    val device = "${Build.MANUFACTURER} ${Build.MODEL}"

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Spacer(Modifier.height(32.dp))
        CatAvatar(seed = 7, size = 108.dp)
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.app_name), fontSize = 30.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
        Text(
            stringResource(
                when (step) {
                    Step.Server -> R.string.setup_server_hint
                    Step.Phone -> R.string.setup_phone_hint
                    Step.Login -> R.string.setup_login_hint
                    Step.Register -> R.string.setup_register_hint
                },
            ),
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp, bottom = 28.dp),
        )

        val field = Modifier.fillMaxWidth()
        val shape = RoundedCornerShape(16.dp)
        when (step) {
            Step.Server -> OutlinedTextField(
                server, { server = it.trim() }, field, shape = shape, singleLine = true,
                label = { Text(stringResource(R.string.server_address)) },
                placeholder = { Text("1.2.3.4:8443") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            Step.Phone -> Column(field) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { pickCountry = true },
                        shape = shape,
                        modifier = Modifier.height(56.dp).padding(top = 6.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                    ) {
                        // phone numbers read left to right, also in Persian
                        Text("\u2066" + Phones.flag(region) + " +" + cc + "\u2069", fontSize = 16.sp)
                    }
                    Spacer(Modifier.width(8.dp))
                    OutlinedTextField(
                        phone, { phone = it }, Modifier.weight(1f), shape = shape, singleLine = true,
                        label = { Text(stringResource(R.string.phone_number)) },
                        placeholder = { Text(if (cc == "98") "9121234567" else "") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    )
                }
                if (phone.filter { it.isDigit() }.length >= 6) {
                    Text(
                        "\u2066" + fullPhone + "\u2069",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                        modifier = Modifier.padding(top = 6.dp, start = 4.dp),
                    )
                }
            }
            Step.Login -> OutlinedTextField(
                pass, { pass = it }, field, shape = shape, singleLine = true,
                label = { Text(stringResource(R.string.password)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Step.Register -> Column {
                OutlinedTextField(
                    name, { name = it }, field, shape = shape, singleLine = true,
                    label = { Text(stringResource(R.string.your_name)) },
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    pass, { pass = it }, field, shape = shape, singleLine = true,
                    label = { Text(stringResource(R.string.new_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    pass2, { pass2 = it }, field, shape = shape, singleLine = true,
                    label = { Text(stringResource(R.string.repeat_password)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                if (smsRequired) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        code, { code = it }, field, shape = shape, singleLine = true,
                        label = { Text(stringResource(R.string.sms_code)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    TextButton(onClick = { go { Api.post("/api/sms", json("phone" to fullPhone)) } }) {
                        Text(stringResource(R.string.send_code))
                    }
                }
            }
        }

        if (error.isNotEmpty()) {
            Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 12.dp), textAlign = TextAlign.Center)
        }
        Spacer(Modifier.height(20.dp))
        Button(
            onClick = {
                when (step) {
                    Step.Server -> go {
                        val s = Api.normalizeServer(server)
                        Api.obj("/api/app", server = s) // throws if it isn't a CallMeow server
                        Prefs.server = s
                        step = Step.Phone
                    }
                    Step.Phone -> go {
                        if (phone.filter { it.isDigit() }.length < 6) {
                            error = ctx.getString(R.string.err_invalid_phone)
                            return@go
                        }
                        val r = Api.postObj("/api/check", json("phone" to fullPhone))
                        smsRequired = r.optBoolean("sms_required")
                        step = when {
                            r.optBoolean("exists") -> Step.Login
                            !r.optBoolean("registration_open", true) -> {
                                error = ctx.getString(R.string.err_registration_closed)
                                Step.Phone
                            }
                            else -> Step.Register
                        }
                    }
                    Step.Login -> go {
                        saveSession(Api.postObj("/api/login", json("phone" to fullPhone, "password" to pass, "device" to device)))
                    }
                    Step.Register -> go {
                        when {
                            pass.length < 6 -> error = ctx.getString(R.string.err_weak_password)
                            pass != pass2 -> error = ctx.getString(R.string.err_password_mismatch)
                            else -> saveSession(
                                Api.postObj(
                                    "/api/register",
                                    json("phone" to fullPhone, "password" to pass, "name" to name, "device" to device, "code" to code),
                                ),
                            )
                        }
                    }
                }
            },
            enabled = !busy,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = shape,
        ) {
            if (busy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
            else Text(stringResource(if (step == Step.Register) R.string.create_account else if (step == Step.Login) R.string.sign_in else R.string.continue_))
        }
        if (step != Step.Server) {
            TextButton(onClick = {
                error = ""
                pass = ""
                pass2 = ""
                step = if (step == Step.Phone) Step.Server else Step.Phone
            }) { Text(stringResource(R.string.back)) }
        }
        Spacer(Modifier.height(32.dp))
    }
    if (pickCountry) CountryDialog(onPick = { region = it; pickCountry = false }, onDismiss = { pickCountry = false })
}

@Composable
private fun CountryDialog(onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val all = remember { Phones.choices(ctx) }
    var q by remember { mutableStateOf("") }
    val shown = remember(q) {
        val t = q.trim().removePrefix("+").lowercase()
        if (t.isEmpty()) all
        else all.filter { (r, c) -> c.startsWith(t) || r.lowercase() == t || Phones.regionName(r).lowercase().contains(t) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.country_code)) },
        text = {
            Column {
                OutlinedTextField(
                    q, { q = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.search_country)) },
                    shape = RoundedCornerShape(14.dp),
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(shown, key = { it.first }) { (r, c) ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onPick(r) }
                                .padding(vertical = 10.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(Phones.flag(r), fontSize = 20.sp)
                            Spacer(Modifier.width(12.dp))
                            Text(Phones.regionName(r), Modifier.weight(1f), maxLines = 1)
                            Text("\u2066+" + c + "\u2069", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
