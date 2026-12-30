// Checks the engine against the real WARP, with the same code the app runs.
//   Live <dir with libusque.so and libopera.so>
import app.wm.core.*
import java.io.File

private var bad = 0
private fun step(name: String, block: () -> String) {
    val t = System.nanoTime()
    val r = try { "ok    " + name + ": " + block() } catch (e: Exception) { bad++; "FAIL  $name: ${e.message ?: e}" }
    println("$r  [${(System.nanoTime() - t) / 100_000_000 / 10.0} s]")
}

fun main(args: Array<String>) {
    val env = Env(File(args[0]), File("build/live").apply { mkdirs() }) { println("        $it") }
    val cancel = Cancel()
    when (args.getOrNull(1)) {
        "outer" -> {
            // an account for the tunnel that gives this machine IPv6, see tools/live6.sh
            val a = Registrar(env, cancel).register()
            File("build/live/outer.json").writeText(a.configFor(Way(true, ScanPlan.HOSTS_H2[0], 443, "ozon.ru")))
            return
        }
        "v6" -> return overIpv6(env, cancel)
    }
    val reg = Registrar(env, cancel)
    lateinit var account: Account
    step("register the way the app does") { account = reg.register(); "tunnel address ${account.ipv4}" }
    step("DNS over HTTPS") { Doh.resolve(WarpApi.HOST_OLD).also { check(it.isNotEmpty()) }.toString() }
    for (r in reg.masked(Doh.resolve(WarpApi.HOST_OLD).take(1))) step("road: ${r.name}") { reg.registerVia(r).ipv4 }
    step("road: Opera") { reg.viaOpera().ipv4 }
    step("wrong name in the certificate is refused") {
        try {
            val name = "wrong.host.badssl.com"
            Http.request("GET", name, "/", Dialers.direct(java.net.InetAddress.getByName(name).hostAddress))
        } catch (e: javax.net.ssl.SSLException) {
            return@step e.message.orEmpty().take(80)
        }
        error("accepted")
    }

    var ways = emptyList<Way>()
    // Over HTTP/2 only the .2 addresses took MASQUE in December 2026: shown, in case it changes
    for (h in ScanPlan.HOSTS) for (n in listOf("", "ozon.ru")) {
        val w = Way(true, h, 443, n)
        println("        " + w.label + ": " + try { Tunnel.open(env, account, w, false, 3_000, cancel).also { it.first.stop() }.second.toString() + " ms" } catch (e: Exception) { e.message?.takeLast(60) })
    }
    step("first scan") {
        var last = ScanProgress(0, 0, 0)
        ways = Scanner(env, account, false, cancel, progress = { last = it }).scan(ScanPlan.stages(null))
        check(ways.isNotEmpty()) { "nothing works" }
        "$last, best: ${ways.map { it.label }}"
    }
    step("take the best found so far") {
        lateinit var s: Scanner
        s = Scanner(env, account, false, cancel, progress = { if (it.working >= 1) s.takeBest() })
        s.scan(ScanPlan.stages(null)).also { check(it.isNotEmpty()) }.size.toString()
    }
    step("spare account through our own tunnel") {
        val (t, _) = Tunnel.open(env, account, ways[0], false, 12_000, cancel)
        val spare = try { reg.registerVia(Registrar.Road("our tunnel", WarpApi.HOST_NEW, Dialers.socks(t.socks))) } finally { t.stop() }
        check(spare.deviceId != account.deviceId)
        Tunnel.open(env, spare, ways[0], false, 12_000, cancel).first.stop()
        "made and connects"
    }
    step("WARP+ key: taken on another device, a wrong one refused") {
        val (t, _) = Tunnel.open(env, account, ways[0], false, 12_000, cancel)
        try {
            val road = Registrar.Road("our tunnel", WarpApi.HOST_NEW, Dialers.socks(t.socks))
            val other = reg.registerVia(road)
            check(Updates.isLicense(account.license)) { "no key in the registration" }
            val kind = reg.setLicenseVia(road, other.deviceId, other.token, account.license)
            val no = try { reg.setLicenseVia(road, other.deviceId, other.token, "aaaaaaaa-bbbbbbbb-cccccccc"); 0 } catch (e: Registrar.Refused) { e.code }
            check(no in 400..499) { "a wrong key got $no" }
            "account is $kind, wrong key: HTTP $no"
        } finally { t.stop() }
    }
    step("list of releases") {
        val d = Dialer { h, p, ms -> Dialers.direct(java.net.InetAddress.getByName(h).hostAddress).dial(h, p, ms) }
        val feed = Updates.pickFromFeed(Http.request("GET", Updates.FEED_HOST, Updates.FEED_PATH, d).text, "0.1.0", 1)
        val any = Updates.ask(d, "0.1.0", 1, listOf("arm64-v8a"))
        check(feed != null && any != null) { "feed: $feed, either: $any" }
        val f = java.io.File.createTempFile("wm-release", ".apk")
        Updates.download(any, f, cancel, { d }) {}
        "${any.name}, ${any.file}, ${f.length()} bytes, SHA-256 is right, feed: ${feed.name}"
    }
    fun through(way: Way, pq: Boolean) {
        val (t, ms) = Tunnel.open(env, account, way, pq, 12_000, cancel)
        try {
            val trace = Http.request("GET", "www.cloudflare.com", "/cdn-cgi/trace", Dialers.socks(t.socks)).text
            check("warp=on" in trace) { trace }
            check(t.carriesIpv6()) { "no IPv6 inside" }
            val wrong = SocksCheck.check(t.socks.host, t.socks.port, "x", "y", 3_000)
            check(!wrong.ok) { "SOCKS works without the login" }
            println("        $ms ms, warp=on, ${Http.speed(Scanner.SPEED_HOST, "/__down?bytes=20000000", Dialers.socks(t.socks), 8_000) * 8 / 1_000_000} Mbit/s")
        } finally {
            t.stop()
        }
    }
    val host = ways.firstOrNull()?.host ?: ScanPlan.HOSTS[0]
    for (w in listOf(Way(false, host, 443, "ozon.ru"), Way(false, host, 8443, "wb.ru"), Way(true, ScanPlan.HOSTS_H2[0], 443, "ozon.ru"), Way(false, host, 443, "")))
        step("tunnel: ${w.label}") { through(w, false); "P-256" }
    step("AmneziaWG: device through our tunnel, scan, tunnel") {
        val (t, _) = Tunnel.open(env, account, ways[0], false, 12_000, cancel)
        val awg = try { reg.registerAwgVia(Registrar.Road("our tunnel", WarpApi.HOST_NEW, Dialers.socks(t.socks))) } finally { t.stop() }
        val found = Awg.scan(env, awg, Plan(null).awgTargets(), cancel)
        check(found.isNotEmpty()) { "no handshake anywhere" }
        println("        ${found.size} of 56 answer, best ${found[0].way.label} ${found[0].latencyMs} ms")
        val w = awgTunnel(env, awg, found, cancel)
        try {
            val trace = Http.request("GET", "www.cloudflare.com", "/cdn-cgi/trace", Dialers.socks(w.socks)).text
            check("warp=on" in trace) { trace }
            check(w.carriesIpv6()) { "no IPv6 inside" }
            check(!SocksCheck.check(w.socks.host, w.socks.port, "x", "y", 3_000).ok) { "SOCKS works without the login" }
            "warp=on, ${Http.speed(Scanner.SPEED_HOST, "/__down?bytes=20000000", Dialers.socks(w.socks), 8_000) * 8 / 1_000_000} Mbit/s"
        } finally {
            w.stop()
        }
    }
    fun out(name: String, open: (Tunnel) -> Pair<Tunnel, Long>) = step(name) {
        val (t, _) = Tunnel.open(env, account, ways[0], false, 12_000, cancel)
        try {
            val (x, ms) = open(t)
            try {
                fun ask(host: String, path: String, by: Tunnel) = try { Http.request("GET", host, path, Dialers.socks(by.socks)).text.trim().take(60) } catch (e: Exception) { "${e.message}" }
                for ((n, by) in listOf("before" to t, "after" to x)) println("        $n: Cloudflare says ${by.country()}, others " +
                    listOf("ipinfo.io" to "/country", "ifconfig.co" to "/country-iso", "api.country.is" to "/").joinToString { (h, p) -> "$h: ${ask(h, p, by)}" })
                val speed = Http.speed(Scanner.SPEED_HOST, "/__down?bytes=20000000", Dialers.socks(x.socks), 8_000) * 8 / 1_000_000
                val alone = Http.speed(Scanner.SPEED_HOST, "/__down?bytes=20000000", Dialers.socks(t.socks), 8_000) * 8 / 1_000_000
                check(!SocksCheck.check(x.socks.host, x.socks.port, "x", "y", 3_000).ok) { "SOCKS works without the login" }
                "$ms ms, $speed Mbit/s (without: $alone), IPv6: ${x.carriesIpv6()}"
            } finally { x.stop() }
        } finally { t.stop() }
    }
    for (link in listOf("our tunnel")) out("WARP inside WARP") { t ->
        val inner = reg.registerAwgVia(Registrar.Road(link, WarpApi.HOST_NEW, Dialers.socks(t.socks)))
        var r: Pair<Tunnel, Long>? = null
        for (w in Awg.inside()) {
            val one = try { Tunnel.openAwg(env, inner, w, 6_000, cancel, link = t.socks) } catch (e: Exception) { println("        ${w.endpoint}: ${e.message}"); null }
            if (one != null) { println("        ${w.endpoint}: ${one.second} ms, ${one.first.country()}"); if (r == null) r = one else one.first.stop() }
        }
        r ?: error("nothing answers inside")
    }
    for (region in listOf("EU", "AM", "AS")) out("Opera inside WARP: $region") { Tunnel.openOpera(env, region, it, cancel) }
    step("HTTP/2 on other addresses") {
        val f = Scanner(env, account, false, cancel).check(ScanPlan.byHand(Protocol.H2, listOf(443), listOf("ozon.ru"), ""))
        "${f.size} of 18"
    }
    step("tunnel with the post-quantum key exchange") { through(Way(false, host, 443, "ozon.ru"), true); "X25519MLKEM768 offered" }
    step("a dead address fails in time") {
        try { Tunnel.open(env, account, Way(false, "192.0.2.1", 443, ""), false, 5_000, cancel); error("connected?") } catch (e: CoreFailed) { e.message!! }
    }
    println(if (bad == 0) "all passed" else "$bad failed")
    System.exit(if (bad == 0) 0 else 1)
}

/** Everything over IPv6 only: registration, both transports, AmneziaWG. */
private fun overIpv6(env: Env, cancel: Cancel) {
    val reg = Registrar(env, cancel, v6First = true)
    var account: Account? = null
    step("IPv6: registration") { reg.registerVia(reg.plainNew().first().also { check(':' in it.name) }).also { account = it }.ipv4 }
    step("IPv6: old host, DNS over HTTPS") {
        val ip = Doh.resolve(WarpApi.HOST_OLD, true).first().also { check(':' in it) { it } }
        reg.registerVia(Registrar.Road("old host at $ip", WarpApi.HOST_OLD, Dialers.direct(ip))).ipv4 + " by $ip"
    }
    step("IPv6: cut hello") { reg.registerVia(reg.masked(emptyList()).first()).ipv4 }
    val a = account ?: Registrar(env, cancel).register()
    for (h2 in listOf(false, true)) step("IPv6: MASQUE, ${if (h2) "HTTP/2" else "HTTP/3"}") {
        val ways = (ScanPlan.HOSTS_V6 + "2606:4700:103::3" + "2606:4700:102::2").flatMap { h -> (if (h2) listOf(443) else ScanPlan.PORTS).map { Way(h2, h, it, "ozon.ru") } }
        val f = Scanner(env, a, false, cancel).check(ways)
        check(f.isNotEmpty()) { "nothing works" }
        f.joinToString { it.way.endpoint }
    }
    step("IPv6: AmneziaWG") {
        val awg = reg.registerAwgVia(Registrar(env, cancel).plainNew().first())
        val f = Awg.scan(env, awg, Awg.targetsV6(6, Awg.MASK), cancel)
        check(f.isNotEmpty()) { "no handshake" }
        val w = awgTunnel(env, awg, f, cancel).also { it.stop() }
        "${f.size} of 48 answer, tunnel through ${w.way.endpoint}"
    }
    println(if (bad == 0) "all passed" else "$bad failed")
    System.exit(if (bad == 0) 0 else 1)
}

/** The first of three that connects, as in the app: an address that has just answered may keep silent the next time. */
private fun awgTunnel(env: Env, a: AwgAccount, found: List<Scanner.Found>, cancel: Cancel): Tunnel {
    var last: Exception? = null
    for (f in found.take(3)) try { return Tunnel.openAwg(env, a, f.way, 10_000, cancel).first } catch (e: Exception) { println("        ${e.message}"); last = e }
    throw last!!
}
