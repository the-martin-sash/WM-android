package app.wm.core

import java.io.File

/**
 * A second kind of WARP device, for AmneziaWG: a WireGuard key instead of a
 * MASQUE one. The last way when MASQUE is blocked altogether.
 */
class AwgAccount private constructor(private val fields: Map<String, Any?>) {
    private fun str(k: String) = (fields[k] as? String).orEmpty()
    val privateKey get() = str("private_key")
    val peerKey get() = str("peer_public_key")
    val ipv4 get() = str("ipv4")
    val ipv6 get() = str("ipv6")
    val deviceId get() = str("id")
    /** Three bytes, base64: by them Cloudflare tells devices behind one address apart. Empty in accounts made before WM 0.7. */
    val clientId get() = str("client_id")
    /** Empty in accounts made by WM 0.3. */
    val token get() = str("access_token")
    val addresses: List<String> get() = listOfNotNull(ipv4.ifEmpty { null }?.let { "$it/32" }, ipv6.ifEmpty { null }?.let { "$it/128" })

    fun toText(): String = MiniJson.write(fields)

    companion object {
        /** WARP's WireGuard key, the same for every device. */
        const val PEER_KEY = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="

        fun parseOrNull(text: String): AwgAccount? {
            val a = AwgAccount(MiniJson.parseObject(text) ?: return null)
            return a.takeIf { it.privateKey.length == 44 && it.peerKey.length == 44 && it.addresses.isNotEmpty() }
        }

        @Suppress("UNCHECKED_CAST")
        fun fromRegistration(answer: Map<String, Any?>, privateKey: String): AwgAccount {
            val cfg = answer["config"] as? Map<String, Any?> ?: throw IllegalArgumentException("no config in the answer")
            val peer = (cfg["peers"] as? List<Map<String, Any?>>)?.firstOrNull()
            val addrs = (cfg["interface"] as? Map<String, Any?>)?.get("addresses") as? Map<String, Any?>
            return parseOrNull(MiniJson.write(linkedMapOf(
                "private_key" to privateKey, "peer_public_key" to (peer?.get("public_key") as? String ?: PEER_KEY),
                "ipv4" to (addrs?.get("v4") as? String ?: ""), "ipv6" to (addrs?.get("v6") as? String ?: ""),
                "id" to (answer["id"] as? String ?: ""), "client_id" to (cfg["client_id"] as? String ?: ""), "access_token" to (answer["token"] as? String ?: "")
            ))) ?: throw IllegalArgumentException("incomplete answer")
        }
    }
}

object Awg {
    /** The site name in the QUIC packet sent ahead of the handshake; got through on Russian mobile networks. */
    const val MASK = QuicInitial.DEFAULT_SNI
    /** WARP's WireGuard addresses and ports (after vernette/warpscout, MIT). */
    val PREFIXES = listOf(
        "162.159.192", "162.159.193", "162.159.195",
        "188.114.96", "188.114.97", "188.114.98", "188.114.99"
    )
    /** Its IPv6 networks; the last two groups are an IPv4 address of [PREFIXES] (a29f:c0xx = 162.159.192.xx). */
    val PREFIXES_V6 = listOf("2606:4700:d0::a29f:c0", "2606:4700:d1::a29f:c0")
    val PORTS = listOf(2408, 500, 1701, 4500)

    fun isAddress(host: String) = PREFIXES.any { host.startsWith("$it.") } ||
        listOf("2606:4700:d0:", "2606:4700:d1:", "2606:4700:100:").any { host.startsWith(it, ignoreCase = true) }

    fun targetsV6(perPrefix: Int, mask: String, ports: List<Int> = PORTS): List<Way> =
        PREFIXES_V6.flatMap { p -> (listOf(1) + (2..254).shuffled()).take(perPrefix).flatMap { h -> ports.map { Way(false, p + "%02x".format(h), it, mask, awg = true) } } }.shuffled()

    /** [perPrefix] addresses of every network, each on [ports], in a random order. */
    fun targets(perPrefix: Int, mask: String, ports: List<Int> = PORTS): List<Way> =
        PREFIXES.flatMap { p -> (listOf(1) + (2..254).shuffled()).take(perPrefix).flatMap { h -> ports.map { Way(false, "$p.$h", it, mask, awg = true) } } }.shuffled()

    /**
     * Junk before the handshake and a genuine QUIC Initial with the name of
     * [mask]. Only our side sends them, so WARP needs to know nothing of it.
     */
    fun disguise(mask: String): Map<String, String> = linkedMapOf(
        "jc" to "9", "jmin" to "248", "jmax" to "489",
        "i1" to QuicInitial.signature(mask.takeIf { QuicInitial.isValidSni(it) } ?: MASK)
    )

    fun runConfig(a: AwgAccount, way: Way, socks: LocalSocks, handshakeMs: Long, link: LocalSocks? = null): String = MiniJson.write(linkedMapOf(
        "private_key" to a.privateKey, 
        // IPv6 needs packets of 1280 bytes, there is no room for them inside another tunnel
        "addresses" to if (link == null) a.addresses else a.addresses.filter { ':' !in it }, "dns" to Account.DNS,
        // Inside another tunnel there is nobody to hide from, and the packets have to fit into its 1280 bytes
        "mtu" to if (link == null) 1280 else innerMtu, "awg" to if (link == null) disguise(way.sni) else emptyMap(),
        "client_id" to if (link == null) "" else a.clientId,
        "upstream" to link?.let { linkedMapOf("address" to "${it.host}:${it.port}", "username" to it.username, "password" to it.password) },
        "peer" to linkedMapOf("public_key" to a.peerKey, "endpoint" to way.endpoint, "keepalive" to "25"),
        "socks" to linkedMapOf("listen" to "${socks.host}:${socks.port}", "username" to socks.username, "password" to socks.password),
        "log_level" to "error", "handshake_timeout_ms" to handshakeMs
    ))

    @Volatile var innerMtu = 1200

    /** A WireGuard key pair, private and public, made by the helper. */
    fun newKeys(env: Env): Pair<String, String> {
        val p = ProcessBuilder(File(env.binDir, Core.AWG).absolutePath, "genkey").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val m = MiniJson.parseObject(out.trim()) ?: throw IllegalStateException("no key: ${out.take(80)}")
        return (m["private_key"] as String) to (m["public_key"] as String)
    }

    /**
     * A real handshake with each of [targets] (all with one mask), many at a
     * time: WireGuard does not mind that. Returns what answered, quickest first.
     */
    fun scan(
        env: Env, a: AwgAccount, targets: List<Way>, cancel: Cancel, stop: () -> Boolean = { false },
        onResult: (Way, Long?) -> Unit = { _, _ -> }
    ): List<Scanner.Found> {
        if (targets.isEmpty()) return emptyList()
        env.workDir.mkdirs()
        val file = env.secretFile(MiniJson.write(linkedMapOf(
            "private_key" to a.privateKey, "peer_public_key" to a.peerKey, "addresses" to a.addresses,
            "awg" to disguise(targets[0].sni), "targets" to targets.map { it.endpoint }, "jobs" to 16, "timeout_ms" to 2_500
        )))
        val found = ArrayList<Scanner.Found>()
        val byName = targets.associateBy { it.endpoint }
        try {
            val p = ProcessBuilder(File(env.binDir, Core.AWG).absolutePath, "scan", "-c", file.absolutePath)
                .directory(env.workDir).redirectErrorStream(true).start()
            try {
                cancel.guard({ p.destroy() }) {
                    p.inputStream.bufferedReader().use { r ->
                        while (!stop()) {
                            val line = try { r.readLine() } catch (_: java.io.IOException) { null } ?: break
                            if (line.startsWith("ERROR")) throw IllegalStateException(line.take(200))
                            val m = MiniJson.parseObject(line) ?: continue
                            if (m["done"] == true) break
                            val way = byName[m["endpoint"]] ?: continue
                            val ms = if (m["ok"] == true) (m["rtt_ms"] as? Number)?.toLong() ?: 0L else null
                            if (ms != null) found += Scanner.Found(way, ms)
                            onResult(way, ms)
                        }
                    }
                }
            } finally {
                p.destroy()
            }
        } finally {
            file.delete()
        }
        cancel.check()
        return found.sortedBy { it.latencyMs }
    }
}
