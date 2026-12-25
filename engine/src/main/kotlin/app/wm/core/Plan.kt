package app.wm.core

/** What the user allows; AUTO = WM decides. */
enum class Protocol { AUTO, H3, H2, AWG }

/** An address the user has set by hand. */
data class Endpoint(val host: String, val port: Int) {
    override fun toString() = (if (host.contains(':')) "[$host]" else host) + ":" + port

    companion object {
        fun parse(text: String): Endpoint? {
            val t = text.trim()
            val host = t.substringBeforeLast(':', "").removePrefix("[").removeSuffix("]")
            val port = t.substringAfterLast(':').toIntOrNull() ?: return null
            // without brackets the end of an IPv6 address looks like a port
            if (host.contains(':') && !t.startsWith("[")) return null
            return if (Net.isIp(host) && port in 1..65535) Endpoint(host, port) else null
        }
    }
}

/**
 * The ways to try under the user's settings. [sni]: own site name, blank =
 * Cloudflare's, null = WM decides. With [fixed] nothing but that address is
 * tried: what is set by hand is changed only by hand.
 */
class Plan(val sni: String?, val protocol: Protocol = Protocol.AUTO, val fixed: Endpoint? = null, val net6: Net6 = Net6.NONE) {
    /** An address of WARP's WireGuard networks speaks nothing but AmneziaWG, and the others don't speak it. */
    private val fixedAwg = fixed?.let { Awg.isAddress(it.host) || protocol == Protocol.AWG }

    val masque: Boolean get() = protocol != Protocol.AWG && fixedAwg != true
    val awg: Boolean get() = if (fixed != null) fixedAwg == true else protocol == Protocol.AUTO || protocol == Protocol.AWG
    val manual: Boolean get() = protocol != Protocol.AUTO || fixed != null

    /** The name in AmneziaWG's mask. */
    val mask: String get() = sni?.ifEmpty { null } ?: Awg.MASK

    private fun allows(w: Way): Boolean = when {
        w.awg -> awg
        !masque -> false
        protocol == Protocol.H3 -> !w.http2
        protocol == Protocol.H2 -> w.http2
        else -> true
    } && (fixed != null || !w.v6 || net6 != Net6.NONE) && (fixed == null || w.host == fixed.host && w.port == fixed.port)

    /** Stages of a scan over MASQUE; the next runs only if nothing in the previous one works. */
    fun stages(): List<List<Way>> {
        if (!masque) return emptyList()
        if (fixed != null) {
            val names = if (sni != null) listOf(sni) else ScanPlan.DEFAULT_SNI + ""
            return listOf(names.flatMap { n -> listOf(false, true).map { Way(it, fixed.host, fixed.port, n) } }.filter { allows(it) })
        }
        return ScanPlan.stages(sni, net6).map { s -> s.filter { allows(it) } }.filter { it.isNotEmpty() }
    }

    /** Remembered ways that the settings still allow. */
    fun keep(remembered: List<Way>): List<Way> = remembered.filter { allows(it) }
        .map { if (sni != null && !it.awg) it.copy(sni = sni) else it }.distinct()

    fun awgTargets(): List<Way> = when {
        !awg -> emptyList()
        fixed != null -> listOf(Way(false, fixed.host, fixed.port, mask, awg = true))
        net6 == Net6.NONE -> Awg.targets(2, mask)
        else -> Awg.targets(2, mask) + Awg.targetsV6(6, mask)
    }

    /** MASQUE attempts in order when good ways are already known. */
    fun steps(remembered: List<Way>): List<Ladder.Step> {
        if (!masque) return emptyList()
        val known = keep(remembered).filter { !it.awg }
        if (fixed != null) return (known + stages().flatten()).distinct().map { Ladder.Step(it, 12_000) }
        val steps = Ladder.steps(known, sni, net6).filter { allows(it.way) }
        // of the usual order only one step is HTTP/2: here both of its addresses
        if (protocol != Protocol.H2) return steps
        return (steps + (ScanPlan.HOSTS_H2 + if (net6 == Net6.NONE) emptyList() else ScanPlan.HOSTS_H2_V6).map { Ladder.Step(Way(true, it, 443, steps.firstOrNull()?.way?.sni ?: sni ?: ScanPlan.DEFAULT_SNI[0]), 7_000) }).distinctBy { it.way }
    }
}
