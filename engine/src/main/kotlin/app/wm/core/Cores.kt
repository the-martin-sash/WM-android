package app.wm.core

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

/** Where the core programs are, where they may write, and where the log goes. */
class Env(val binDir: File, val workDir: File, val log: (String) -> Unit = {}) {
    /** A file for a program's config with keys in it; the caller deletes it. */
    fun secretFile(text: String): File {
        workDir.mkdirs()
        val f = File(workDir, "wm-${Net.token(6)}.json")
        f.createNewFile()
        f.setReadable(false, false)
        f.setReadable(true, true)
        f.writeText(text)
        return f
    }
}

/** One external program (usque, opera-proxy, ...) and its output. */
class Core private constructor(private val name: String, private val process: Process, private val readyMarker: String, private val lostMarker: String?, private val listen: (String) -> Unit) {
    @Volatile var ready = false
        private set
    /** Time (System.nanoTime) since when the program says the link is gone; 0 = it is up. */
    @Volatile var lostSince = 0L
        private set
    /** Cloudflare did not accept the device key. */
    @Volatile var rejected = false
        private set
    private val lines = ArrayDeque<String>()

    private fun onLine(line: String) {
        listen(line)
        synchronized(lines) {
            lines.addLast(line.take(300))
            while (lines.size > 40) lines.removeFirst()
        }
        when {
            line.contains(readyMarker) -> { ready = true; lostSince = 0 }
            lostMarker != null && line.contains(lostMarker) || line.contains("Tunnel connection lost") || line.contains("Failed to connect tunnel") ->
                if (ready && lostSince == 0L) lostSince = System.nanoTime()
        }
        if (line.contains("access denied") || Regex("Tunnel connection failed: 40[13]").containsMatchIn(line)) rejected = true
    }

    // Process.isAlive and destroyForcibly are there only from Android 8 on
    val alive: Boolean get() = try { process.exitValue(); false } catch (_: IllegalThreadStateException) { true }

    private fun kill() = try { process.destroyForcibly() } catch (_: NoSuchMethodError) { process.destroy() }

    /** What stands behind [marker] in the newest line that has it. */
    fun said(marker: String): String? = synchronized(lines) { lines.lastOrNull { marker in it }?.substringAfter(marker) }

    fun lastLine(): String = synchronized(lines) {
        val lines = lines.filter { "receive buffer size" !in it && "dropping proxied packet" !in it && it.isNotBlank() }
        val l = lines.lastOrNull { it.contains("ailed") || it.contains("rror") || it.contains("CRITICAL") || it.startsWith("ERROR") } ?: lines.lastOrNull()
        // usque's own date in front is of no use
        l?.replace(Regex("^\\d{4}/\\d\\d/\\d\\d \\d\\d:\\d\\d:\\d\\d (UTC )?"), "")?.take(200) ?: "no output"
    }

    fun stop() {
        try {
            process.destroy()
            // up to 1 s: usque closes its Cloudflare session on SIGTERM; a session
            // left open blocks the next connection with the same key
            for (i in 0 until 20) {
                if (!alive) return
                Thread.sleep(50)
            }
            kill()
        } catch (_: InterruptedException) {
            kill()
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        const val USQUE = "libusque.so"
        const val OPERA = "libopera.so"
        const val AWG = "libawg.so"
        const val PSIPHON = "libpsiphon.so"
        private val ANSI = Regex("\u001B\\[[0-9;]*m")

        /** Starts [binary]; returns it once it is ready. Throws with its last message otherwise. */
        fun start(
            env: Env, binary: String, args: List<String>, vars: Map<String, String>,
            readyMarker: String, timeoutMs: Long, cancel: Cancel, lostMarker: String? = null, listen: (String) -> Unit = {}
        ): Core {
            val file = File(env.binDir, binary)
            if (!file.exists()) throw IllegalStateException("$binary is missing")
            cancel.check()
            env.workDir.mkdirs()
            val pb = ProcessBuilder(listOf(file.absolutePath) + args).directory(env.workDir).redirectErrorStream(true)
            pb.environment().putAll(vars)
            pb.environment()["HOME"] = env.workDir.absolutePath
            val core = Core(binary, pb.start(), readyMarker, lostMarker, listen)
            Thread({
                try {
                    BufferedReader(InputStreamReader(core.process.inputStream)).use { r ->
                        while (true) core.onLine((r.readLine() ?: break).replace(ANSI, ""))
                    }
                } catch (_: Exception) {
                }
            }, "core-output").apply { isDaemon = true }.start()
            var ok = false
            try {
                val end = System.nanoTime() + timeoutMs * 1_000_000
                while (System.nanoTime() < end) {
                    cancel.check()
                    if (core.ready) { ok = true; return core }
                    if (!core.alive) {
                        Thread.sleep(100) // the last lines
                        break
                    }
                    Thread.sleep(40)
                }
                throw CoreFailed(core.lastLine(), core.rejected)
            } finally {
                if (!ok) core.stop()
            }
        }
    }
}

class CoreFailed(message: String, val rejected: Boolean) : Exception(message)

/** What Cloudflare says about a visitor: the country of the address (null = not known) and the node, "HEL" say. */
class Place(val country: String?, val node: String) {
    override fun toString() = "${country ?: "?"}/${node.ifEmpty { "?" }}"

    companion object {
        /** From the text of /cdn-cgi/trace. */
        fun of(trace: String?): Place? {
            fun field(n: String) = trace?.lines()?.firstOrNull { it.startsWith("$n=") }?.substringAfter('=')?.trim()
            return Place(field("loc")?.takeIf { Regex("[A-Z]{2}").matches(it) && it != "XX" }, field("colo") ?: return null)
        }
    }
}

/** Follows the country of an exit; [home]: what sites see without it. */
class CountryWatch(private val home: String?) {
    private var first: String? = null

    /** true: the exit was in another country and shows our own one now. No answer says nothing. */
    fun turned(seen: String?): Boolean {
        if (seen == null) return false
        val was = first ?: seen.also { first = it }
        return was != home && seen == home
    }
}

/** A running tunnel with its SOCKS5 server; [ipv6]: our IPv6 address inside, blank = none. */
class Tunnel(val way: Way, val socks: LocalSocks, val core: Core, val ipv6: String) {
    /** Made through another tunnel, but goes its own way since. */
    @Volatile var independent = false
        internal set

    fun stop() = core.stop()

    companion object {
        /**
         * Starts usque for [way] and makes a real request through it. Returns the
         * tunnel and the time of the request; throws when either fails.
         * [postQuantum]: offer X25519MLKEM768; otherwise P-256, whose
         * ClientHello fits into one packet.
         */
        fun open(
            env: Env, account: Account, way: Way, postQuantum: Boolean, timeoutMs: Long,
            cancel: Cancel, socks: LocalSocks = Net.newSocks()
        ): Pair<Tunnel, Long> {
            val config = env.secretFile(account.configFor(way))
            return finish(config, way, socks, account.ipv6, timeoutMs, cancel) {
                Core.start(
                    env, Core.USQUE, account.args(config.absolutePath, way, socks),
                    if (postQuantum) emptyMap() else mapOf("TRAMES_CLASSIC_KEX" to "1"),
                    "Connected to MASQUE server", timeoutMs, cancel
                )
            }
        }

        /**
         * The quick exit: the session is made inside [link], through the gateway
         * [g] abroad, and then goes on over our own line with the country it
         * was made in (tools/usque/patch/wm_via.go.api). [account] is another
         * one than the link's. IPv4 only: over IPv6 some of Cloudflare's own
         * sites do not answer a session that has moved (December 2026).
         */
        fun openQuick(env: Env, account: Account, link: Tunnel, g: Nat64.Gateway, cancel: Cancel, socks: LocalSocks = Net.newSocks()): Tunnel {
            val way = link.way
            val config = env.secretFile(account.configFor(way))
            val l = link.socks
            val via = MiniJson.write(linkedMapOf(
                "socks" to "${l.host}:${l.port}", "user" to l.username, "password" to l.password,
                "gateway" to Nat64.embed(g, way.host), "ipv4" to account.ipv4
            ))
            return finish(config, way, socks, "", 12_000, cancel) {
                Core.start(
                    env, Core.USQUE, account.args(config.absolutePath, way, socks, noIpv6 = true),
                    mapOf("TRAMES_CLASSIC_KEX" to "1", "WM_VIA" to via), "Connected to MASQUE server", 24_000, cancel
                )
            }.first.also { it.independent = true }
        }

        /** The same over AmneziaWG; ready only after a completed handshake. [link]: another tunnel to run inside of. */
        fun openAwg(
            env: Env, account: AwgAccount, way: Way, timeoutMs: Long, cancel: Cancel, socks: LocalSocks = Net.newSocks(), link: LocalSocks? = null
        ): Pair<Tunnel, Long> {
            val config = env.secretFile(Awg.runConfig(account, way, socks, timeoutMs, link))
            return finish(config, way, socks, if (link == null) account.ipv6 else "", timeoutMs, cancel) {
                Core.start(env, Core.AWG, listOf("run", "-c", config.absolutePath), emptyMap(), "READY", timeoutMs + 1_000, cancel)
            }
        }

        private fun finish(
            config: File, way: Way, socks: LocalSocks, ipv6: String, timeoutMs: Long, cancel: Cancel, start: () -> Core
        ): Pair<Tunnel, Long> {
            try {
                val core = start()
                val t = Tunnel(way, socks, core, ipv6)
                try {
                    val ms = t.check(minOf(timeoutMs, 7_000).toInt()) ?: throw CoreFailed("connected, but no answer through the tunnel (${t.lastError})", core.rejected)
                    cancel.check()
                    return t to ms
                } catch (e: Exception) {
                    t.stop()
                    throw e
                }
            } finally {
                config.delete()
            }
        }
    }

    /**
     * Does IPv6 work inside? Asked before the apps get it: they prefer it, and
     * a tunnel that only pretends to carry it would leave them waiting.
     */
    fun carriesIpv6(): Boolean {
        if (ipv6.isEmpty()) return false
        // Plain HTTP: the certificate of a site is no matter here, and Android 7 does not know the newer ones
        val r = SocksCheck.check(
            socks.host, socks.port, socks.username, socks.password, 4_000,
            targetHost = Account.DNS_V6[0], path = "/cdn-cgi/trace", readBody = true, site = "www.cloudflare.com"
        )
        return r.ok && r.body.orEmpty().lines().any { it.startsWith("ip=") && ':' in it.drop(3) }
    }

    /** Where Cloudflare sees the address we go out with, and which of its nodes answers; null = no answer. */
    fun place(): Place? = Place.of(SocksCheck.check(socks.host, socks.port, socks.username, socks.password, 7_000, targetHost = "www.cloudflare.com", path = "/cdn-cgi/trace", readBody = true).body)

    /** Why the last [check] failed. */
    @Volatile var lastError = ""
        private set

    /**
     * One real request through the tunnel; its time in ms or null. A refusal
     * may be the fault of the site, so another one is asked before the tunnel
     * is blamed; silence is not worth a second wait.
     */
    fun check(timeoutMs: Int): Long? {
        val errors = ArrayList<String>()
        for ((host, path) in listOf(SocksCheck.TARGET_HOST to SocksCheck.TARGET_PATH, "www.gstatic.com" to "/generate_204")) {
            val r = SocksCheck.check(socks.host, socks.port, socks.username, socks.password, timeoutMs, targetHost = host, path = path)
            if (r.ok) return r.latencyMs
            errors += "$host: ${r.error}"
            if (r.error == "timeout") break
        }
        lastError = errors.joinToString()
        return null
    }
}

/**
 * Opera's free proxies (opera-proxy): a road to Cloudflare's registration when
 * nothing else gets there ([use]), and the way for everything when WARP itself
 * is blocked ([open]). Both go straight from the phone, outside any tunnel.
 */
object Opera {
    internal const val API_HOST = "api2.sec-tunnel.com"
    private const val DNS =
        "https://1.1.1.1/dns-query,https://1.0.0.1/dns-query,https://8.8.8.8/dns-query,https://9.9.9.9/dns-query,tls://77.88.8.8:853"
    private val NOWHERE = Way(true, "0.0.0.0", 443, "")

    /** How to ask for the list of servers: the name in the handshake, and the address if it comes from the phone's own DNS. */
    private class Road(val sni: String, val api: String?) {
        val name = "Opera, ${if (sni.isEmpty()) "no SNI" else "SNI $sni"}${if (api != null) ", the phone's DNS" else ""}"
    }

    // No name in the handshake as Opera's own client, the same with the
    // address from the phone's DNS, then names Russian networks let through
    private fun roads(): List<Road> {
        val system = try { java.net.InetAddress.getAllByName(API_HOST).firstOrNull { it is java.net.Inet4Address }?.hostAddress } catch (_: Exception) { null }
        return listOfNotNull(Road("", null), system?.let { Road("", it) }, Road("ozon.ru", null), Road("wb.ru", null))
    }

    /** [pick]: its own choice, the "fastest", loads a file from Google through every server and gives up when none gets it, although they work. */
    private fun start(env: Env, r: Road, pick: String, s: LocalSocks, socksMode: Boolean, cancel: Cancel): Core {
        val args = arrayListOf(
            "-bind-address", "${s.host}:${s.port}", "-country", "EU", "-verbosity", "30",
            "-timeout", "10s", "-init-retries", "1", "-server-selection", pick, "-fake-SNI", r.sni
        )
        if (socksMode) args.add(0, "-socks-mode")
        args += if (r.api != null) listOf("-api-address", r.api) else listOf("-bootstrap-dns", DNS)
        // Opera gives its list once and refuses it a moment later: the last one is kept beside WM's own files (tools/opera/trames.patch)
        val vars = mapOf("TRAMES_PROXY_AUTH" to "${s.username}:${s.password}", "WM_SERVERS" to java.io.File(env.workDir.absoluteFile.parentFile, "opera-servers.csv").path)
        return Core.start(env, Core.OPERA, args, vars, "READY opera-proxy", 30_000, cancel)
    }

    /** Runs [block] with a dialer through Opera; the proxy is stopped afterwards. */
    fun <T> use(env: Env, cancel: Cancel, block: (Dialer) -> T): T {
        var last: Exception = IllegalStateException("no attempt")
        for (r in roads()) for (pick in listOf("first", "random")) {
            val local = Net.newSocks()
            val core = try { start(env, r, pick, local, false, cancel) } catch (e: Cancelled) { throw e } catch (e: Exception) {
                env.log("${r.name}: ${e.message}")
                last = e
                break // the list itself does not come this way
            }
            try {
                return block(Dialers.httpProxy(local))
            } catch (e: Cancelled) {
                throw e
            } catch (e: Registrar.Refused) {
                throw e // Cloudflare has answered: the road is good
            } catch (e: Exception) {
                env.log("${r.name}, $pick server: ${e.message}")
                last = e
            } finally {
                core.stop()
            }
        }
        throw last
    }

    /**
     * A SOCKS5 server whose traffic goes through Opera: TCP only, no IPv6. A
     * server counts only when a file comes through it as well: some answer a
     * short question and then stall. [known]: the name of the road that worked
     * last, tried first. Returns the name of this one too.
     */
    fun open(env: Env, known: String?, cancel: Cancel, socks: LocalSocks = Net.newSocks()): Pair<Tunnel, String> {
        var last: Exception = IllegalStateException("no attempt")
        for (r in roads().sortedBy { it.name != known }) for (pick in listOf("first", "random", "random")) {
            val core = try { start(env, r, pick, socks, true, cancel) } catch (e: Cancelled) { throw e } catch (e: Exception) {
                env.log("${r.name}: ${e.message}")
                last = e
                break
            }
            val t = Tunnel(NOWHERE, socks, core, "")
            try {
                ready(t, cancel)
                env.log("${r.name}, $pick server: works")
                return t to r.name
            } catch (e: Exception) {
                t.stop()
                if (e is Cancelled) throw e
                env.log("${r.name}, $pick server: ${e.message}")
                last = e
            }
        }
        throw last
    }

    private fun ready(t: Tunnel, cancel: Cancel) {
        for (i in 0..2) {
            cancel.check()
            if (t.check(6_000) != null) {
                if (Http.stalls(Scanner.SPEED_HOST, "/__down?bytes=$PROBE", Dialers.socks(t.socks), PROBE, 10_000)) throw CoreFailed("answers, but a file does not come through", false)
                cancel.check()
                return
            }
            cancel.sleep(500) // it says "ready" a moment before it listens
        }
        throw CoreFailed("no answer (${t.lastError})", false)
    }

    private const val PROBE = 100_000
}
