package app.wm.core

/** Where the traffic leaves for the internet once it is through the tunnel; [opera]: Opera's name of the region. */
enum class Exit(val opera: String? = null) { CLOUDFLARE, WARP, EUROPE("EU"), AMERICA("AM"), ASIA("AS") }

/**
 * WARP inside WARP. Cloudflare gives an address of the country a device
 * connects from, and it does not answer a device that comes straight from
 * inside WARP. So the second tunnel goes from inside the first one through a
 * public NAT64 gateway abroad: for Cloudflare the device is where the gateway
 * is. (The idea is Aether's, github.com/CluvexStudio/Aether.) The gateway sees
 * only encrypted packets between two addresses of Cloudflare.
 */
object Nat64 {
    /** [prefix]: the first 96 bits as text, ready to take the IPv4 address behind them. */
    class Gateway(val country: String, val prefix: String)

    /** Public gateways, see nat64.xyz. In December 2026 Finland and Britain carried 35 to 55 Mbit/s, the Netherlands 3 to 14. */
    val GATEWAYS = listOf(
        Gateway("FI", "2a01:4f9:c010:3f02:64::"),
        Gateway("GB", "2a00:1098:2c::5:"),
        Gateway("NL", "2a00:1098:2b::1:"),
        Gateway("DE", "2a01:4f8:c2c:123f:64::"),
        Gateway("DE", "2001:67c:2960:6464::"),
        Gateway("US", "2602:fc59:11:64::"),
        Gateway("US", "2602:fc59:b0:64::")
    )

    fun embed(g: Gateway, ipv4: String): String {
        val b = ipv4.split('.').map { it.toInt() }
        return g.prefix + "%x:%x".format(b[0] * 256 + b[1], b[2] * 256 + b[3])
    }

    /** The way of the second tunnel through [g]. */
    fun way(g: Gateway, port: Int = Awg.PORTS[0]) = Way(false, embed(g, "162.159.192.1"), port, "", awg = true)

    /** Gateways that answer now, asked through [link], in the order given. */
    fun alive(link: Tunnel, gateways: List<Gateway>): List<Gateway> {
        val ok = java.util.Collections.synchronizedSet(HashSet<Gateway>())
        gateways.map { g ->
            Thread {
                val s = link.socks
                val r = SocksCheck.check(s.host, s.port, s.username, s.password, 5_000, targetHost = embed(g, "1.1.1.1"), path = "/cdn-cgi/trace", site = "1.1.1.1")
                // any answer will do, a redirect too
                if (r.ok || r.error.orEmpty().startsWith("HTTP/")) ok += g
            }.apply { isDaemon = true; start() }
        }.forEach { it.join(8_000) }
        return gateways.filter { it in ok }
    }

    /**
     * Opens the second tunnel inside [link] through the first gateway that
     * lets it through; [first]: the country that worked the last time.
     */
    fun open(env: Env, account: AwgAccount, link: Tunnel, first: String?, cancel: Cancel, socks: LocalSocks = Net.newSocks()): Pair<Tunnel, Gateway> {
        val ready = alive(link, GATEWAYS.sortedBy { it.country != first })
        cancel.check()
        env.log("WARP inside WARP: gateways that answer: ${ready.joinToString { it.country }.ifEmpty { "none" }}")
        var last: Exception = IllegalStateException("no gateway answers")
        for (g in ready) try {
            return Tunnel.openAwg(env, account, way(g), 7_000, cancel, socks, link.socks).first to g
        } catch (e: Cancelled) {
            throw e
        } catch (e: Exception) {
            env.log("WARP inside WARP, ${g.country}: ${e.message}")
            last = e
        }
        throw last
    }
}
