package app.wm.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.wm.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What the Tor check shows; [now]: the rendezvous being tried, null = nothing runs. */
data class TorCheckState(val now: Mode? = null, val done: List<Tor.Result> = emptyList(), val network: String = "", val noNet: Boolean = false)

/**
 * Tries Tor's two rendezvous (Snowflake, Snowflake AMP) on this network, to see
 * which brings up a circuit here. Each can take a couple of minutes, so it is a
 * service; WM itself must be off, as the Arti files are used by one core at a time.
 */
class TorCheckService : Service() {
    private var cancel: Cancel? = null

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.action == STOP) { cancel?.cancel(); return START_NOT_STICKY }
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTE_ID, note(null), type)
        if (cancel != null) return START_NOT_STICKY
        val c = Cancel()
        cancel = c
        _state.value = TorCheckState(Mode.entries[0])
        Thread({
            val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wm:torcheck")
            lock.acquire(60 * 60_000L)
            try {
                run(c)
            } catch (_: Cancelled) {
                Wm.note("Check of Tor: stopped")
            } catch (e: Exception) {
                Wm.note("Check of Tor: $e")
            } finally {
                lock.release()
                _state.value = _state.value.copy(now = null)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "wm-torcheck").start()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        cancel?.cancel()
        super.onDestroy()
    }

    private fun run(c: Cancel) {
        val watch = NetWatch(this) {}
        watch.start()
        try {
            val net = (0 until 20).firstNotNullOfOrNull { watch.refresh(); watch.current ?: run { c.sleep(200); null } }
            if (net == null) { _state.value = TorCheckState(noNet = true); return }
            c.sleep(1_500)
            val store = Store(this)
            val tor = CheckService.tor(this)
            Wm.note("Check of Tor on ${net.key}, WM ${BuildConfig.VERSION_NAME}")
            val done = ArrayList<Tor.Result>()
            for (m in Mode.entries) {
                _state.value = TorCheckState(m, done.toList(), net.key)
                getSystemService(NotificationManager::class.java).notify(NOTE_ID, note(m))
                val r = tor.check(m, c)
                Wm.note("Tor, $r")
                done += r
                watch.refresh()
                if (watch.current?.key != net.key) Wm.note("The network has changed to ${watch.current?.key}")
            }
            _state.value = TorCheckState(null, done, net.key)
            done.filter { it.works }.minByOrNull { it.ms }?.let { store.torMode = it.mode.name }
            store.torLast = done.firstOrNull { it.works }?.let { "${it.mode.title}, ${it.ms / 1000} s" } ?: getString(R.string.tor_none_short)
            Wm.note("Check of Tor: ${done.count { it.works }} of ${done.size} work")
        } finally {
            watch.stop()
        }
    }

    private fun note(m: Mode?) = run {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.tor_check), NotificationManager.IMPORTANCE_LOW))
        NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_glyph).setContentTitle(getString(R.string.tor_check))
            .setContentText(m?.let { "${it.title}, ${it.ordinal + 1} / ${Mode.entries.size}" })
            .setContentIntent(PendingIntent.getActivity(this, 4, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    companion object {
        private const val STOP = "app.wm.TOR_CHECK_STOP"
        private const val CHANNEL = "torcheck"
        private const val NOTE_ID = 4
        private val _state = MutableStateFlow(TorCheckState())
        val state: StateFlow<TorCheckState> = _state

        fun start(c: Context) = ContextCompat.startForegroundService(c, Intent(c, TorCheckService::class.java))
        fun stop(c: Context) { if (_state.value.now != null) c.startService(Intent(c, TorCheckService::class.java).setAction(STOP)) }
    }
}
