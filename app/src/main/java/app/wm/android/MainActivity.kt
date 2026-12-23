package app.wm.android

import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.view.WindowCompat
import app.wm.android.ui.*
import app.wm.core.Account

class MainActivity : ComponentActivity() {
    private lateinit var store: Store
    private var scanNext = false
    private var hasAccount by mutableStateOf(false)

    private val permission = registerForActivityResult(StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) Wm.start(this, scanNext)
    }

    private val file = registerForActivityResult(OpenDocument()) { uri -> if (uri != null) import(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        store = Store(this)
        setContent {
            val state by Wm.state.collectAsState()
            var screen by rememberSaveable { mutableStateOf(Screen.MAIN) }
            LaunchedEffect(state.stage) { hasAccount = store.account != null }
            LaunchedEffect(state.stage, screen) {
                WindowCompat.getInsetsController(window, window.decorView).run {
                    val dark = screen == Screen.MAIN && state.stage == Stage.ON
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            BackHandler(screen != Screen.MAIN) { screen = when (screen) { Screen.SETTINGS -> Screen.MAIN; Screen.LICENSES -> Screen.ABOUT; else -> Screen.SETTINGS } }
            WmTheme {
                when (screen) {
                    Screen.MAIN -> MainScreen(state, !hasAccount, ::press, { screen = Screen.SETTINGS }, ::pickFile)
                    Screen.SETTINGS -> SettingsScreen(
                        store, hasAccount, { screen = it },
                        scan = { screen = Screen.MAIN; connect(scan = true) },
                        newAccount = { store.account = null; hasAccount = false; screen = Screen.MAIN; connect() },
                        import = ::pickFile
                    )
                    Screen.SNI -> SniScreen(store, { screen = Screen.SETTINGS }) { screen = Screen.MAIN; connect() }
                    Screen.KEYS -> KeysScreen(store, { screen = Screen.SETTINGS }) { screen = Screen.MAIN; connect() }
                    Screen.LOG -> LogScreen { screen = Screen.SETTINGS }
                    Screen.ABOUT -> AboutScreen({ screen = Screen.SETTINGS }) { screen = Screen.LICENSES }
                    Screen.LICENSES -> LicensesScreen { screen = Screen.ABOUT }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // the user is looking: don't wait for the next attempt
        if (Wm.state.value.stage == Stage.FAIL || Wm.state.value.stage == Stage.AGAIN) Wm.send(this, WmService.KICK)
    }

    private fun press() {
        if (Wm.state.value.stage == Stage.OFF) connect() else Wm.send(this, WmService.STOP)
    }

    /** Connects, or connects anew with the changed settings. */
    private fun connect(scan: Boolean = false) {
        scanNext = scan
        val ask = VpnService.prepare(this)
        if (ask == null) Wm.start(this, scan)
        else try { permission.launch(ask) } catch (_: Exception) { Wm.note("This phone has no VPN support") }
    }

    private fun pickFile() = try { file.launch(arrayOf("*/*")) } catch (_: Exception) {}

    private fun import(uri: Uri) {
        val text = try {
            contentResolver.openInputStream(uri)?.use { s -> ByteArray(64 * 1024).let { b -> var n = 0; while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }; String(b, 0, n) } }
        } catch (_: Exception) { null }
        val account = text?.let { Account.parseOrNull(it) }
        if (account != null) {
            store.account = account
            hasAccount = true
            Wm.note("Account: loaded from a file")
            if (Wm.state.value.stage != Stage.OFF) connect()
        }
        Toast.makeText(this, if (account != null) R.string.import_ok else R.string.import_bad, Toast.LENGTH_LONG).show()
    }
}
