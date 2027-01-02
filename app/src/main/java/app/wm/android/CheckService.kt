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
import java.io.File

/** What the screen of the check shows; [now]: the wrapping being tried, null = nothing runs. */
data class CheckState(val now: Wrap? = null, val done: List<Psiphon.Result> = emptyList(), val network: String = "", val noNet: Boolean = false)

/**
 * Tries Psiphon's wrappings one after another. It takes up to half an hour, so
 * it is a service: the screen may be off. WM itself has to be off, as the files
 * of Psiphon's core are used by one core at a time.
 */
class CheckService : Service() {
    private var cancel: Cancel? = null

    override fun onBind(i: Intent?) = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.action == STOP) { cancel?.cancel(); return START_NOT_STICKY }
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTE_ID, note(null), type)
        if (cancel != null) return START_NOT_STICKY
        val c = Cancel()
        cancel = c
        _state.value = CheckState(Wrap.entries[0])
        Thread({
            val lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wm:check")
            lock.acquire(60 * 60_000L)
            try {
                run(c)
            } catch (_: Cancelled) {
                Wm.note("Check of Psiphon: stopped")
            } catch (e: Exception) {
                Wm.note("Check of Psiphon: $e")
            } finally {
                lock.release()
                _state.value = _state.value.copy(now = null)
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "wm-check").start()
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
            if (net == null) { _state.value = CheckState(noNet = true); return }
            // a session that has just been turned off needs a moment to leave Psiphon's files
            c.sleep(1_500)
            val store = Store(this)
            val p = psiphon(this)
            _state.value = CheckState(Wrap.entries[0], network = net.key)
            Wm.note("Check of Psiphon on ${net.key}, WM ${BuildConfig.VERSION_NAME}")
            val done = ArrayList<Psiphon.Result>()
            for (w in Wrap.entries) {
                _state.value = CheckState(w, done.toList(), net.key)
                getSystemService(NotificationManager::class.java).notify(NOTE_ID, note(w))
                val r = p.check(w, networkId(net), c)
                Wm.note("Psiphon, $r")
                done += r
                // another network in the middle: the results would be about both
                watch.refresh()
                if (watch.current?.key != net.key) Wm.note("The network has changed to ${watch.current?.key}")
            }
            _state.value = CheckState(null, done, net.key)
            store.setWraps(net.key, done.filter { it.works }.sortedBy { it.ms }.map { it.wrap })
            Wm.note("Check of Psiphon: ${done.count { it.works }} of ${done.size} work")
        } finally {
            watch.stop()
        }
    }

    private fun note(w: Wrap?) = run {
        if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.psi_check), NotificationManager.IMPORTANCE_LOW))
        NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_glyph).setContentTitle(getString(R.string.psi_check))
            .setContentText(w?.let { "${it.title}, ${it.ordinal + 1} / ${Wrap.entries.size}" })
            .setContentIntent(PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).setOnlyAlertOnce(true).build()
    }

    companion object {
        private const val STOP = "app.wm.CHECK_STOP"
        private const val CHANNEL = "check"
        private const val NOTE_ID = 3
        private val _state = MutableStateFlow(CheckState())
        val state: StateFlow<CheckState> = _state

        fun start(c: Context) = ContextCompat.startForegroundService(c, Intent(c, CheckService::class.java))
        fun stop(c: Context) { if (_state.value.now != null) c.startService(Intent(c, CheckService::class.java).setAction(STOP)) }

        /** Psiphon's core with its files and the list of servers from the APK. */
        fun psiphon(c: Context): Psiphon {
            val list = File(c.noBackupFilesDir, "psiphon-servers-${BuildConfig.VERSION_CODE}-${BuildConfig.TEST_BUILD}.txt")
            if (!list.exists()) try {
                c.noBackupFilesDir.listFiles { f -> f.name.startsWith("psiphon-servers-") }?.forEach { it.delete() }
                val part = File(list.path + ".part")
                c.assets.open("psiphon-servers.txt").use { i -> part.outputStream().use { i.copyTo(it) } }
                part.renameTo(list)
            } catch (_: java.io.IOException) {
                Wm.note("Psiphon: no list of servers inside this build")
            }
            val env = Env(File(c.applicationInfo.nativeLibraryDir), File(c.noBackupFilesDir, "core"), Wm::note)
            return Psiphon(env, File(c.noBackupFilesDir, "psiphon"), list)
        }

        /** Tor's core (wmtor) with its own Arti files and the Snowflake transport from the APK. */
        fun tor(c: Context): Tor {
            val bin = File(c.applicationInfo.nativeLibraryDir)
            val env = Env(bin, File(c.noBackupFilesDir, "core"), Wm::note)
            return Tor(env, File(c.noBackupFilesDir, "tor"), File(bin, Core.SNOWFLAKE))
        }

        /** As Psiphon names networks: what worked is remembered for each. */
        fun networkId(n: NetInfo) = if (n.cellular) "MOBILE-" + n.key.removePrefix("cell-") else if (n.key == "wifi") "WIFI" else "WIRED"
    }
}
