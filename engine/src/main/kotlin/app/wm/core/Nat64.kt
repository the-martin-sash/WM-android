package app.wm.core

/** Where the traffic leaves for the internet: from WARP, from a WARP inside it abroad, or, [direct], without WARP through the servers of Opera or Psiphon. */
enum class Exit(val direct: Boolean = false) { CLOUDFLARE, WARP, PSIPHON(true), TOR(true) }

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

    /** The countries a gateway is in, in the order WM offers them. */
    val countries = GATEWAYS.map { it.country }.distinct()

    /**
     * The order to try them in: [want] is the country the user chose (the rest
     * still follow it as a fallback); [first] worked the last time; our own
     * country is of no use while there is another one.
     */
    fun order(first: String?, home: String?, want: String? = null): List<Gateway> =
        GATEWAYS.sortedBy { if (it.country == want) 0 else if (it.country == home) 3 else if (it.country == first) 1 else 2 }

    /** Sites would see our own country although the gateway is abroad. */
    fun wrong(seen: String?, g: Gateway, home: String?) = seen != null && seen == home && seen != g.country

    /** Can [link] be the way to a quick exit? Only HTTP/3 can change its line, and the gateways take IPv4 only. */
    fun quickPossible(link: Tunnel) = !link.way.awg && !link.way.http2 && !link.way.v6

    /** Through the first gateways of [ready]; a gateway that works for this does so at once, so two are enough. */
    fun openQuick(env: Env, account: Account, link: Tunnel, ready: List<Gateway>, home: Place?, cancel: Cancel, socks: LocalSocks = Net.newSocks()): Pair<Tunnel, Gateway>? {
        for (g in ready.take(2)) try {
            val x = Tunnel.openQuick(env, account, link, g, cancel, socks)
            val p = try { x.place() } catch (e: Exception) { x.stop(); throw e }
            if (wrong(p?.country, g, home?.country)) {
                env.log("Quick exit, ${g.country}: moved, but sites see $p")
                x.stop()
                continue
            }
            env.log("Quick exit, ${g.country}: ${x.core.said("Quick exit: ") ?: "works"}, sites see $p")
            return x to g
        } catch (e: Cancelled) {
            throw e
        } catch (e: Exception) {
            env.log("Quick exit, ${g.country}: ${e.message}")
        }
        return null
    }

    /**
     * Opens the second tunnel inside [link] through the first gateway that
     * lets it through; [first]: the country that worked the last time.
     */
    fun open(
        env: Env, account: AwgAccount, link: Tunnel, first: String?, cancel: Cancel, socks: LocalSocks = Net.newSocks(),
        home: String? = null, answers: List<Gateway>? = null
    ): Pair<Tunnel, Gateway> {
        val ready = answers ?: alive(link, order(first, home))
        cancel.check()
        if (answers == null) env.log("WARP inside WARP: gateways that answer: ${ready.joinToString { it.country }.ifEmpty { "none" }}")
        var last: Exception = IllegalStateException("no gateway answers")
        for (g in ready) try {
            val x = Tunnel.openAwg(env, account, way(g), 7_000, cancel, socks, link.socks).first
            val seen = if (home == null) null else x.place()?.country
            if (!wrong(seen, g, home)) return x to g
            x.stop()
            throw IllegalStateException("sites see our own country, $seen")
        } catch (e: Cancelled) {
            throw e
        } catch (e: Exception) {
            env.log("WARP inside WARP, ${g.country}: ${e.message}")
            last = e
        }
        throw last
    }
}
