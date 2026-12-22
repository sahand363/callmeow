package app.callmeow

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import app.callmeow.call.CallActivity
import app.callmeow.call.CallManager
import app.callmeow.net.MeowService
import app.callmeow.net.Prefs
import app.callmeow.net.Socket
import app.callmeow.net.Store
import app.callmeow.net.User
import app.callmeow.ui.ChatScreen
import app.callmeow.ui.HomeScreen
import app.callmeow.ui.MeowTheme
import app.callmeow.ui.RequestsScreen
import app.callmeow.ui.SettingsScreen
import app.callmeow.ui.SetupScreen
import kotlinx.coroutines.flow.MutableStateFlow

sealed class Screen {
    data object Home : Screen()
    data class Chat(val peer: Long) : Screen()
    data object Requests : Screen()
    data object Settings : Screen()
}

class MainActivity : AppCompatActivity() {

    private val openChat = MutableStateFlow(0L)
    private var pendingCall: Pair<User, Boolean>? = null
    private var pendingRoom: (() -> Unit)? = null

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val callPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val call = pendingCall
        pendingCall = null
        val room = pendingRoom
        pendingRoom = null
        if (res[Manifest.permission.RECORD_AUDIO] != false) {
            if (call != null) CallManager.startOutgoing(call.first, call.second)
            room?.invoke()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        readIntent(intent)
        setContent { MeowTheme { Root() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        if (Prefs.loggedIn) {
            Socket.poke()
            if (CallManager.busy) startActivity(Intent(this, CallActivity::class.java))
            else if (app.callmeow.call.RoomManager.inRoom) startActivity(Intent(this, app.callmeow.call.RoomActivity::class.java))
        }
    }

    private fun readIntent(i: Intent?) {
        val peer = i?.getLongExtra("chat", 0L) ?: 0L
        if (peer != 0L) openChat.value = peer
    }

    fun call(user: User, video: Boolean) {
        val need = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (video) add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) CallManager.startOutgoing(user, video)
        else {
            pendingCall = user to video
            callPermissions.launch(need.toTypedArray())
        }
    }

    /** Group calls (0.7.0): asks for the microphone (and camera) first, then [then]. */
    fun withCallPermissions(video: Boolean, then: () -> Unit) {
        val need = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (video) add(Manifest.permission.CAMERA)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
        }.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) then()
        else {
            pendingRoom = then
            callPermissions.launch(need.toTypedArray())
        }
    }

    fun afterLogin() {
        Store.start()
        MeowService.start(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    val batteryOptimized: Boolean
        get() {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            return !pm.isIgnoringBatteryOptimizations(packageName)
        }

    @SuppressLint("BatteryLife")
    fun askBattery() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
        }
    }

    @Composable
    private fun Root() {
        var loggedIn by remember { mutableStateOf(Prefs.loggedIn) }
        val loggedOut by Store.loggedOut.collectAsState()
        LaunchedEffect(loggedOut) { if (loggedOut) loggedIn = false }

        if (!loggedIn) {
            SetupScreen(onDone = {
                loggedIn = true
                afterLogin()
            })
            return
        }

        val stack = remember { mutableStateListOf<Screen>(Screen.Home) }
        val chatRequest by openChat.collectAsState()
        LaunchedEffect(chatRequest) {
            if (chatRequest != 0L) {
                stack.removeAll { it is Screen.Chat }
                stack.add(Screen.Chat(chatRequest))
                openChat.value = 0L
            }
        }
        BackHandler(enabled = stack.size > 1) { stack.removeAt(stack.lastIndex) }
        val back: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }

        when (val s = stack.last()) {
            Screen.Home -> HomeScreen(
                openChat = { stack.add(Screen.Chat(it)) },
                openRequests = { stack.add(Screen.Requests) },
                openSettings = { stack.add(Screen.Settings) },
                call = { u, v -> call(u, v) },
                activity = this,
            )
            is Screen.Chat -> ChatScreen(s.peer, back = back, call = { u, v -> call(u, v) })
            Screen.Requests -> RequestsScreen(back = back)
            Screen.Settings -> SettingsScreen(back = back, activity = this)
        }
    }
}
