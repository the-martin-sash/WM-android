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
            // somebody else's site, slow at times
            for (i in 1..3) try {
                Http.request("GET", name, "/", Dialers.direct(java.net.InetAddress.getByName(name).hostAddress))
                break
            } catch (e: java.net.SocketTimeoutException) { if (i == 3) return@step "the test site does not answer, not checked" }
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
    /** Where we come out and how quickly, behind a second layer. */
    fun seen(x: Tunnel): String {
        fun ask(host: String, path: String) = try { Http.request("GET", host, path, Dialers.socks(x.socks)).text.trim().replace(Regex("\\s+"), " ").take(60) } catch (e: Exception) { "${e.message}" }
        check(!SocksCheck.check(x.socks.host, x.socks.port, "x", "y", 3_000).ok) { "SOCKS works without the login" }
        val speed = try {
            Http.fetch("https://github.com/the-martin-sash/WM-android/releases/download/v0.6.0/WM-v0.6.0-universal.apk", Dialers.socks(x.socks)) { f ->
                val start = System.nanoTime(); val buf = ByteArray(32 * 1024); var n = 0L
                while (System.nanoTime() - start < 6_000_000_000) { val r = f.stream.read(buf); if (r < 0) break; n += r }
                n * 8_000 / (System.nanoTime() - start)
            }
        } catch (e: Exception) { println("        speed: ${e.message}"); 0L }
        return "${x.place()} for Cloudflare, ${ask("api.country.is", "/")} for others, $speed Mbit/s from GitHub"
    }
    step("Telegram and YouTube through Opera") {
        val (t, _) = Tunnel.open(env, account, ways[0], false, 12_000, cancel)
        try {
            println("        plain WARP: ${messengers(t, t)}")
            for (r in listOf("EU", "AM")) try {
                val x = Tunnel.openOpera(env, r, t, cancel).first
                try { println("        Opera $r: ${messengers(x, t)}") } finally { x.stop() }
            } catch (e: Exception) { println("        Opera $r: ${e.message}") }
            // Opera from abroad: our own country's network then sees no connection to Opera's servers behind WARP
            val other = reg.registerVia(Registrar.Road("our tunnel", WarpApi.HOST_NEW, Dialers.socks(t.socks)))
            for (g in Nat64.alive(t, Nat64.GATEWAYS).distinctBy { it.country }.take(3)) try {
                val q = Tunnel.openQuick(env, other, t, g, cancel)
                try {
                    val from = System.nanoTime()
                    val x = Tunnel.openOpera(env, "EU", q, cancel).first
                    try { println("        Opera EU from ${g.country}, opened in ${(System.nanoTime() - from) / 1_000_000} ms: ${seen(x)}${messengers(x, q)}") } finally { x.stop() }
                } finally { q.stop() }
            } catch (e: Exception) { println("        Opera EU from ${g.country}: ${e.message}") }
        } finally { t.stop() }
        "see above"
    }
    step("WARP inside WARP") {
        val (t, _) = Tunnel.open(env, account, ways[0], false, 12_000, cancel)
        try {
            println("        first tunnel: ${seen(t)}")
            val inner = reg.registerAwgVia(Registrar.Road("our tunnel", WarpApi.HOST_NEW, Dialers.socks(t.socks)))
            // the machine is not in one of the gateways' countries every time, so two of them
            val got = listOf("NL", "FI").map { c ->
                val (x, g) = Nat64.open(env, inner, t, c, cancel)
                try { println("        ${g.country}: ${seen(x)}"); x.place()?.country.let { c -> check(c == g.country) { "$c instead of ${g.country}" } }; g.country } finally { x.stop() }
            }
            got.joinToString()
        } finally { t.stop() }
    }
    step("Quick exit: made through a gateway, then over our own line") {
        val (t, _) = Tunnel.open(env, account, ways.first { !it.http2 }, false, 12_000, cancel)
        try {
            val other = reg.registerVia(Registrar.Road("our tunnel", WarpApi.HOST_NEW, Dialers.socks(t.socks)))
            val home = t.place()
            val ready = Nat64.alive(t, Nat64.GATEWAYS)
            println("        we are at $home, gateways: ${ready.map { it.country }}")
            val got = ready.distinctBy { it.country }.filter { g ->
                try {
                    Tunnel.openQuick(env, other, t, g, cancel).let { x ->
                        try {
                            println("        ${g.country}: ${x.core.said("Quick exit: ")}, ${seen(x)}")
                            for (i in 1..3) { Thread.sleep(5_000); x.place().let { p -> check(p?.country == g.country) { "sites see $p" } } }
                            println("        ${g.country}: ${probe(x)}")
                        } finally { x.stop() }
                    }
                    true
                } catch (e: Exception) { println("        ${g.country}: ${e.message}"); false }
            }.map { it.country }
            check(got.isNotEmpty()) { "through none of them" }
            // the session ends with the tunnel's own reason when a gateway leads nowhere
            val nowhere = try { Tunnel.openQuick(env, other, t, Nat64.Gateway("XX", "2001:db8:64::"), cancel).stop(); "connected?" } catch (e: Exception) { e.message }
            println("        a dead gateway: $nowhere")
            check("no handshake" in nowhere.orEmpty())
            "country stays through $got"
        } finally { t.stop() }
    }
    step("Opera inside WARP") {
        val (t, _) = Tunnel.open(env, account, ways[0], false, 12_000, cancel)
        try {
            // free servers, one region or another may be down
            val got = listOf("EU", "AM").filter { r ->
                try { Tunnel.openOpera(env, r, t, cancel).first.let { x -> try { println("        $r: ${seen(x)}") } finally { x.stop() } }; true } catch (e: Exception) { println("        $r: ${e.message}"); false }
            }
            check(got.isNotEmpty()) { "no region works" }
            got.joinToString()
        } finally { t.stop() }
    }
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

/** What Telegram and YouTube need from the tunnel [x]; names are looked up through [dns]. */
private fun messengers(x: Tunnel, dns: Tunnel): String {
    val d = Dialers.socks(x.socks)
    fun timed(name: String, block: () -> String): java.util.concurrent.FutureTask<String> {
        val f = java.util.concurrent.FutureTask {
            val s = System.nanoTime()
            val r = try { block() } catch (e: Exception) { "NO, ${e.message ?: e}".take(150) }
            "\n            $name: $r, ${(System.nanoTime() - s) / 1_000_000} ms"
        }
        Thread(f).start()
        return f
    }
    /** Telegram's first question to its server, as the app asks it. */
    fun telegram(ip: String, port: Int): String = d.dial(ip, port, 10_000).use { s ->
        s.soTimeout = 8_000
        val b = java.nio.ByteBuffer.allocate(48).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.putInt(-0x11111112).putInt(40).putLong(0).putLong((System.currentTimeMillis() / 1000) shl 32).putInt(20).putInt(0xbe7e8ef1.toInt()).put(ByteArray(16) { it.toByte() })
        s.getOutputStream().write(b.array())
        val a = ByteArray(28); var n = 0
        while (n < a.size) { val r = s.getInputStream().read(a, n, a.size - n); if (r < 0) break; n += r }
        val code = if (n == 28) java.nio.ByteBuffer.wrap(a).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(24) else 0
        if (code == 0x05162463) "ok, Telegram answers" else "connected, but the answer is $n bytes"
    }
    fun web(host: String, path: String, at: String = host) = Http.request("GET", host, path, Dialer { _, p, w -> d.dial(at, p, w) }, timeoutMs = 10_000).let { "HTTP/${it.code}, ${it.body.size} bytes" }
    val all = ArrayList<java.util.concurrent.FutureTask<String>>()
    for (ip in listOf("149.154.175.50", "149.154.167.51", "149.154.167.91", "91.108.56.130")) for (p in listOf(443, 80, 5222)) all += timed("telegram $ip:$p") { telegram(ip, p) }
    val out = StringBuilder()
    all.forEach { out.append(it.get()) }
    for (h in listOf("web.telegram.org", "www.youtube.com", "youtubei.googleapis.com", "i.ytimg.com", "redirector.googlevideo.com", "www.google.com")) {
        val path = if ("youtubei" in h || "googlevideo" in h || h == "www.youtube.com") "/generate_204" else "/"
        out.append(timed("$h by name") { web(h, path) }.get())
        val ip = try { Doh.over(Dialers.socks(dns.socks), h).firstOrNull { ':' !in it } } catch (_: Exception) { null }
        if (ip != null) out.append(timed("$h by address $ip") { web(h, path, ip) }.get())
    }
    for ((ip, host) in listOf("1.1.1.1" to "one.one.one.one", "8.8.8.8" to "dns.google")) out.append(timed("another address, $ip:443") { web(host, "/", ip) }.get())
    for (p in listOf(853, 80, 5228, 8443)) out.append(timed("port $p") { d.dial(if (p == 5228) "mtalk.google.com" else if (p == 853) "dns.google" else "www.cloudflare.com", p, 10_000).close(); "connects" }.get())
    out.append(timed("YouTube player") {
        val body = """{"videoId":"jNQXAC9IVRw","context":{"client":{"clientName":"ANDROID","clientVersion":"20.10.38","androidSdkVersion":34,"hl":"en"}}}"""
        val r = Http.request("POST", "youtubei.googleapis.com", "/youtubei/v1/player", d, mapOf("Content-Type" to "application/json", "User-Agent" to "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip"), body, 15_000)
        val status = Regex("\"playabilityStatus\":\\s*\\{.{0,260}", RegexOption.DOT_MATCHES_ALL).find(r.text)?.value.orEmpty().replace(Regex("\\s+"), " ")
        val cdn = Regex("https://[a-z0-9-]+\\.googlevideo\\.com").find(r.text)?.value?.drop(8)
        "HTTP/${r.code}, $status; video server $cdn: " + if (cdn == null) "none" else try { web(cdn, "/generate_204") } catch (e: Exception) { "NO, ${e.message}" }
    }.get())
    val many = (1..30).map { timed("") { web("i.ytimg.com", "/vi/jNQXAC9IVRw/hqdefault.jpg") } }.map { it.get() }
    out.append("\n            30 pictures at once: ${many.count { "HTTP/200" in it }} came, ").append(many.firstOrNull { "HTTP/200" !in it }?.trim().orEmpty())
    return out.toString()
}

/** Which sites answer through [x], and what they see. */
private fun probe(x: Tunnel): String = listOf(
    Triple("www.cloudflare.com", "", "/cdn-cgi/trace"), Triple("speed.cloudflare.com", "", "/cdn-cgi/trace"), Triple("cp.cloudflare.com", "", "/"),
    Triple("discord.com", "", "/"), Triple("www.gstatic.com", "", "/generate_204"), Triple("ident.me", "", "/"), Triple("api.ipify.org", "", "/"),
    Triple("ifconfig.co", "", "/country-iso"), Triple("ip-api.com", "", "/line/?fields=countryCode,query"), Triple("checkip.amazonaws.com", "", "/")
).map { (site, at, path) ->
    val out = java.util.concurrent.FutureTask {
        val r = SocksCheck.check(x.socks.host, x.socks.port, x.socks.username, x.socks.password, 6_000, targetHost = at.ifEmpty { site }, path = path, readBody = true, site = site)
        "\n            $site $at: " + (if (r.ok) "${r.latencyMs} ms" else "${r.error}") + " " + (Place.of(r.body)?.let { p -> "$p " + r.body.orEmpty().lines().filter { it.startsWith("ip=") || it.startsWith("warp=") } } ?: r.body.orEmpty().trim().replace("\n", " ").take(60))
    }
    Thread(out).start(); out
}.joinToString("") { it.get() }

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
