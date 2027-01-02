package app.wm.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.core.content.IntentCompat
import androidx.core.view.WindowCompat
import app.wm.android.ui.*
import app.wm.core.Account
import app.wm.core.Endpoint
import app.wm.core.Exit
import app.wm.core.Protocol
import app.wm.core.Update

class MainActivity : ComponentActivity() {
    private lateinit var store: Store
    private var scanNext = false
    private var hasAccount by mutableStateOf(false)
    /** From a file opened with WM, not taken yet. */
    private var offered by mutableStateOf<Account?>(null)
    private var updateAsked by mutableStateOf(false)
    /** The user wants the update, Android's permission to install apps is still missing. */
    private var allow by mutableStateOf(false)
    /** Counts returns to WM: apps may have been installed meanwhile. */
    private var resumed by mutableIntStateOf(0)
    private val notify = registerForActivityResult(RequestPermission()) {}

    private val permission = registerForActivityResult(StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) Wm.start(this, scanNext)
    }

    private val file = registerForActivityResult(OpenDocument()) { uri -> if (uri != null) import(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        store = Store(this)
        // Psiphon is kept in the code but hidden for now: no one stays on it
        if (store.exit == Exit.PSIPHON) store.exit = Exit.CLOUDFLARE
        if (savedInstanceState == null) {
            updateAsked = intent.getBooleanExtra(UPDATE, false)
            opened(intent)
        }
        // Android restarts an app when it is given the permission: the user's yes still counts
        if (System.currentTimeMillis() - store.agreedAt in 0..10 * 60_000L && Updater.step.value == UpdateStep.Offer) {
            updateAsked = true
            allow = true
        }
        setContent {
            val state by Wm.state.collectAsState()
            var screen by rememberSaveable { mutableStateOf(Screen.MAIN) }
            var pause by remember { mutableStateOf(store.pause) }
            val found by Updater.found.collectAsState()
            val step by Updater.step.collectAsState()
            var skipped by remember { mutableStateOf(store.skipped) }
            var updateFrom by rememberSaveable { mutableStateOf(Screen.MAIN) }
            fun openUpdate(from: Screen) {
                updateFrom = from
                screen = Screen.UPDATE
                Updater.hideNote(this)
            }
            LaunchedEffect(updateAsked) { if (updateAsked) { updateAsked = false; if (Updater.found.value != null) openUpdate(Screen.MAIN) } }
            // nothing to offer any more: it has been installed, or taken back
            LaunchedEffect(found, screen) { if (screen == Screen.UPDATE && found == null) screen = Screen.SETTINGS }
            LaunchedEffect(state.stage) {
                hasAccount = store.account != null
                if (state.stage == Stage.ON) askOnce()
            }
            var exit by remember { mutableStateOf(store.exit) }
            // when WM is on, the tunnel is renewed at once
            fun go(e: Exit) {
                exit = e
                store.exit = e
                if (Wm.state.value.stage != Stage.OFF) connect()
            }
            var warpCountry by remember { mutableStateOf(store.warpCountry) }
            fun pickCountry(cc: String?) {
                warpCountry = cc
                store.warpCountry = cc
                if (exit == Exit.WARP && Wm.state.value.stage != Stage.OFF) connect()
            }
            var tor by remember { mutableStateOf(store.tor) }
            fun showTor(on: Boolean) {
                tor = on
                store.tor = on
                if (!on && exit == Exit.TOR) go(Exit.CLOUDFLARE)
            }
            var torCountry by remember { mutableStateOf(store.torCountry) }
            fun pickTorCountry(cc: String?) {
                torCountry = cc
                store.torCountry = cc
                if (exit == Exit.TOR && Wm.state.value.stage != Stage.OFF) connect()
            }
            fun leaveApps() {
                screen = Screen.MAIN
                Wm.send(this, WmService.APPS)
            }
            LaunchedEffect(state.stage, screen) {
                WindowCompat.getInsetsController(window, window.decorView).run {
                    val dark = screen == Screen.MAIN && state.stage == Stage.ON
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            fun leaveUpdate() {
                if (allow) { allow = false; store.agreedAt = 0 } else screen = updateFrom
                Updater.reset()
            }
            BackHandler(screen != Screen.MAIN) {
                when (screen) {
                    Screen.APPS -> leaveApps()
                    Screen.UPDATE -> leaveUpdate()
                    else -> screen = if (screen == Screen.SETTINGS || screen == Screen.HELP) Screen.MAIN else Screen.SETTINGS
                }
            }
            WmTheme {
                when (screen) {
                    Screen.MAIN -> MainScreen(
                        state, !hasAccount, appsSummary(remember(screen, resumed, state.stage) { AppsRule.of(this, store) }), pause, found?.name?.takeIf { it != skipped }, { openUpdate(Screen.MAIN) }, ::press, { screen = Screen.SETTINGS }, ::pickFile,
                        onApps = { screen = Screen.APPS }, exit = exit, spare = listOfNotNull(Exit.TOR.takeIf { tor }), countryOf = { if (it == Exit.TOR) torCountry else warpCountry },
                        onCountry = { e, cc -> if (e == Exit.TOR) pickTorCountry(cc) else pickCountry(cc) }, onHelp = { screen = Screen.HELP },
                        onTor = { showTor(true); go(Exit.TOR) }, onExit = ::go, onPause = { pause = it; store.pause = it },
                        onAuto = { store.backToAuto(); connect() }, onDonate = { donate(this) }
                    )
                    Screen.APPS -> AppsScreen(store, ::leaveApps)
                    Screen.UPDATE -> found?.let { u ->
                        UpdateScreen(u, step, allow, state.stage != Stage.OFF, ::leaveUpdate, { update(u) }) {
                            store.skipped = u.name
                            skipped = u.name
                            screen = Screen.MAIN
                        }
                    }
                    Screen.SETTINGS -> SettingsScreen(
                        store, found, { openUpdate(Screen.SETTINGS) }, hasAccount, store.spare != null, { screen = it },
                        scan = { store.backToAuto(); screen = Screen.MAIN; connect(scan = true) },
                        newAccount = { store.account = null; store.spareTriedAt = 0; hasAccount = false; screen = Screen.MAIN; connect() },
                        import = ::pickFile, tor = tor, onTor = ::showTor
                    )
                    Screen.SNI -> SniScreen(store, { screen = Screen.SETTINGS }) { screen = Screen.MAIN; connect() }
                    Screen.KEYS -> KeysScreen(store, { screen = Screen.SETTINGS }) { screen = Screen.MAIN; connect() }
                    Screen.PROTOCOL -> ProtocolScreen(store, { screen = Screen.SETTINGS }) { screen = Screen.MAIN; connect() }
                    Screen.ADDRESS -> AddressScreen(store, { screen = Screen.SETTINGS }, { screen = Screen.SCANNER }) { screen = Screen.MAIN; connect() }
                    Screen.SCANNER -> ScannerScreen(store, { screen = Screen.SETTINGS }) { w ->
                        store.protocol = if (w.awg) Protocol.AWG else if (w.http2) Protocol.H2 else Protocol.H3
                        store.fixed = Endpoint(w.host, w.port)
                        if (!w.awg) store.sni = w.sni
                        screen = Screen.MAIN
                        connect()
                    }
                    Screen.LICENSE -> LicenseScreen(store, { screen = Screen.SETTINGS }, ::connect) {
                        // Cloudflare takes a key off a device only together with the device
                        store.license = null
                        store.dropAccounts()
                        hasAccount = false
                        screen = Screen.MAIN
                        connect()
                    }
                    Screen.SHARE -> ShareScreen(store) { screen = Screen.SETTINGS }
                    Screen.PSIPHON -> PsiphonScreen({ screen = Screen.SETTINGS }) {
                        if (Wm.state.value.stage != Stage.OFF) Wm.send(this, WmService.STOP)
                        CheckService.start(this)
                    }
                    Screen.TORCHECK -> TorScreen({ screen = Screen.SETTINGS }) {
                        if (Wm.state.value.stage != Stage.OFF) Wm.send(this, WmService.STOP)
                        TorCheckService.start(this)
                    }
                    Screen.HELP -> HelpScreen { screen = Screen.MAIN }
                    Screen.LOG -> LogScreen { screen = Screen.SETTINGS }
                    Screen.ABOUT -> AboutScreen { screen = Screen.SETTINGS }
                }
                offered?.let { a -> TakeAccount(hasAccount, { offered = null }) { offered = null; screen = Screen.MAIN; take(a) } }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(UPDATE, false)) updateAsked = true
        opened(intent)
    }

    /** After the user's yes: Android's permission first, if there is none, then the download. */
    private fun update(u: Update) {
        allow = !Updater.mayInstall(this)
        store.agreedAt = if (allow) System.currentTimeMillis() else 0
        if (!allow) Updater.start(this, u)
    }

    override fun onPause() {
        super.onPause()
        if (Updater.screen === this) Updater.screen = null
    }

    override fun onResume() {
        super.onResume()
        resumed++
        Updater.onResume(this)
        if (allow && Updater.mayInstall(this)) Updater.found.value?.let { update(it) }
        // a torrent client may be new here
        Wm.send(this, WmService.APPS)
        // the user is looking: don't wait for the next attempt or the next look at the quicker ways
        if (Wm.state.value.let { it.stage == Stage.FAIL || it.stage == Stage.AGAIN || it.stage == Stage.NOEXIT || it.awg }) Wm.send(this, WmService.KICK)
    }

    /**
     * After the first connection: may WM show its notification; the next time:
     * may it work with the screen off. One question at a time, each only once.
     */
    private fun askOnce() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && store.firstTime("notify")) {
            notify.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName) && store.firstTime("battery")) {
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) } catch (_: Exception) {}
        }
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

    private fun read(uri: Uri): Account? = try {
        contentResolver.openInputStream(uri)?.use { s -> ByteArray(64 * 1024).let { b -> var n = 0; while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }; String(b, 0, n) } }
    } catch (_: Exception) { null }?.let { Account.parseOrNull(it) }

    private fun import(uri: Uri) = take(read(uri))

    private fun take(account: Account?) {
        val new = account != null && store.adopt(account)
        if (new) {
            hasAccount = true
            Wm.note("Account: loaded from a file")
            if (Wm.state.value.stage != Stage.OFF) connect()
        }
        Toast.makeText(this, if (new) R.string.import_ok else if (account != null) R.string.import_same else R.string.import_bad, Toast.LENGTH_LONG).show()
    }

    /** A file opened with WM or sent to it: nothing happens before the user's yes. */
    private fun opened(i: Intent) {
        if (i.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val uri = when (i.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java)
            else -> null
        } ?: return
        offered = read(uri)
        if (offered == null) Toast.makeText(this, R.string.import_bad, Toast.LENGTH_LONG).show()
    }

    companion object {
        /** Extra: open the update screen. */
        const val UPDATE = "update"
    }
}
