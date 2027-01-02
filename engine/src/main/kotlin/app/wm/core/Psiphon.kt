package app.wm.core

import java.io.File

/** A way Psiphon hides its SSH; [protocols]: its own names for it. TapDance is missing: the core itself refuses it by now. */
enum class Wrap(val title: String, vararg val protocols: String) {
    OSSH("OSSH", "OSSH"),
    TLS("TLS-OSSH", "TLS-OSSH"),
    QUIC("QUIC-OSSH", "QUIC-OSSH"),
    SHADOWSOCKS("Shadowsocks", "SHADOWSOCKS-OSSH"),
    SSH("SSH", "SSH"),
    MEEK_HTTP("MEEK, HTTP", "UNFRONTED-MEEK-OSSH"),
    MEEK_HTTPS("MEEK, HTTPS", "UNFRONTED-MEEK-HTTPS-OSSH"),
    MEEK_TICKET("MEEK, HTTPS + ticket", "UNFRONTED-MEEK-SESSION-TICKET-OSSH"),
    CDN_HTTPS("CDN, HTTPS", "FRONTED-MEEK-OSSH"),
    CDN_HTTP("CDN, HTTP", "FRONTED-MEEK-HTTP-OSSH"),
    CDN_QUIC("CDN, QUIC", "FRONTED-MEEK-QUIC-OSSH"),
    /** Through the phone or computer of a volunteer. */
    CONDUIT(
        "Conduit, WebRTC", "INPROXY-WEBRTC-OSSH", "INPROXY-WEBRTC-TLS-OSSH", "INPROXY-WEBRTC-QUIC-OSSH", "INPROXY-WEBRTC-SHADOWSOCKS-OSSH", "INPROXY-WEBRTC-SSH",
        "INPROXY-WEBRTC-UNFRONTED-MEEK-OSSH", "INPROXY-WEBRTC-UNFRONTED-MEEK-HTTPS-OSSH", "INPROXY-WEBRTC-UNFRONTED-MEEK-SESSION-TICKET-OSSH",
        "INPROXY-WEBRTC-FRONTED-MEEK-OSSH", "INPROXY-WEBRTC-FRONTED-MEEK-HTTP-OSSH", "INPROXY-WEBRTC-FRONTED-MEEK-QUIC-OSSH"
    ),
    CONJURE("Conjure", "CONJURE-OSSH"),
    LIGHT("LIGHT, TLS / QUIC", "LIGHT-TLS-TLS-SSH", "LIGHT-TLS-QUIC-SSH", "LIGHT-QUIC-TLS-SSH", "LIGHT-QUIC-QUIC-SSH");

    companion object {
        fun of(protocol: String?): Wrap? = entries.firstOrNull { protocol in it.protocols }
    }
}

/**
 * Psiphon's tunnel core as one more way around a block: SSH in one of many
 * wrappings to Psiphon's own servers, without WARP. Its local SOCKS5 server
 * takes names and TCP only; the login is WM's addition (tools/psiphon/wm.patch).
 * [dir] holds the core's own files (servers, what worked last) and is used by one
 * core at a time; [servers]: the list that came with WM.
 */
class Psiphon(private val env: Env, private val dir: File, private val servers: File?) {
    /** What the core has told: [protocol] and [region] of the server it uses. */
    private class Ear : (String) -> Unit {
        @Volatile var protocol: String? = null
        @Volatile var region: String? = null
        @Volatile var servers = -1
        @Volatile var listProblem: String? = null
        val tried = java.util.TreeMap<String, Int>()
        val failures = HashMap<String, Int>()

        override fun invoke(line: String) {
            val n = parse(line) ?: return
            val d = n.second
            when (n.first) {
                "ActiveTunnel" -> protocol = d["protocol"] as? String
                "ConnectedServerRegion" -> region = d["serverRegion"] as? String
                "ConnectingServer" -> (d["protocol"] as? String)?.let { synchronized(this) { tried[it] = (tried[it] ?: 0) + 1 } }
                "CandidateServers" -> servers = maxOf(servers, (d["count"] as? Number)?.toInt() ?: 0)
                "Info", "Warning", "Error" -> {
                    val m = d["message"] as? String ?: return
                    if ("server list" in m && ("rror" in m || "fail" in m)) listProblem = m.takeLast(200)
                    if ("rror" in m || "fail" in m || "timeout" in m || "exceeded" in m) synchronized(this) { short(m).let { failures[it] = (failures[it] ?: 0) + 1 } }
                }
            }
        }

        val untried: Boolean get() = synchronized(this) { tried.isEmpty() }

        /** In a few words, for the log. */
        fun summary(): String = synchronized(this) {
            val why = failures.entries.sortedByDescending { it.value }.take(3).joinToString("; ") { "${it.key} x${it.value}" }
            "servers ${if (servers < 0) "?" else servers}, tried ${tried.values.sum()}" + (if (why.isEmpty()) "" else "; $why") + (listProblem?.let { "; list: $it" } ?: "")
        }
    }

    class NoServers : Exception("no servers")
    /** There are servers, but the core has not tried one: it lacks settings that Psiphon gives out itself, for Conduit say. */
    class NoSettings : Exception("the core has no settings for it")

    /** A working tunnel, how the core reached it and the time it took. */
    class Link(val tunnel: Tunnel, val protocol: String, val region: String?, val ms: Long)

    /**
     * Connects with [wraps]; [first]: those of them to begin with. The core tries
     * many servers at once and goes on until [timeoutMs].
     */
    fun open(wraps: List<Wrap>, first: List<Wrap>, network: String, timeoutMs: Long, cancel: Cancel, socks: LocalSocks = Net.newSocks(), fresh: Boolean = false): Link {
        dir.mkdirs()
        val from = System.nanoTime()
        fun passed() = (System.nanoTime() - from) / 1_000_000
        val ear = Ear()
        val own = Cancel()
        // nothing to try is no reason to wait for minutes, but the list may still be on its way
        val idleNow = java.util.concurrent.atomic.AtomicBoolean()
        Thread({
            try { own.sleep(IDLE_MS) } catch (_: Exception) { return@Thread }
            if (wraps.size == 1 && ear.untried) { idleNow.set(true); own.cancel() }
        }, "psiphon-idle").apply { isDaemon = true }.start()
        val config = env.secretFile(config(dir, wraps, first, network, socks.port, fresh))
        try {
            return cancel.guard({ own.cancel() }) {
                val args = arrayListOf("-config", config.absolutePath, "-dataRootDirectory", dir.absolutePath)
                if (servers?.exists() == true) args += listOf("-serverList", servers.absolutePath)
                val core = Core.start(env, Core.PSIPHON, args, mapOf("WM_PROXY_AUTH" to "${socks.username}:${socks.password}"), READY, timeoutMs, own, LOST, ear)
                val t = Tunnel(NOWHERE, socks, core, "")
                try {
                    for (i in 0..3) {
                        if (t.check(10_000) != null) {
                            // told a moment after "connected"
                            for (k in 0 until 40) if (ear.protocol == null || ear.region == null) own.sleep(50)
                            own.check()
                            return@guard Link(t, ear.protocol ?: "?", ear.region, passed())
                        }
                        own.sleep(1_000)
                    }
                    throw CoreFailed("connected, but no answer (${t.lastError})", false)
                } catch (e: Exception) {
                    t.stop()
                    throw e
                }
            }
        } catch (e: Exception) {
            cancel.check()
            env.log("Psiphon, ${if (wraps.size == 1) wraps[0].title else "all wrappings"}: ${ear.summary()}")
            if (idleNow.get()) throw if (ear.servers > 0) NoSettings() else NoServers()
            if (e is CoreFailed && "connected, but" !in e.message.orEmpty()) throw CoreFailed(if (passed() >= timeoutMs) "no connection in ${timeoutMs / 1000} s" else e.message!!, false)
            throw e
        } finally {
            own.cancel()
            config.delete()
        }
    }

    /** What came of one wrapping; [ms] < 0: it did not connect, and [why]. */
    class Result(val wrap: Wrap, val ms: Long, val noServers: Boolean = false, val noSettings: Boolean = false, val why: String = "", val region: String? = null, val kbits: Long = 0, val telegram: Boolean = false, val youtube: Boolean = false) {
        val works get() = ms >= 0
        override fun toString() = wrap.title + ": " + if (!works) why
            else "connected in ${ms / 1000} s, server in ${region ?: "?"}, $kbits kbit/s, Telegram ${if (telegram) "yes" else "no"}, YouTube ${if (youtube) "yes" else "no"}"
    }

    /** One wrapping by itself: does it connect here, and what goes through it. */
    fun check(wrap: Wrap, network: String, cancel: Cancel, timeoutMs: Long = 120_000): Result = try {
        val l = open(listOf(wrap), emptyList(), network, timeoutMs, cancel, fresh = true)
        try {
            val d = Dialers.socks(l.tunnel.socks)
            val telegram = Reach.telegram(d)
            val youtube = Reach.youtube(d)
            // Cloudflare turns some of Psiphon's addresses away
            var speed = Http.speed(Scanner.SPEED_HOST, "/__down?bytes=5000000", d, 6_000) * 8 / 1000
            if (speed == 0L) speed = Http.speed("dl.google.com", "/android/repository/platform-tools-latest-linux.zip", d, 6_000) * 8 / 1000
            cancel.check()
            Result(wrap, l.ms, region = l.region, kbits = speed, telegram = telegram, youtube = youtube)
        } finally {
            l.tunnel.stop()
        }
    } catch (e: Cancelled) {
        throw e
    } catch (e: NoServers) {
        Result(wrap, -1, noServers = true, why = e.message!!)
    } catch (e: NoSettings) {
        Result(wrap, -1, noSettings = true, why = e.message!!)
    } catch (e: Exception) {
        cancel.check()
        Result(wrap, -1, why = e.message ?: e.toString())
    }

    companion object {
        private val NOWHERE = Way(true, "0.0.0.0", 443, "")
        private const val IDLE_MS = 45_000L
        private const val READY = "\"data\":{\"count\":1},\"noticeType\":\"Tunnels\""
        private const val LOST = "\"data\":{\"count\":0},\"noticeType\":\"Tunnels\""

        /** The list and its key are in Psiphon's own clients, the two ids below are those of builds without a sponsor. */
        const val SERVER_LIST = "https://s3.amazonaws.com//psiphon/web/mjr4-p23r-puwl/server_list_compressed"
        private const val LIST_KEY =
        "MIICIDANBgkqhkiG9w0BAQEFAAOCAg0AMIICCAKCAgEAt7Ls+/39r+T6zNW7GiVpJfzq/xvL9SBH" +
        "5rIFnk0RXYEYavax3WS6HOD35eTAqn8AniOwiH+DOkvgSKF2caqk/y1dfq47Pdymtwzp9ikpB1C5" +
        "OfAysXzBiwVJlCdajBKvBZDerV1cMvRzCKvKwRmvDmHgphQQ7WfXIGbRbmmk6opMBh3roE42Kcot" +
        "LFtqp0RRwLtcBRNtCdsrVsjiI1Lqz/lH+T61sGjSjQ3CHMuZYSQJZo/KrvzgQXpkaCTdbObxHqb6" +
        "/+i1qaVOfEsvjoiyzTxJADvSytVtcTjijhPEV6XskJVHE1Zgl+7rATr/pDQkw6DPCNBS1+Y6fy7G" +
        "stZALQXwEDN/qhQI9kWkHijT8ns+i1vGg00Mk/6J75arLhqcodWsdeG/M/moWgqQAnlZAGVtJI1O" +
        "geF5fsPpXu4kctOfuZlGjVZXQNW34aOzm8r8S0eVZitPlbhcPiR4gT/aSMz/wd8lZlzZYsje/Jr8" +
        "u/YtlwjjreZrGRmG8KMOzukV3lLmMppXFMvl4bxv6YFEmIuTsOhbLTwFgh7KYNjodLj/LsqRVfwz" +
        "31PgWQFTEPICV7GCvgVlPRxnofqKSjgTWI4mxDhBpVcATvaoBl1L/6WLbFvBsoAUBItWwctO2xal" +
        "KxF5szhGm8lccoc5MZr8kfE0uxMgsxz4er68iCID+rsCAQM="

        private const val NO_ID = "FFFFFFFFFFFFFFFF"

        internal fun config(dir: File, wraps: List<Wrap>, first: List<Wrap>, network: String, port: Int, fresh: Boolean): String {
            fun names(l: List<Wrap>) = l.flatMap { it.protocols.toList() }
            val begin = first.filter { it in wraps }
            return MiniJson.write(linkedMapOf<String, Any?>(
                "PropagationChannelId" to NO_ID, "SponsorId" to NO_ID, "ClientPlatform" to "Android_WM", "ClientVersion" to "1",
                "RemoteServerListURLs" to listOf(mapOf("URL" to Net.base64(SERVER_LIST.toByteArray()))),
                "RemoteServerListSignaturePublicKey" to LIST_KEY,
                "DataRootDirectory" to dir.absolutePath,
                "LocalSocksProxyPort" to port, "DisableLocalHTTPProxy" to true,
                "NetworkID" to network,
                "LimitTunnelProtocols" to names(wraps),
                "EmitDiagnosticNotices" to true
            ).also {
                if (begin.isNotEmpty()) {
                    it["InitialLimitTunnelProtocols"] = names(begin)
                    it["InitialLimitTunnelProtocolsCandidateCount"] = 200
                }
                if (fresh) it["DisableReplay"] = true
            })
        }

        /** One line of the core's output: the kind of the notice and its data. */
        internal fun parse(line: String): Pair<String, Map<String, Any?>>? {
            if (!line.startsWith("{")) return null
            val m = try { MiniJson.parseObject(line) } catch (_: Exception) { return null } ?: return null
            @Suppress("UNCHECKED_CAST")
            return (m["noticeType"] as? String ?: return null) to (m["data"] as? Map<String, Any?> ?: emptyMap())
        }

        /** The end of an error says what went wrong; numbers in it would make every one different. */
        internal fun short(m: String): String = m.split(": ").takeLast(2).joinToString(": ").replace(Regex("[0-9a-fA-F]{8,}|\\d+"), "#").takeLast(90)
    }
}

/** Do two things people care about most work through a dialer? */
object Reach {
    /** Telegram's first question to its server, as the app asks it. */
    fun telegram(d: Dialer): Boolean = listOf("149.154.167.51", "149.154.175.50").any { ip ->
        try {
            d.dial(ip, 443, 10_000).use { s ->
                s.soTimeout = 8_000
                val b = java.nio.ByteBuffer.allocate(48).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                b.putInt(-0x11111112).putInt(40).putLong(0).putLong((System.currentTimeMillis() / 1000) shl 32).putInt(20).putInt(0xbe7e8ef1.toInt())
                b.put(ByteArray(16) { it.toByte() })
                s.getOutputStream().write(b.array())
                s.getInputStream().read() >= 0
            }
        } catch (_: Exception) {
            false
        }
    }

    fun youtube(d: Dialer): Boolean = try {
        Http.request("GET", "www.youtube.com", "/generate_204", d, timeoutMs = 10_000).code == 204 &&
            Http.request("GET", "redirector.googlevideo.com", "/generate_204", d, timeoutMs = 10_000).code in 200..404
    } catch (_: Exception) {
        false
    }
}
