package app.wm.core

import org.junit.Test
import java.net.ServerSocket
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EngineTest {
    private val key = Account.newDeviceKey()
    private val answer = """{"id":"dev1","config":{"peers":[{"public_key":"-----BEGIN PUBLIC KEY-----\nAA==\n-----END PUBLIC KEY-----\n",
        "endpoint":{"v4":"162.159.198.1:0","v6":"[2606:4700:103::1]:0"}}],
        "interface":{"addresses":{"v4":"172.16.0.2","v6":"2606:4700:110::2"}}}}"""

    @Test fun accountRoundTrip() {
        val a = Account.fromEnrollAnswer(answer, key, "tok")
        val b = Account.parse(a.toText())
        assertEquals("172.16.0.2", b.ipv4)
        assertEquals("dev1", b.deviceId)
        val w = Way(true, "162.159.199.2", 443, "ozon.ru")
        val cfg = MiniJson.parseObject(b.configFor(w))!!
        assertEquals("162.159.199.2", cfg["endpoint_h2_v4"])
        assertEquals("162.159.198.1", cfg["endpoint_v4"])
        assertEquals(key.sec1Base64, cfg["private_key"])
        val args = b.args("/c.json", w, LocalSocks("127.0.0.1", 5, "u", "p"))
        assertTrue("--http2" in args && args[args.indexOf("-s") + 1] == "ozon.ru")
        assertTrue("-s" !in b.args("/c.json", w.copy(sni = ""), LocalSocks("127.0.0.1", 5, "u", "p")))
    }

    @Test fun badAccountFiles() {
        assertNull(Account.parseOrNull("hello"))
        assertNull(Account.parseOrNull("""{"private_key":"x"}"""))
        assertFailsWith<IllegalArgumentException> { Account.fromEnrollAnswer("""{"config":{"peers":[{"public_key":"x"}]}}""", key, "") }
    }

    @Test fun deviceKeyIsSec1() {
        val b = java.util.Base64.getDecoder().decode(key.sec1Base64)
        assertEquals(121, b.size)
        assertEquals(0x30, b[0].toInt())
    }

    @Test fun ipsAndNames() {
        for (s in listOf("1.1.1.1", "162.159.198.2", "2606:4700:7::a29f:8969", "::1")) assertTrue(Net.isIp(s), s)
        for (s in listOf("", "1.1.1", "256.1.1.1", "a:b", "ozon.ru", "1:2")) assertTrue(!Net.isIp(s), s)
        for (s in listOf("ozon.ru", "a-b.example.com")) assertTrue(Net.isDomain(s), s)
        for (s in listOf("ozon", "-a.ru", "a b.ru", "https://ozon.ru", "1.1.1.1", "a.ru -x")) assertTrue(!Net.isDomain(s), s)
    }

    @Test fun base64() {
        for (n in 0..50) {
            val b = ByteArray(n) { (it * 37).toByte() }
            assertEquals(java.util.Base64.getEncoder().encodeToString(b), Net.base64(b))
        }
    }

    @Test fun scanPlan() {
        val s = ScanPlan.stages(null)
        assertEquals(16, s[0].size)
        assertEquals(16, s[0].distinct().size)
        assertEquals(listOf("ozon.ru", "ozon.ru", "wb.ru", "wb.ru"), s[0].take(4).map { it.sni })
        assertTrue(s[1].all { it.http2 && it.port == 443 && it.host.endsWith(".2") })
        assertEquals("", s[2][0].sni)
        val own = ScanPlan.stages("example.org")
        assertEquals(2, own.size)
        assertTrue(own.flatten().all { it.sni == "example.org" })
    }

    @Test fun waysAsText() {
        val w = listOf(Way(false, "162.159.198.1", 8443, "wb.ru"), Way(true, "2606:4700:103::1", 443, ""))
        assertEquals(w, Way.listFromText(Way.listToText(w)))
        assertEquals("[2606:4700:103::1]:443", w[1].endpoint)
        assertEquals(emptyList(), Way.listFromText("{"))
        assertEquals(emptyList(), Way.listFromText("""[{"host":"evil; rm","port":1}]"""))
    }

    @Test fun ladder() {
        val best = Way(false, "162.159.199.1", 8443, "wb.ru")
        val s = Ladder.steps(listOf(best), null).map { it.way }
        assertEquals(best, s[0])
        assertEquals(Way(false, "162.159.199.1", 443, "wb.ru"), s[1])
        assertEquals(Way(true, "162.159.198.2", 443, "wb.ru"), s[2])
        assertEquals(s.size, s.distinct().size)
        assertTrue(Ladder.steps(listOf(best), "a.ru").all { it.way.sni == "a.ru" })
        assertEquals("ozon.ru", Ladder.steps(emptyList(), null)[0].way.sni)
        assertEquals(listOf(0L, 3_000L, 60_000L), listOf(0, 1, 9).map { Ladder.delayMs(it, 0) })
        assertEquals(300_000L, Ladder.delayMs(1, 700_000))
    }

    @Test fun planFollowsTheSettings() {
        val h3 = Way(false, "162.159.199.1", 8443, "wb.ru")
        val awg = Way(false, "188.114.96.5", 500, "apteka.ru", awg = true)
        val auto = Plan(null)
        assertEquals(listOf(h3, awg), auto.keep(listOf(h3, awg)))
        assertTrue(auto.steps(listOf(awg, h3)).none { it.way.awg })
        assertEquals(h3, auto.steps(listOf(awg, h3))[0].way)
        assertTrue(auto.awgTargets().size == 56 && auto.awgTargets().all { Awg.isAddress(it.host) })
        assertTrue(!auto.manual)

        val h2 = Plan(null, Protocol.H2)
        assertTrue(h2.stages().flatten().isNotEmpty() && h2.stages().flatten().all { it.http2 })
        assertTrue(h2.steps(listOf(h3)).isNotEmpty() && h2.steps(listOf(h3)).all { it.way.http2 })
        assertEquals(emptyList(), h2.awgTargets())

        val only = Plan("a.ru", Protocol.AWG)
        assertTrue(!only.masque && only.stages().isEmpty() && only.steps(listOf(h3)).isEmpty())
        assertTrue(only.awgTargets().all { it.sni == "a.ru" })

        val fixed = Plan(null, fixed = Endpoint("162.159.198.2", 443))
        assertTrue(fixed.steps(listOf(h3)).all { it.way.host == "162.159.198.2" && it.way.port == 443 })
        assertEquals(6, fixed.steps(emptyList()).size)
        assertTrue(!fixed.awg)
        val fixedAwg = Plan(null, fixed = Endpoint("188.114.97.7", 1701))
        assertTrue(!fixedAwg.masque && fixedAwg.awg)
        assertEquals("188.114.97.7:1701", fixedAwg.awgTargets().single().endpoint)
    }

    @Test fun ipv6Ways() {
        val none = Plan(null)
        assertTrue((none.stages().flatten() + none.awgTargets() + none.steps(emptyList()).map { it.way }).none { it.v6 })
        val old = Way(false, "2606:4700:103::1", 443, "ozon.ru")
        assertEquals(emptyList(), none.keep(listOf(old)))

        val beside = Plan(null, net6 = Net6.BESIDE)
        assertEquals(listOf(false, false, true), beside.stages().take(3).map { s -> s.all { it.v6 } })
        assertTrue(!beside.steps(emptyList())[0].way.v6 && beside.steps(emptyList()).last().way.v6)
        assertEquals(old, beside.steps(listOf(old))[0].way)
        assertTrue(beside.steps(listOf(old)).first { it.way.http2 }.way.v6)
        assertTrue(beside.awgTargets().any { it.v6 })

        val only = Plan(null, net6 = Net6.ONLY)
        assertTrue(only.stages()[0].all { it.v6 } && only.steps(emptyList())[0].way.v6)
        assertTrue(only.stages().flatten().any { !it.v6 })
        assertTrue(Plan(null, Protocol.H2, net6 = Net6.ONLY).steps(emptyList())[0].way.let { it.v6 && it.http2 })

        for (w in Awg.targetsV6(6, "wb.ru") + ScanPlan.byHand(Protocol.H3, listOf(443), listOf(""), "", v6 = true)) assertTrue(w.v6 && Net.isIp(w.host), w.host)
        assertTrue(Awg.targetsV6(6, "wb.ru").all { Awg.isAddress(it.host) } && !Awg.isAddress(old.host))
        // set by hand: tried whatever the network looks like
        assertTrue(Plan(null, fixed = Endpoint("2606:4700:103::1", 443)).steps(emptyList()).isNotEmpty())
        assertTrue(Plan(null, fixed = Endpoint("2606:4700:d0::a29f:c001", 2408)).awgTargets().single().v6)
    }

    @Test fun updates() {
        fun list(vararg t: Pair<String, Boolean>) = MiniJson.write(t.map { mapOf("tag_name" to it.first, "prerelease" to it.second, "draft" to false) })
        // GitHub does not keep the order by number
        val tests = list("test-7" to true, "test-5" to true, "test-11" to true)
        assertEquals("test-11", Updates.pick(tests, "0.3.0", 7)?.name)
        assertNull(Updates.pick(tests, "0.3.0", 11))
        assertNull(Updates.pick(tests, "0.3.0", 0))
        val both = list("test-12" to true, "v0.10.0" to false, "v0.9.0" to false)
        assertEquals("0.10.0", Updates.pick(both, "0.9.1", 0)?.name)
        assertEquals("0.10.0", Updates.pick(both, "0.10.0", 11)?.name)
        assertNull(Updates.pick(both, "0.10.0", 0))
        assertEquals("test-12", Updates.pick(both, "0.11.0", 11)?.name)
        fun feed(vararg t: String) = "<feed>" + t.joinToString("") { """<entry><link href="https://github.com/the-martin-sash/WM-android/releases/tag/$it"/>""" }
        assertEquals("test-22", Updates.pickFromFeed(feed("test-9", "test-22"), "0.5.1", 21)?.name)
        assertEquals("0.6.0", Updates.pickFromFeed(feed("test-22", "v0.6.0"), "0.5.1", 0)?.name)
        assertNull(Updates.pickFromFeed(feed("test-22"), "0.5.1", 0))
        assertNull(Updates.pick("{}", "0.1.0", 1))
        // a release whose files are not there yet is not offered
        val rel = { tag: String, files: String -> """{"tag_name":"$tag","body":"text\n\n- **One** `x`\n* [Two](http://a)\n","assets":[$files]}""" }
        assertNull(Updates.pick("[" + rel("v0.7.0", "") + "]", "0.6.0", 0))
        val ready = Updates.pick("[" + rel("v0.7.0", """{"name":"SHA256SUMS.txt","state":"uploaded","size":9}""") + "]", "0.6.0", 0)
        assertEquals(listOf("One x", "Two"), ready?.notes)
        assertEquals(ready, Update.parseOrNull(ready!!.toText()))
        assertEquals(listOf("A & b"), Updates.pickFromFeed("<feed><entry><link href=\"https://github.com/the-martin-sash/WM-android/releases/tag/v0.7.0\"/><content type=\"html\">&lt;p&gt;x&lt;/p&gt;&lt;ul&gt;\n&lt;li&gt;A &amp;amp; b&lt;/li&gt;&lt;/ul&gt;</content></entry></feed>", "0.6.0", 0)?.notes)
        val sums = listOf("arm64-v8a", "universal").joinToString("") { "a".repeat(64) + "  WM-v0.7.0-$it.apk\n" }
        assertEquals("WM-v0.7.0-arm64-v8a.apk", Updates.fileFor(sums, listOf("arm64-v8a", "armeabi-v7a"))?.first)
        assertEquals("WM-v0.7.0-universal.apk", Updates.fileFor(sums, listOf("x86_64"))?.first)
        assertNull(Updates.fileFor("not a list", listOf("arm64-v8a")))
        assertEquals("162.159.199.2", ScanPlan.insteadForHttp2("162.159.199.1"))
        assertNull(ScanPlan.insteadForHttp2("162.159.198.2"))
        assertEquals(listOf("162.159.198.2", "162.159.199.2"), Ladder.steps(emptyList(), null).filter { it.way.http2 }.map { it.way.host })
        for (g in Nat64.GATEWAYS) assertTrue(Net.isIp(Nat64.embed(g, "162.159.192.1")), g.prefix)
        assertEquals("2a00:1098:2b::1:a29f:c001", Nat64.way(Nat64.GATEWAYS.first { it.country == "NL" }).host)
        val fi = Nat64.GATEWAYS.first { it.country == "FI" }
        assertEquals("FI", Nat64.order("GB", "FI").last().country)
        assertEquals("GB", Nat64.order("GB", "RU").first().country)
        assertTrue(Nat64.wrong("RU", fi, "RU") && !Nat64.wrong("FI", fi, "FI") && !Nat64.wrong("FI", fi, "RU") && !Nat64.wrong(null, fi, null))
        assertEquals("FI/HEL", Place.of("fl=1\nip=1.2.3.4\ncolo=HEL\nloc=FI\n").toString())
        assertNull(Place.of("<html>"))
        CountryWatch("RU").let { w -> assertEquals(listOf(false, false, false, true), listOf(null, "FI", null, "RU").map { w.turned(it) }) }
        CountryWatch("RU").let { w -> assertEquals(listOf(false, false), listOf("NL", "DE").map { w.turned(it) }) }
        CountryWatch("FI").let { w -> assertEquals(listOf(false, false), listOf("FI", "FI").map { w.turned(it) }) }
        CountryWatch(null).let { w -> assertEquals(listOf(false, false), listOf("FI", null).map { w.turned(it) }) }
        assertTrue(Updates.isLicense("abcd1234-ABCD1234-00000000") && !Updates.isLicense("abcd1234-ABCD1234"))
    }

    @Test fun endpoints() {
        assertEquals(Endpoint("1.2.3.4", 443), Endpoint.parse(" 1.2.3.4:443 "))
        assertEquals("[2606:4700:103::1]:443", Endpoint.parse("[2606:4700:103::1]:443").toString())
        for (s in listOf("", "1.2.3.4", "ozon.ru:443", "1.2.3.4:0", "1.2.3.4:70000", "2606:4700:103::1:443")) assertNull(Endpoint.parse(s), s)
    }

    @Test fun awgAccountAndMask() {
        val k = Net.base64(ByteArray(32) { 7 })
        val a = AwgAccount.fromRegistration(MiniJson.parseObject("""{"id":"d","config":{"peers":[{"public_key":"${AwgAccount.PEER_KEY}"}],"interface":{"addresses":{"v4":"172.16.0.2","v6":"2606::2"}}}}""")!!, k)
        assertEquals(listOf("172.16.0.2/32", "2606::2/128"), AwgAccount.parseOrNull(a.toText())!!.addresses)
        assertNull(AwgAccount.parseOrNull("{}"))
        val i1 = Awg.disguise("wb.ru")["i1"]!!
        assertEquals(2 * 1250 + 6, i1.length)
        val w = Way(false, "162.159.192.1", 2408, "wb.ru", awg = true)
        assertEquals(listOf(w), Way.listFromText(Way.listToText(listOf(w))))
        val c = MiniJson.parseObject(Awg.runConfig(a, w, LocalSocks("127.0.0.1", 9, "u", "p"), 5000))!!
        assertEquals("162.159.192.1:2408", (c["peer"] as Map<*, *>)["endpoint"])
    }

    @Test fun shortlistPrefersDifferentAddresses() {
        fun f(h: String, p: Int, ms: Long) = Scanner.Found(Way(false, h, p, "ozon.ru"), ms)
        val l = Scanner.shortlist(listOf(f("162.159.198.1", 443, 10), f("162.159.198.1", 8443, 11), f("162.159.199.1", 443, 30)))
        assertEquals(3, l.size)
        val m = Scanner.shortlist(listOf(f("162.159.198.1", 443, 1), f("162.159.198.1", 8443, 2), f("162.159.198.2", 443, 3), f("162.159.199.1", 443, 4)))
        assertEquals(listOf("162.159.198.1", "162.159.198.2", "162.159.199.1"), m.map { it.host })
    }

    @Test fun helloIsCutInsideTheName() {
        val name = "api.devices.cloudflare.com"
        val body = ByteArray(80) { 1 } + name.toByteArray() + ByteArray(40) { 2 }
        val rec = byteArrayOf(0x16, 3, 1, 0, body.size.toByte()) + body
        val seg = HelloSplit.cut(rec, name, HelloSplit.Mode.SEGMENTS)
        assertContentEquals(rec, seg[0] + seg[1])
        val recs = HelloSplit.cut(rec, name, HelloSplit.Mode.RECORDS)
        assertContentEquals(body, recs[0].drop(5).toByteArray() + recs[1].drop(5))
        for (p in seg + recs) assertTrue(!String(p, Charsets.ISO_8859_1).contains(name))
        for (r in recs) assertEquals(r.size - 5, ((r[3].toInt() and 255) shl 8) or (r[4].toInt() and 255))
    }

    @Test fun splitRelayPassesData() {
        ServerSocket(0).use { srv ->
            val got = java.util.concurrent.CompletableFuture<ByteArray>()
            Thread {
                srv.accept().use { s ->
                    val b = ByteArray(105)
                    java.io.DataInputStream(s.getInputStream()).readFully(b)
                    s.getOutputStream().write("ok".toByteArray())
                    got.complete(b)
                }
            }.start()
            val rec = byteArrayOf(0x16, 3, 1, 0, 100) + ByteArray(100) { it.toByte() }
            HelloSplit.connect("127.0.0.1", "x.example", srv.localPort, 2000, HelloSplit.Mode.SEGMENTS).use { c ->
                c.getOutputStream().write(rec)
                assertContentEquals(rec, got.get(3, java.util.concurrent.TimeUnit.SECONDS))
                assertEquals('o'.code, c.getInputStream().read())
            }
        }
    }

    @Test fun chunkedBody() {
        val s = Http.Chunked("4\r\nabcd\r\n3;x\r\nefg\r\n0\r\n\r\n".byteInputStream())
        assertEquals("abcdefg", String(s.readBytes()))
    }

    @Test fun psiphonConfigAndNotices() {
        val all = Wrap.entries.flatMap { it.protocols.toList() }
        assertEquals(all.size, all.toSet().size)
        assertEquals(Wrap.CDN_HTTPS, Wrap.of("FRONTED-MEEK-OSSH"))
        assertEquals(null, Wrap.of("?"))
        val c = MiniJson.parseObject(Psiphon.config(java.io.File("/x"), listOf(Wrap.OSSH, Wrap.QUIC), listOf(Wrap.QUIC, Wrap.TLS), "WIFI", 1080, false))!!
        assertEquals(listOf("OSSH", "QUIC-OSSH"), c["LimitTunnelProtocols"])
        assertEquals(listOf("QUIC-OSSH"), c["InitialLimitTunnelProtocols"])
        assertEquals(true, c["DisableTactics"])
        assertTrue("DisableReplay" !in c)
        val n = Psiphon.parse("""{"data":{"diagnosticID":"a","protocol":"OSSH"},"noticeType":"ActiveTunnel","timestamp":"t"}""")!!
        assertEquals("ActiveTunnel", n.first)
        assertEquals("OSSH", n.second["protocol"])
        assertEquals(null, Psiphon.parse("panic: {"))
        assertEquals("dial: timeout after # s", Psiphon.short("psiphon.x#12: server 77: dial: timeout after 20 s"))
    }

    /** The whole start with a program that talks as Psiphon's core does. */
    @Test fun psiphonWithoutServers() {
        val root = java.nio.file.Files.createTempDirectory("wm").toFile()
        java.io.File(root, "libpsiphon.so").apply {
            writeText("""#!/bin/sh
                echo '{"data":{"count":3},"noticeType":"CandidateServers"}'
                echo '{"data":{"protocol":"OSSH"},"noticeType":"ConnectingServer"}'
                echo '{"data":{"message":"psiphon.dial#7: i/o timeout"},"noticeType":"Info"}'
                exec sleep 30
            """.trimIndent() + "\n"); setExecutable(true)
        }
        val log = ArrayList<String>()
        val p = Psiphon(Env(root, root, { log += it }), java.io.File(root, "p"), null)
        val r = p.check(Wrap.OSSH, "WIFI", Cancel(), 1_500)
        assertTrue(!r.works && !r.noServers && "no connection in 1 s" in r.why, r.toString())
        assertTrue("servers 3, tried 1" in log.single() && "i/o timeout x1" in log.single(), log.toString())
        val cancel = Cancel()
        Thread { Thread.sleep(300); cancel.cancel() }.start()
        assertFailsWith<Cancelled> { p.check(Wrap.OSSH, "WIFI", cancel, 20_000) }
    }

    @Test fun silenceIsAStall() {
        // a proxy that gives a short answer and then nothing: as some of Opera's servers do
        ServerSocket(0).use { srv ->
            val held = java.util.Collections.synchronizedList(ArrayList<java.net.Socket>()) // one that is thrown away gets closed
            Thread { try { while (true) held += srv.accept() } catch (_: Exception) {} }.apply { isDaemon = true }.start()
            val silent = Dialer { _, _, t -> Dialers.connect("127.0.0.1", srv.localPort, t) }
            assertTrue(Http.stalls("x.example", "/", silent, 1_000, 8_000))
        }
        // nobody there at all: says nothing about a stall
        assertTrue(!Http.stalls("x.example", "/", Dialer { _, _, _ -> throw java.net.ConnectException("refused") }, 1_000, 1_000))
    }

    @Test fun coreStartReadyAndFailure() {
        val dir = java.nio.file.Files.createTempDirectory("wm").toFile()
        fun script(name: String, text: String) = java.io.File(dir, name).apply { writeText("#!/bin/sh\n$text\n"); setExecutable(true) }
        script("good", "echo hi; echo READY; exec sleep 30")
        script("bad", "echo '2026/12/23 10:00:00 UTC Failed to connect tunnel: tls: access denied'; exit 1")
        script("slow", "exec sleep 30")
        val env = Env(dir, dir)
        val c = Core.start(env, "good", emptyList(), emptyMap(), "READY", 3_000, Cancel())
        assertTrue(c.ready && c.alive)
        c.stop()
        assertTrue(!c.alive)
        val f = assertFailsWith<CoreFailed> { Core.start(env, "bad", emptyList(), emptyMap(), "READY", 3_000, Cancel()) }
        assertTrue(f.rejected)
        assertEquals("Failed to connect tunnel: tls: access denied", f.message)
        val cancel = Cancel()
        Thread { Thread.sleep(200); cancel.cancel() }.start()
        val t = System.nanoTime()
        assertFailsWith<Cancelled> { Core.start(env, "slow", emptyList(), emptyMap(), "READY", 20_000, cancel) }
        assertTrue(System.nanoTime() - t < 3_000_000_000)
    }
}
