package app.wm.android

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import app.wm.core.Exit
import app.wm.core.LocalSocks
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class Stage { OFF, SCAN, TRY, ON, AGAIN, FAIL, NONET, WIFI, NOEXIT }

/** What the main screen shows. */
data class UiState(
    val stage: Stage = Stage.OFF,
    /** TRY: number of the way being tried; 0 = the account is being created. */
    val attempt: Int = 1,
    /** TRY, ON: over AmneziaWG, the last way. */
    val awg: Boolean = false,
    /** FAIL, ON: the protocol or the address is set by hand. */
    val manual: Boolean = false,
    val done: Int = 0, val total: Int = 0, val working: Int = 0,
    /** ON: SystemClock.elapsedRealtime of the connection; TRY through Psiphon: of the start, it takes its time. */
    val since: Long = 0,
    /** ON: P-256 is used although the post-quantum exchange is chosen. */
    val classicInstead: Boolean = false,
    /** FAIL, AGAIN: the phone is on mobile data. */
    val cellular: Boolean = false,
    /** AGAIN: a whole round of attempts has failed. NONET: mobile data is off because WM asked for it. */
    val hint: Boolean = false,
    /** TRY: the way that worked here the last time is being tried. */
    val known: Boolean = false,
    /** TRY, AGAIN: on mobile data that way is silent; the others are being tried. */
    val stuck: Boolean = false,
    /** TRY, FAIL, AGAIN: without WARP, through Tor or Psiphon. */
    val spare: Exit? = null,
    /** The link was there and is gone: the apps wait (paused) or go around the tunnel (direct). */
    val paused: Boolean = false,
    val direct: Boolean = false,
    /** FAIL: there is no account yet. */
    val noAccount: Boolean = false,
    /** TRY: the tunnel is up, the exit behind it is being opened. */
    val exiting: Boolean = false,
    /** ON: two letters of the country the sites see, once it is known. */
    val country: String? = null,
    /** OFF: another VPN app took over. */
    val revoked: Boolean = false,
    /** It has been trying for a minute by now. */
    val slow: Boolean = false
) {
    /** WARP does not get through, or not for a minute at least: Tor is worth a try meanwhile. */
    val offerTor get() = spare == null && !exiting && when (stage) {
        Stage.FAIL -> true
        Stage.AGAIN -> hint || slow
        Stage.TRY, Stage.SCAN -> slow
        else -> false
    }
}

/** The state and the log shared by the service and the screens. */
object Wm {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    /** The tunnel's SOCKS5 server while it works. */
    @Volatile var socks: LocalSocks? = null

    fun set(s: UiState) { _state.value = s }

    fun note(text: String) {
        val line = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US).format(Date()) + "  " + text
        synchronized(_log) { _log.value = (_log.value + line).takeLast(500) }
    }

    fun start(c: Context, scan: Boolean = false) = ContextCompat.startForegroundService(
        c, Intent(c, WmService::class.java).setAction(if (scan) WmService.SCAN else WmService.START)
    )

    fun send(c: Context, action: String) {
        if (_state.value.stage != Stage.OFF) c.startService(Intent(c, WmService::class.java).setAction(action))
    }
}

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        killLeftovers()
        app.wm.android.ui.AccountFile.clear(this)
        Updater.init(this)
        Wm.note("WM ${BuildConfig.VERSION_NAME}, Android ${Build.VERSION.RELEASE}, ${Build.SUPPORTED_ABIS.firstOrNull()}")
    }

    /** usque and the others left by a killed WM would keep Cloudflare's session of our key busy. */
    private fun killLeftovers() {
        val dir = applicationInfo.nativeLibraryDir
        java.io.File("/proc").list()?.mapNotNull { it.toIntOrNull() }?.forEach { pid ->
            val cmd = try { java.io.File("/proc/$pid/cmdline").readText() } catch (_: Exception) { return@forEach }
            if (cmd.startsWith(dir) || cmd.startsWith("/data/app/") && cmd.contains(packageName) && (cmd.contains("libusque.so") || cmd.contains("libopera.so") || cmd.contains("libpsiphon.so") || cmd.contains("libawg.so") || cmd.contains("libtor.so") || cmd.contains("libsnowflake.so")))
                android.os.Process.killProcess(pid)
        }
        java.io.File(noBackupFilesDir, "core").listFiles()?.forEach { it.delete() }
    }
}
