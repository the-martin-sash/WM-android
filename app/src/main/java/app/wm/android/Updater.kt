package app.wm.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import app.wm.core.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** Where an update stands; each kind of failure has its own words on the screen. */
sealed interface UpdateStep {
    data object Offer : UpdateStep
    data class Loading(val done: Long, val total: Long) : UpdateStep
    data object Installing : UpdateStep
    /** The file is damaged, foreign or not newer; it is gone already. */
    data object BadFile : UpdateStep
    data object NoLink : UpdateStep
    /** Android refused; [why] in its own words. */
    data class Refused(val why: String) : UpdateStep
}

/**
 * Finds, downloads, checks and installs a new version of WM. Nothing is
 * downloaded before the user has said yes on the update screen.
 */
object Updater {
    private val _found = MutableStateFlow<Update?>(null)
    /** What there is to offer. */
    val found: StateFlow<Update?> = _found
    private val _step = MutableStateFlow<UpdateStep>(UpdateStep.Offer)
    val step: StateFlow<UpdateStep> = _step

    private var work: Thread? = null
    private var cancel = Cancel()

    /** The activity on the screen: only from there may Android's question be opened. */
    @Volatile var screen: MainActivity? = null
    private var question: Intent? = null
    private var asked = false

    fun init(c: Context) {
        dir(c).deleteRecursively()
        _found.value = Store(c).update
    }

    /** Asks GitHub for a newer build and remembers the answer; through the tunnel when there is one. Blocking. */
    fun look(c: Context, store: Store, dialer: Dialer = dialer(store)): Update? {
        val u = Updates.ask(dialer, BuildConfig.VERSION_NAME, BuildConfig.TEST_BUILD, Build.SUPPORTED_ABIS.toList())
        store.update = u
        store.updatesCheckedAt = System.currentTimeMillis()
        _found.value = u
        if (u == null) c.getSystemService(NotificationManager::class.java).cancel(NOTE)
        return u
    }

    private fun dialer(store: Store): Dialer {
        // while WM is on nothing goes around the tunnel: a renewed one is waited for
        val until = SystemClock.elapsedRealtime() + 20_000
        while (store.wanted && Wm.state.value.stage != Stage.OFF && Wm.socks == null && SystemClock.elapsedRealtime() < until) Thread.sleep(300)
        Wm.socks?.let { return Dialers.socks(it) }
        if (store.wanted && Wm.state.value.stage != Stage.OFF) throw java.io.IOException("the tunnel is not up")
        return Dialer { host, port, ms ->
            val ip = Doh.resolve(host).firstOrNull() ?: throw java.io.IOException("no address of $host")
            Dialers.direct(ip).dial(host, port, ms)
        }
    }

    /** Before Android 8 the installer itself asks about unknown sources. */
    fun mayInstall(c: Context) = Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    /** The user has read about a failure; a download goes on without the screen. */
    fun reset() {
        if (_step.value !is UpdateStep.Loading && _step.value != UpdateStep.Installing) _step.value = UpdateStep.Offer
    }

    fun stop() {
        cancel.cancel()
        _step.value = UpdateStep.Offer
    }

    @Synchronized
    fun start(context: Context, u: Update) {
        val c = context.applicationContext
        if (_step.value is UpdateStep.Loading || _step.value == UpdateStep.Installing) return
        val before = work
        val stop = Cancel()
        cancel = stop
        fun set(s: UpdateStep) = synchronized(this) { if (cancel === stop && !stop.cancelled) _step.value = s }
        set(UpdateStep.Loading(0, u.size))
        work = Thread({
            before?.join()
            val file = File(dir(c).apply { mkdirs() }, "wm.apk")
            try {
                Wm.note("Update: downloading ${u.name}")
                val store = Store(c)
                var shown = 0L
                Updates.download(u, file, stop, { dialer(store) }) { n ->
                    if (n - shown > u.size / 200 || n == u.size) { shown = n; set(UpdateStep.Loading(n, u.size)) }
                }
                check(c, file)
                stop.check()
                Wm.note("Update: ${u.name} is checked, handed to Android")
                set(UpdateStep.Installing)
                store.installing = true
                install(c, file)
            } catch (_: Cancelled) {
                Wm.note("Update: cancelled")
            } catch (e: Updates.BadFile) {
                Wm.note("Update: the file is refused: ${e.message}")
                set(UpdateStep.BadFile)
            } catch (e: java.io.IOException) {
                Wm.note("Update: ${e.message}")
                set(UpdateStep.NoLink)
            } catch (e: Exception) {
                Wm.note("Update: $e")
                set(UpdateStep.Refused(e.message.orEmpty()))
            } finally {
                file.delete()
            }
        }, "wm-update").apply { isDaemon = true; start() }
    }

    private fun dir(c: Context) = File(c.cacheDir, "update")

    /** It has to be WM, signed with the same key as this one and not older. Android checks the same once more. */
    private fun check(c: Context, file: File) {
        val pm = c.packageManager
        val new = pm.getPackageArchiveInfo(file.path, SIGNERS) ?: throw Updates.BadFile("not an app")
        val mine = pm.getPackageInfo(c.packageName, SIGNERS)
        if (new.packageName != c.packageName) throw Updates.BadFile("it is ${new.packageName}")
        if (code(new) < code(mine)) throw Updates.BadFile("version ${code(new)} is older than ${code(mine)}")
        val signers = signers(new)
        // some Android versions do not read the signature of a file: then only Android's own check is left
        if (signers.isEmpty()) Wm.note("Update: the signature is left to Android")
        else if (signers != signers(mine)) throw Updates.BadFile("signed with another key")
    }

    @Suppress("DEPRECATION")
    private val SIGNERS = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES

    @Suppress("DEPRECATION")
    private fun signers(p: PackageInfo): Set<String> =
        (if (Build.VERSION.SDK_INT >= 28) p.signingInfo?.apkContentsSigners else p.signatures).orEmpty().map { it.toCharsString() }.toSet()

    @Suppress("DEPRECATION")
    private fun code(p: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    private fun install(c: Context, file: File) {
        question = null
        asked = false
        val installer = c.packageManager.packageInstaller
        installer.mySessions.forEach { try { installer.abandonSession(it.sessionId) } catch (_: Exception) {} }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(c.packageName)
            setSize(file.length())
            // the user has just agreed in WM; Android decides whether that is enough for it
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { s ->
                s.openWrite("wm.apk", 0, file.length()).use { out ->
                    file.inputStream().use { it.copyTo(out, 64 * 1024) }
                    s.fsync(out)
                }
                val answer = PendingIntent.getBroadcast(
                    c, id, Intent(c, InstallReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                )
                s.commit(answer.intentSender)
            }
        } catch (e: Exception) {
            try { installer.abandonSession(id) } catch (_: Exception) {}
            throw e
        }
    }

    /** Android's answer to the installation; on the main thread. */
    fun answer(i: Intent) {
        when (val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                question = i.getParcelableExtra(Intent.EXTRA_INTENT)
                Wm.note("Update: Android asks the user")
                screen?.let { ask(it) }
            }
            PackageInstaller.STATUS_SUCCESS -> Wm.note("Update: installed")
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                Wm.note("Update: declined")
                _step.value = UpdateStep.Offer
            }
            else -> {
                val why = i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty()
                Wm.note("Update: Android refused, $status $why")
                _step.value = UpdateStep.Refused(why)
            }
        }
    }

    /** Opens Android's question if it waits; it does when WM was not on the screen. */
    private fun ask(a: MainActivity) {
        val q = question ?: return
        question = null
        asked = true
        try { a.startActivity(q) } catch (e: Exception) {
            Wm.note("Update: $e")
            _step.value = UpdateStep.Refused(e.message.orEmpty())
        }
    }

    fun onResume(a: MainActivity) {
        screen = a
        if (_step.value != UpdateStep.Installing) return
        if (question != null) ask(a)
        // back from Android's question and still here: some phones do not say that it was closed
        else if (asked) a.window.decorView.postDelayed({
            if (screen === a && question == null && _step.value == UpdateStep.Installing) _step.value = UpdateStep.Offer
        }, 5_000)
    }

    /** Once for each version, unless the user does not want it. */
    fun tell(c: Context, store: Store, u: Update) {
        if (u.name == store.skipped || !store.firstTime("update ${u.name}") || screen != null) return
        note(c, c.getString(R.string.update_out, u.name), c.getString(R.string.update_tap), Intent(c, MainActivity::class.java).putExtra(MainActivity.UPDATE, true))
    }

    /** WM closes when it replaces itself: a word that it went well. */
    fun done(c: Context) = note(c, c.getString(R.string.update_done, BuildConfig.VERSION_NAME), null, Intent(c, MainActivity::class.java))

    fun hideNote(c: Context) = c.getSystemService(NotificationManager::class.java).cancel(NOTE)

    private fun note(c: Context, title: String, text: String?, open: Intent) {
        val nm = c.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, c.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT))
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        nm.notify(
            NOTE, NotificationCompat.Builder(c, CHANNEL).setSmallIcon(R.drawable.ic_glyph).setContentTitle(title).setContentText(text).setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(c, 3, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build()
        )
    }

    private const val CHANNEL = "updates"
    private const val NOTE = 2
}

class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) = Updater.answer(i)
}
