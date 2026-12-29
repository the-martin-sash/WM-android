package app.wm.core

/** IPv6 of the network under the tunnel: none, beside IPv4, or alone (IPv4 at best through the operator's translation). */
enum class Net6 { NONE, BESIDE, ONLY }

/**
 * One way to reach WARP: transport, Cloudflare address, port and the site name
 * the operator sees ([sni]; blank = Cloudflare's own; for AmneziaWG the name in its mask).
 */
data class Way(val http2: Boolean, val host: String, val port: Int, val sni: String, val awg: Boolean = false) {
    val endpoint: String get() = (if (host.contains(':')) "[$host]" else host) + ":" + port
    val v6: Boolean get() = host.contains(':')
    val transport: String get() = if (awg) "AmneziaWG" else if (http2) "HTTP/2" else "HTTP/3"
    val label: String get() = "$transport $endpoint, SNI ${sni.ifEmpty { "Cloudflare" }}"

    fun toMap(): Map<String, Any?> = linkedMapOf("h2" to http2, "host" to host, "port" to port, "sni" to sni, "awg" to awg)

    companion object {
        fun fromMap(m: Map<String, Any?>): Way? {
            val host = m["host"] as? String ?: return null
            val port = (m["port"] as? Number)?.toInt() ?: return null
            if (!Net.isIp(host) || port !in 1..65535) return null
            return Way(m["h2"] == true, host, port, m["sni"] as? String ?: "", m["awg"] == true)
        }

        fun listToText(ways: List<Way>): String = MiniJson.write(ways.map { it.toMap() })

        @Suppress("UNCHECKED_CAST")
        fun listFromText(text: String): List<Way> = try {
            (MiniJson.parse(text) as List<Map<String, Any?>>).mapNotNull { fromMap(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/** What to check in a scan, and in which order. */
object ScanPlan {
    /** Over HTTP/3 only these four of Cloudflare's MASQUE addresses answer. */
    val HOSTS = listOf("162.159.198.1", "162.159.199.1", "162.159.198.2", "162.159.199.2")
    /** Over HTTP/2 the .1 ones do not take MASQUE; checked with every name, December 2026. */
    val HOSTS_H2 = HOSTS.filter { it.endsWith(".2") }
    /** The same over IPv6. */
    val HOSTS_V6 = listOf("2606:4700:103::1", "2606:4700:103::2")
    val HOSTS_H2_V6 = listOf("2606:4700:103::2")
    val PORTS = listOf(443, 8443)

    /** The address to take instead when [host] is known not to take MASQUE over HTTP/2; null = nothing against it. */
    fun insteadForHttp2(host: String): String? = when (host) {
        in HOSTS -> if (host in HOSTS_H2) null else host.dropLast(1) + "2"
        HOSTS_V6[0] -> HOSTS_H2_V6[0]
        else -> null
    }
    /** Checked only in a scan the user starts: these often fail on mobile networks. */
    val EXTRA_PORTS = listOf(4500, 500, 1701, 2408)
    val DEFAULT_SNI = listOf("ozon.ru", "wb.ru")

    /** For a scan by hand. Over HTTP/2 other addresses of the two networks answer as well: a few random ones are added. */
    fun byHand(protocol: Protocol, ports: List<Int>, names: List<String>, mask: String, v6: Boolean = false): List<Way> = when (protocol) {
        Protocol.AWG -> if (v6) Awg.targetsV6(12, mask, ports) else Awg.targets(3, mask, ports)
        Protocol.H2 -> (if (v6) HOSTS_H2_V6 else HOSTS_H2 + V4.flatMap { p -> (3..254).shuffled().take(8).map { "$p.$it" } })
            .flatMap { h -> ports.flatMap { p -> names.map { n -> Way(true, h, p, n) } } }
        else -> (if (v6) HOSTS_V6 else HOSTS).flatMap { h -> ports.flatMap { p -> names.map { n -> Way(false, h, p, n) } } }
    }

    private val V4 = listOf("162.159.198", "162.159.199")

    /**
     * Stages; the next one runs only when nothing in the previous one works.
     * [sni]: the user's own choice (blank = Cloudflare's name), null = WM decides.
     */
    fun stages(sni: String?, net6: Net6 = Net6.NONE): List<List<Way>> {
        val names = if (sni != null) listOf(sni) else DEFAULT_SNI
        // Every (SNI, port) pair on the first address, then on the next ones: a
        // pair that is let through shows up early
        val h3 = HOSTS.flatMap { h -> names.flatMap { n -> PORTS.map { p -> Way(false, h, p, n) } } }
        val h2 = HOSTS_H2.flatMap { h -> names.map { n -> Way(true, h, 443, n) } }
        val v6 = HOSTS_V6.flatMap { h -> names.flatMap { n -> PORTS.map { p -> Way(false, h, p, n) } } } +
            HOSTS_H2_V6.flatMap { h -> names.map { n -> Way(true, h, 443, n) } }
        val out = when (net6) {
            Net6.NONE -> arrayListOf(h3, h2)
            Net6.BESIDE -> arrayListOf(h3, h2, v6)
            Net6.ONLY -> arrayListOf(v6, h3, h2)
        }
        if (sni == null) {
            out += HOSTS.flatMap { h -> PORTS.map { p -> Way(false, h, p, "") } }
            out += HOSTS_H2.map { h -> Way(true, h, 443, "") }
        }
        return out
    }
}
