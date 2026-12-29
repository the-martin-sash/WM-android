package app.wm.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import app.wm.core.*
import java.io.File

/**
 * Keeps the tunnel. One [Session] from "connect" to "off"; everything slow
 * runs on its thread. Android's VPN is raised only after a real request has
 * gone through the tunnel, and then stays up until "off": while the tunnel is
 * being restored the apps wait instead of going around it.
 */
class WmService : VpnService() {
    private val main = Handler(Looper.getMainLooper())
    private var session: Session? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // null: Android restarted the service; android.net.VpnService: "always-on VPN"
        when (intent?.action) {
            STOP -> { Store(this).wanted = false; off(); return START_NOT_STICKY }
            ENOUGH -> { session?.takeBest(); return START_STICKY }
            KICK -> { session?.kick(); return START_STICKY }
            APPS -> { session?.appsChanged(); return START_STICKY }
        }
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTE_ID, notification(Wm.state.value), type)
        if (prepare(this) != null) {
            Wm.note("No VPN permission")
            off()
            return START_NOT_STICKY
        }
        val scan = intent?.action == SCAN
        Store(this).wanted = true
        session?.let { it.restart(scan) } ?: Session(scan).also { session = it; it.start() }
        return START_STICKY
    }

    override fun onRevoke() {
        Wm.note("Another VPN app took over")
        off(UiState(revoked = true))
    }

    /** adb shell dumpsys activity service app.wm.android: used by the emulator test. */
    override fun dump(fd: java.io.FileDescriptor?, w: java.io.PrintWriter, args: Array<out String>?) {
        w.println("stage=" + Wm.state.value.stage)
        Wm.log.value.forEach { w.println(it) }
    }

    override fun onDestroy() {
        session?.end()
        session = null
        super.onDestroy()
    }

    private fun off(state: UiState = UiState()) {
        val s = session
        session = null
        Wm.set(state)
        WmTile.refresh(this)
        if (s != null) Wm.note("Off")
        s?.end()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // the last session needs a moment to close Cloudflare's side
        main.postDelayed({ if (session == null) stopSelf() }, 2_500)
    }

    private fun notification(s: UiState): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, WmService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val title = when (s.stage) {
            Stage.ON -> R.string.on
            Stage.SCAN -> R.string.scan
            Stage.AGAIN -> R.string.again
            Stage.FAIL -> R.string.fail
            Stage.NONET -> R.string.nonet
            Stage.WIFI -> R.string.wifi
            else -> R.string.trying
        }
        val text = when {
            s.direct -> R.string.again_direct
            s.paused -> R.string.again_paused
            else -> null
        }
        val b = NotificationCompat.Builder(this, CHANNEL)
        if (text != null) b.setContentText(getString(text)).setStyle(NotificationCompat.BigTextStyle().bigText(getString(text)))
        if (s.stage == Stage.ON) b.setShowWhen(true).setUsesChronometer(true)
            .setWhen(System.currentTimeMillis() - (SystemClock.elapsedRealtime() - s.since))
        else b.setShowWhen(false)
        return b
            .setSmallIcon(R.drawable.ic_glyph)
            .setContentTitle(getString(title))
            .setContentIntent(open)
            .addAction(0, getString(R.string.turn_off), stop)
            .setOngoing(true).setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private inner class Session(private var scanAsked: Boolean) {
        private val store = Store(this@WmService)
        private val env = Env(File(applicationInfo.nativeLibraryDir), File(noBackupFilesDir, "core"), Wm::note)
        private val power = getSystemService(PowerManager::class.java)
        private val watch = NetWatch(this@WmService) { networkChanged() }
        private val end = Cancel()
        @Volatile private var round = Cancel()
        @Volatile private var scanner: Scanner? = null
        /** The network the current round stands on. */
        @Volatile private var base: NetInfo? = null
        @Volatile private var kicked = false

        private var socks = Net.newSocks()
        /** Android's VPN interface; it and hev are touched only under [tunLock]. */
        @Volatile private var tun: ParcelFileDescriptor? = null
        private val tunLock = Any()
        /** Our address inside the tunnel, blank = no IPv6 there. */
        private var ipv6 = ""
        private var ipv6Applied = false
        private var appsApplied = AppsRule(AppsMode.ALL, emptySet(), 0)
        /** Since when the apps are without the tunnel (elapsedRealtime); 0 = it works or was never there. */
        @Volatile private var lostSince = 0L
        private var tunnel: Tunnel? = null
        @Volatile private var everOn = false
        private var failed = false
        private var classicInstead = false
        private var lastScan = 0L
        private var lastNet = ""
        private var rejected = 0
        /** On AmneziaWG: when to look at MASQUE again, and what of it works. */
        @Volatile private var nextLook = 0L
        @Volatile private var better: Way? = null

        fun start() {
            show(UiState(Stage.TRY))
            Thread({ run() }, "wm-session").start()
        }

        /** From any thread: the screen is off at once, the rest is cleaned up on the session's thread. */
        fun end() {
            end.cancel()
            round.cancel()
        }

        fun takeBest() { scanner?.takeBest() }
        fun kick() {
            kicked = true
            nextLook = 0
        }

        /** Connect anew with the current settings; the apps wait meanwhile. */
        fun restart(scan: Boolean) {
            synchronized(this) { scanAsked = scanAsked || scan }
            failed = false
            classicInstead = false
            round.cancel()
        }

        private fun networkChanged() {
            val n = watch.current
            val b = base
            kicked = true
            // the same network with other properties is no reason to reconnect
            if (b != null && (n == null || n.network != b.network)) {
                Wm.note(if (n == null) "Network lost" else "Network changed: ${n.key}")
                round.cancel()
            }
        }

        private fun show(s: UiState) = main.post {
            if (session !== this) return@post
            publish(Wm.state.value, s)
        }

        private fun publish(old: UiState, s: UiState) {
            val lost = everOn && s.stage != Stage.ON
            val now = s.copy(paused = lost && tun != null, direct = lost && tun == null)
            Wm.set(now)
            if (old.stage != now.stage || old.direct != now.direct || old.paused != now.paused) {
                getSystemService(NotificationManager::class.java).notify(NOTE_ID, notification(now))
                WmTile.refresh(this@WmService)
            }
        }

        private fun showBusy(first: UiState) = show(
            when {
                everOn -> UiState(Stage.AGAIN, cellular = base?.cellular == true, hint = failed)
                // a whole round has failed: go on trying without flicker
                failed -> UiState(Stage.FAIL, cellular = base?.cellular == true, manual = store.plan().manual,
                    noAccount = store.plan().let { if (it.masque) store.account == null && store.awg == null else store.awg == null })
                else -> first
            }
        )

        private fun run() {
            synchronized(LOCK) { // the previous session may still be closing
                try {
                    watch.start()
                    Wm.note("Connecting")
                    var fails = 0
                    var lostAt = SystemClock.elapsedRealtime()
                    while (!end.cancelled) {
                        round = Cancel()
                        if (end.cancelled) break
                        try {
                            val net = network()
                            base = net
                            val t = connect(net)
                            if (t == null) {
                                if (!failed) { failed = true; fails = 1 }
                                showBusy(UiState())
                                pause(Ladder.delayMs(fails++, SystemClock.elapsedRealtime() - lostAt))
                                continue
                            }
                            fails = 0
                            val why = try { hold(t) } finally { lost() }
                            Wm.note("Link lost: $why")
                            lostAt = SystemClock.elapsedRealtime()
                            showBusy(UiState(Stage.AGAIN))
                        } catch (_: Cancelled) {
                            lostAt = SystemClock.elapsedRealtime()
                            fails = 0
                            if (!end.cancelled && base != null && watch.current?.network != base?.network) {
                                failed = false
                                showBusy(UiState(Stage.TRY))
                                end.sleep(1_000) // let the new network settle
                            }
                        } finally {
                            tunnel?.stop()
                            tunnel = null
                        }
                    }
                } catch (_: Cancelled) {
                } catch (e: Exception) {
                    Wm.note("Stopped by an error: $e")
                    main.post { if (session === this) off() }
                } finally {
                    watch.stop()
                    lower()
                }
            }
        }

        private fun network(): NetInfo {
            var waited = 0
            while (true) {
                watch.refresh()
                val n = watch.current
                if (n != null && !n.captive) return n
                // the first answer about the network takes a moment
                if (waited++ == 3) show(UiState(if (n == null) Stage.NONET else Stage.WIFI))
                if (n == null) base = null
                end.check()
                Thread.sleep(200)
            }
        }

        /** The main account; made now if there is none. */
        private fun account(): Account? {
            store.account?.let { return it }
            showBusy(UiState(Stage.TRY, attempt = 0))
            return try {
                Registrar(env, round, v6First = base?.net6 == Net6.ONLY).register().also { store.account = it }
            } catch (e: Cancelled) {
                throw e
            } catch (e: Exception) {
                Wm.note("Account: all roads failed: ${e.message}")
                if (store.useSpare()) {
                    Wm.note("Taking the spare account")
                    store.account
                } else null
            }
        }

        private fun awgAccount(): AwgAccount? {
            store.awg?.let { return it }
            showBusy(UiState(Stage.TRY, attempt = 0))
            return try {
                Registrar(env, round, v6First = base?.net6 == Net6.ONLY).registerAwg().also { store.awg = it }
            } catch (e: Cancelled) {
                throw e
            } catch (e: Exception) {
                Wm.note("AmneziaWG account: all roads failed: ${e.message}")
                null
            }
        }

        private fun connect(net: NetInfo): Tunnel? {
            val plan = store.plan(net.net6)
            val asked = synchronized(this) { scanAsked.also { scanAsked = false } }
            val remembered = if (asked) emptyList() else plan.keep(store.ways(net.key))
            // AmneziaWG worked here within the last day: not a minute of waiting for the
            // blocked ways first, they are looked at later from the working tunnel
            val awgFirst = plan.awg && (remembered.firstOrNull()?.awg == true || !plan.masque)
            if (awgFirst) awg(net, plan, remembered)?.let { return it }
            val known = remembered.filter { !it.awg }
            if (plan.masque) masque(net, plan, asked, known, scanLate = !plan.awg || awgFirst)?.let { return it }
            if (!plan.awg || awgFirst) return null
            // no road to registration a moment ago: not the same minutes once more
            if (store.account != null || store.awg != null) awg(net, plan, remembered)?.let { return it }
            // a new scan takes a minute with the internet down, so it comes after AmneziaWG
            return if (known.isNotEmpty() && mayScan(net, plan, false)) masque(net, plan, false, emptyList(), scanLate = false) else null
        }

        // one address set by hand needs no scan: its few ways are simply tried
        private fun mayScan(net: NetInfo, plan: Plan, asked: Boolean) = plan.fixed == null &&
            (asked || lastScan == 0L || lastNet != net.key || SystemClock.elapsedRealtime() - lastScan > 10 * 60_000)

        private fun open(way: Way, start: () -> Pair<Tunnel, Long>): Tunnel? = try {
            if (!portFree()) newSocks()
            val (t, ms) = start()
            Wm.note("Connected: ${way.label}, $ms ms")
            t
        } catch (e: Cancelled) {
            throw e
        } catch (e: Exception) {
            if ((e as? CoreFailed)?.rejected == true) rejected++
            Wm.note("${way.label}: ${e.message}")
            null
        }

        private fun masque(net: NetInfo, plan: Plan, asked: Boolean, remembered: List<Way>, scanLate: Boolean): Tunnel? {
            val main = account() ?: return null
            val pq = store.postQuantum && !classicInstead
            fun scan(): List<Way> {
                lastScan = SystemClock.elapsedRealtime()
                lastNet = net.key
                Wm.note("Scan on ${net.key}, IPv6: ${net.net6}")
                val s = Scanner(env, main, pq, round, progress = { p ->
                    val st = UiState(Stage.SCAN, done = p.done, total = p.total, working = p.working)
                    if (asked) show(st) else showBusy(st)
                })
                scanner = s
                try {
                    return s.scan(plan.stages()).also { if (it.isNotEmpty()) store.remember(net.key, it) }
                } finally {
                    scanner = null
                }
            }
            var scanned = false
            var ways = remembered
            if (ways.isEmpty() && mayScan(net, plan, asked)) {
                ways = scan()
                scanned = true
            }
            rejected = 0
            fun climb(steps: List<Ladder.Step>, account: Account = main): Tunnel? {
                for ((i, s) in steps.withIndex()) {
                    showBusy(UiState(Stage.TRY, attempt = i + 1))
                    open(s.way) { Tunnel.open(env, account, s.way, pq, s.timeoutMs, round, socks) }?.let {
                        store.remember(net.key, listOf(s.way) + ways.filter { w -> w != s.way })
                        return it
                    }
                }
                return null
            }
            // a scan that found nothing has just tried all of them
            if (ways.isNotEmpty() || !scanned) {
                climb(plan.steps(ways))?.let { return it }
                if (!scanned && scanLate && mayScan(net, plan, asked)) {
                    ways = scan()
                    climb(ways.map { Ladder.Step(it, 12_000) })?.let { return it }
                }
            }
            val dead = rejected >= 2
            store.spare?.let { spare ->
                // the best way and HTTP/2 are enough to tell the account from the network
                Wm.note(if (dead) "Cloudflare does not accept the account, trying the spare one" else "Trying the spare account")
                val steps = plan.steps(ways)
                climb(listOfNotNull(steps.firstOrNull(), steps.firstOrNull { it.way.http2 }).distinctBy { it.way }.map { Ladder.Step(it.way, 7_000) }, spare)?.let {
                    store.useSpare()
                    // the first one may only have been stuck: it stays as the spare
                    if (!dead) store.spare = main
                    return it
                }
            }
            if (dead && store.accountAgeMs > Store.DAY) {
                Wm.note("Cloudflare does not accept the account any more")
                store.account = null
                return null
            }
            if (pq) {
                Wm.note("Post-quantum exchange did not get through, using P-256 this time")
                classicInstead = true
                return masque(net, plan, asked = false, remembered, scanLate)
            }
            return null
        }

        /** The last way: remembered address first, then whatever answers a handshake now. */
        private fun awg(net: NetInfo, plan: Plan, remembered: List<Way>): Tunnel? {
            val account = awgAccount() ?: return null
            Wm.note("Trying AmneziaWG")
            showBusy(UiState(Stage.TRY, awg = true))
            fun go(w: Way) = open(w) { Tunnel.openAwg(env, account, w, 10_000, round, socks) }?.also { t ->
                store.remember(net.key, listOf(t.way) + remembered.filter { it != t.way })
            }
            remembered.filter { it.awg }.take(1).forEach { w -> go(w)?.let { return it } }
            val found = if (plan.fixed != null) plan.awgTargets()
                else Awg.scan(env, account, plan.awgTargets(), round).also { Wm.note("AmneziaWG: ${it.size} addresses answer") }.map { it.way }
            for (w in found.take(3)) go(w)?.let { return it }
            return null
        }

        private fun portFree() = try { java.net.ServerSocket(socks.port, 1, java.net.InetAddress.getByName("127.0.0.1")).close(); true } catch (_: Exception) { false }

        private fun newSocks() {
            socks = Net.newSocks()
            synchronized(tunLock) { tun?.let { Hev.start(it, socks, MTU) } }
        }

        /** Raises Android's VPN if it isn't up yet and watches the tunnel; returns why it has to be renewed. */
        private fun hold(t: Tunnel): String {
            tunnel = t
            lostSince = 0
            raise(t)
            Wm.socks = t.socks
            everOn = true
            failed = false
            show(UiState(Stage.ON, since = SystemClock.elapsedRealtime(), classicInstead = classicInstead, awg = t.way.awg, manual = !store.plan().masque))
            better = null
            nextLook = SystemClock.elapsedRealtime() + LOOK_MS
            var looking: Thread? = null
            var calm = 0

            var (up, down) = Hev.traffic()
            var silentSince = 0L
            var lastCheck = SystemClock.elapsedRealtime()
            var lastTick = lastCheck
            val spareAt = lastCheck + SPARE_AFTER_MS
            var spareAsked = false
            var updateAt = lastCheck + 3600_000
            while (true) {
                val awake = power.isInteractive
                round.sleep(if (awake) 1_000 else 3_000)
                watch.refresh()
                val now = SystemClock.elapsedRealtime()
                if (!t.core.alive) return "usque stopped: ${t.core.lastLine()}"
                // usque restores short breaks itself
                val lost = t.core.lostSince
                if (lost != 0L && System.nanoTime() - lost > 6_000_000_000) return t.core.lastLine()
                val (u, d) = Hev.traffic()
                if (d > down) silentSince = 0 else if (u > up && silentSince == 0L) silentSince = now
                calm = if (u - up + d - down < 20_000) calm + 1 else 0
                up = u; down = d
                if (t.way.awg) {
                    // to the quicker way only while nobody uses the tunnel
                    better?.let { if (calm >= 3) return "${it.transport} works again" }
                    if (better == null && now > nextLook && looking?.isAlive != true && store.plan().masque) {
                        nextLook = now + LOOK_MS
                        looking = lookForMasque()
                    }
                }
                val need = now - lastTick > 60_000 || // the phone has slept
                    (silentSince != 0L && now - silentSince > 15_000) ||
                    (awake && now - lastCheck > 5 * 60_000)
                lastTick = now
                if (!spareAsked && now > spareAt) {
                    spareAsked = true
                    chores(t)
                }
                // WM stays connected for weeks: once a day is counted inside
                if (now > updateAt) {
                    updateAt = now + 3600_000
                    Thread({ lookForUpdate(t) }, "wm-update-look").apply { isDaemon = true }.start()
                }
                if (need && lost == 0L) {
                    if (t.check(7_000) == null) {
                        round.sleep(2_000)
                        if (t.check(7_000) == null) return "no answer through the tunnel (${t.lastError})"
                    }
                    lastCheck = SystemClock.elapsedRealtime()
                    lastTick = lastCheck
                    silentSince = 0
                }
            }
        }

        /** From AmneziaWG: is one of the quicker ways open again? Its account is another one, so the tunnel stays. */
        private fun lookForMasque(): Thread? {
            val main = store.account ?: return null
            val net = base ?: return null
            val cancel = round
            return Thread({
                val found = store.plan(net.net6).stages().firstOrNull().orEmpty().take(8).chunked(4).firstNotNullOfOrNull { some ->
                    try { Scanner(env, main, false, cancel).check(some).minByOrNull { it.latencyMs } } catch (_: Exception) { null }
                }
                if (cancel.cancelled) return@Thread
                Wm.note(if (found == null) "MASQUE is still blocked" else "MASQUE works again: ${found.way.label}")
                if (found != null) {
                    store.remember(net.key, listOf(found.way) + store.ways(net.key).filter { it != found.way })
                    better = found.way
                }
            }, "wm-look").apply { isDaemon = true; start() }
        }

        /**
         * What is easier through our own tunnel, where nothing is blocked: the
         * second account, the one for AmneziaWG, the WARP+ key on all of them,
         * the look for a new version.
         */
        private fun chores(t: Tunnel) {
            val cancel = round
            Thread({
                try {
                    makeAccounts(t, cancel)
                    applyLicense(t, cancel)
                    lookForUpdate(t)
                } catch (_: Cancelled) {
                } catch (e: Exception) {
                    Wm.note("Chores: $e")
                }
            }, "wm-chores").apply { isDaemon = true }.start()
        }

        private fun makeAccounts(t: Tunnel, cancel: Cancel) {
            if (store.spare != null && store.awg != null || System.currentTimeMillis() - store.spareTriedAt in 0..Store.DAY) return
            store.spareTriedAt = System.currentTimeMillis()
            val reg = Registrar(env, cancel)
            for (host in listOf(WarpApi.HOST_NEW, WarpApi.HOST_OLD)) try {
                val road = Registrar.Road("our tunnel, $host", host, Dialers.socks(t.socks))
                if (store.account == null) {
                    store.account = reg.registerVia(road)
                    Wm.note("Main account: created")
                }
                if (store.spare == null) {
                    store.spare = reg.registerVia(road)
                    Wm.note("Spare account: created")
                }
                if (store.awg == null) {
                    store.awg = reg.registerAwgVia(road)
                    Wm.note("AmneziaWG account: created")
                }
                return
            } catch (e: Exception) {
                Wm.note("Spare account, $host: ${e.message}")
                if (cancel.cancelled) {
                    store.spareTriedAt = 0 // not Cloudflare's no: again after the next connection
                    throw Cancelled()
                }
            }
        }

        private fun applyLicense(t: Tunnel, cancel: Cancel) {
            val key = store.license ?: return
            val reg = Registrar(env, cancel)
            val road = Registrar.Road("our tunnel", WarpApi.HOST_NEW, Dialers.socks(t.socks))
            val devices = listOfNotNull(
                store.account?.let { it.deviceId to it.token }, store.spare?.let { it.deviceId to it.token }, store.awg?.let { it.deviceId to it.token }
            ).filter { it.first.isNotEmpty() && it.second.isNotEmpty() && it.first !in store.licensed }
            for ((id, token) in devices) {
                try {
                    Wm.note("WARP+ key: taken, the account is ${reg.setLicenseVia(road, id, token, key)}")
                } catch (e: Registrar.Refused) {
                    Wm.note("WARP+ key: ${e.message}") // too many devices, say: asking again would not help
                } catch (e: Exception) {
                    cancel.check()
                    Wm.note("WARP+ key: ${e.message}")
                    return
                }
                if (store.license == key) store.licensed += id
            }
        }

        private fun lookForUpdate(t: Tunnel) {
            if (!store.checkUpdates || System.currentTimeMillis() - store.updatesCheckedAt in 0..Store.DAY) return
            try {
                Updater.look(this@WmService, store, Dialers.socks(t.socks))?.let {
                    Wm.note("New version: ${it.name}")
                    Updater.tell(this@WmService, store, it)
                }
            } catch (e: Exception) {
                Wm.note("Look for a new version: ${e.message}")
            }
        }

        private fun raise(t: Tunnel? = null) {
            // outside the lock: it is a request
            val inside = if (t != null && tun == null) (if (t.carriesIpv6()) t.ipv6 else "").also {
                Wm.note(if (it.isEmpty()) "IPv6 in the tunnel: does not work" else "IPv6 in the tunnel: works")
            } else null
            synchronized(tunLock) { raise(inside) }
        }

        private fun raise(inside: String?) {
            if (inside != null) ipv6 = inside
            if (tun == null) tun = establish()
            if (!Hev.running && !Hev.start(tun!!, socks, MTU)) throw IllegalStateException("the VPN interface did not start")
        }

        private fun establish(): ParcelFileDescriptor {
            val b = Builder().setSession("WM").setMtu(MTU).setBlocking(false)
                .addAddress(Hev.ADDRESS, 32).addRoute("0.0.0.0", 0)
            Account.DNS.forEach { b.addDnsServer(it) }
            ipv6Applied = store.ipv6
            // The public address of our WARP device: with a private one (fd00::) the
            // apps would take IPv4 wherever there is a choice. Without any address
            // Android closes IPv6 for the apps while the VPN is up
            if (ipv6Applied && ipv6.isNotEmpty()) {
                b.addAddress(ipv6, 128).addRoute("::", 0)
                Account.DNS_V6.forEach { b.addDnsServer(it) }
            }
            if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)
            b.setConfigureIntent(PendingIntent.getActivity(this@WmService, 0, Intent(this@WmService, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            appsApplied = AppsRule.of(this@WmService, store)
            val mode = appsApplied.mode
            val chosen = appsApplied.apps.filter { it != packageName }
            var allowed = 0
            for (app in chosen) try {
                when (mode) {
                    AppsMode.EXCEPT -> b.addDisallowedApplication(app)
                    AppsMode.ONLY -> { b.addAllowedApplication(app); allowed++ }
                    AppsMode.ALL -> Unit
                }
            } catch (_: PackageManager.NameNotFoundException) {
                // uninstalled since
            }
            // WM's own connections, usque included, go around the tunnel; with a
            // list of allowed apps they do so by not being on it
            if (allowed == 0) b.addDisallowedApplication(packageName)
            return b.establish() ?: throw IllegalStateException("Android did not open the VPN")
        }

        /** Another choice of apps or of IPv6: a new interface in place of the old one, the tunnel to Cloudflare stays. */
        fun appsChanged() = Thread({
            synchronized(tunLock) {
                val old = tun ?: return@Thread
                if (end.cancelled || appsApplied == AppsRule.of(this@WmService, store) && ipv6Applied == store.ipv6) return@Thread
                try {
                    val new = establish()
                    Hev.stop()
                    tun = new
                    old.close()
                    Hev.start(new, socks, MTU)
                    Wm.note("Apps: ${appsApplied.mode} ${appsApplied.apps.size}, torrent clients: ${appsApplied.torrents}, IPv6: ${ipv6Applied && ipv6.isNotEmpty()}")
                } catch (e: Exception) {
                    Wm.note("Apps: $e")
                }
            }
        }, "wm-apps").start()

        /** The tunnel is gone: keeps the apps waiting or lets them go, as the switch on the main screen says now. */
        private fun lost() {
            Wm.socks = null
            if (!everOn || end.cancelled) return
            lostSince = SystemClock.elapsedRealtime()
            val since = lostSince
            Thread({
                while (lostSince == since && !end.cancelled) {
                    synchronized(tunLock) {
                        // looked at again under the lock: the link may be back by now
                        if (lostSince == since && !end.cancelled) try {
                            if (store.pause && tun == null) {
                                raise()
                                Wm.note("Internet is paused")
                                again()
                            } else if (!store.pause && tun != null && SystemClock.elapsedRealtime() - since >= PATIENCE_MS) {
                                closeTun()
                                Wm.note("Internet goes around the tunnel")
                                again()
                            }
                        } catch (e: Exception) {
                            Wm.note("Pause: $e")
                            return@Thread
                        }
                    }
                    try { Thread.sleep(500) } catch (_: InterruptedException) { return@Thread }
                }
            }, "wm-gate").apply { isDaemon = true }.start()
        }

        private fun again() = main.post { if (session === this) Wm.state.value.let { publish(it, it) } }

        private fun closeTun() {
            Hev.stop()
            try { tun?.close() } catch (_: Exception) {}
            tun = null
        }

        private fun lower() {
            synchronized(tunLock) { closeTun() }
            tunnel?.stop()
            tunnel = null
        }

        /** Waits before the next attempt; ends early on a network change or when the user opens WM. */
        private fun pause(ms: Long) {
            kicked = false
            val until = SystemClock.elapsedRealtime() + ms
            while (SystemClock.elapsedRealtime() < until && !kicked) round.sleep(200)
        }
    }

    companion object {
        const val START = "app.wm.START"
        const val SCAN = "app.wm.SCAN"
        const val STOP = "app.wm.STOP"
        const val ENOUGH = "app.wm.ENOUGH"
        const val KICK = "app.wm.KICK"
        const val APPS = "app.wm.APPS"
        /** With the pause off: how long the apps wait before they go around the tunnel. */
        private const val PATIENCE_MS = 10_000L
        private const val LOOK_MS = 15 * 60_000L
        private const val SPARE_AFTER_MS = 15_000L
        private const val CHANNEL = "state"
        private const val NOTE_ID = 1
        private const val MTU = 1280
        private val LOCK = Any()
    }
}
