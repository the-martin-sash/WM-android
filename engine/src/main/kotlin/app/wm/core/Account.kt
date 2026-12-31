package app.wm.core

import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * A WARP device with a MASQUE key. The text is usque's own config.json
 * (github.com/Diniboy1123/usque, MIT), so accounts can be exchanged with usque
 * and Trames as files.
 */
class Account private constructor(private val fields: Map<String, Any?>) {
    val ipv4: String get() = str("ipv4")
    val ipv6: String get() = str("ipv6")
    val deviceId: String get() = str("id")
    val token: String get() = str("access_token")
    /** The key of the WARP account behind the device, as Cloudflare gave it at registration. */
    val license: String get() = str("license")

    fun toText(): String = MiniJson.write(fields, "  ")

    /** usque's config for [way]: the same keys, another Cloudflare address. */
    fun configFor(way: Way): String {
        val m = LinkedHashMap(fields)
        val v6 = way.host.contains(':')
        m[(if (way.http2) "endpoint_h2_" else "endpoint_") + (if (v6) "v6" else "v4")] = way.host
        return MiniJson.write(m)
    }

    /** usque arguments for a SOCKS5 server on [socks] through [way]. */
    fun args(configPath: String, way: Way, socks: LocalSocks, noIpv6: Boolean = false): List<String> {
        val a = arrayListOf(
            "socks", "-c", configPath, "-b", socks.host, "-p", socks.port.toString(),
            "-u", socks.username, "-w", socks.password,
            // Connect at once and keep the tunnel up; by default usque waits
            // for the first packet and drops it while connecting
            "--always-reconnect", "-P", way.port.toString()
        )
        if (way.sni.isNotEmpty()) a += listOf("-s", way.sni)
        if (way.http2) a += "--http2"
        if (way.host.contains(':')) a += "-6"
        if (ipv6.isEmpty() || noIpv6) a += "-S"
        if (ipv4.isEmpty()) a += "-F"
        for (d in DNS) a += listOf("-d", d)
        return a
    }

    private fun str(k: String) = (fields[k] as? String)?.trim().orEmpty()

    companion object {
        /** Resolvers used inside the tunnel. */
        val DNS = listOf("1.1.1.1", "1.0.0.1")
        val DNS_V6 = listOf("2606:4700:4700::1111", "2606:4700:4700::1001")

        fun parse(text: String): Account {
            val m = MiniJson.parseObject(text.trim()) ?: throw IllegalArgumentException("not JSON")
            val a = Account(m)
            require(a.str("private_key").isNotEmpty() && a.str("endpoint_pub_key").contains("PUBLIC KEY")) { "no keys" }
            require(a.ipv4.isNotEmpty() || a.ipv6.isNotEmpty()) { "no addresses" }
            return a
        }

        fun parseOrNull(text: String): Account? = try { parse(text) } catch (_: Exception) { null }

        class DeviceKey(val sec1Base64: String, val publicKeyBase64: String)

        /** A P-256 device key: SEC1 private key for usque, X.509 public key for Cloudflare. */
        fun newDeviceKey(random: SecureRandom = SecureRandom()): DeviceKey {
            val g = KeyPairGenerator.getInstance("EC")
            g.initialize(ECGenParameterSpec("secp256r1"), random)
            val kp = g.generateKeyPair()
            val pub = kp.public as ECPublicKey
            val priv = kp.private as ECPrivateKey
            return DeviceKey(Net.base64(sec1(priv, pub)), Net.base64(pub.encoded))
        }

        /** Body of the PATCH that switches a registered device to MASQUE. */
        fun enrollBody(publicKeyBase64: String): String =
            MiniJson.write(linkedMapOf("key" to publicKeyBase64, "key_type" to "secp256r1", "tunnel_type" to "masque"))

        /** The account from Cloudflare's answer to that PATCH. */
        @Suppress("UNCHECKED_CAST")
        fun fromEnrollAnswer(answer: String, key: DeviceKey, token: String, license: String = ""): Account {
            val root = MiniJson.parseObject(answer) ?: throw IllegalArgumentException("unexpected answer")
            val cfg = root["config"] as? Map<String, Any?> ?: throw IllegalArgumentException("no config in the answer")
            val peer = (cfg["peers"] as? List<Map<String, Any?>>)?.firstOrNull() ?: throw IllegalArgumentException("no peer in the answer")
            val ep = peer["endpoint"] as? Map<String, Any?>
            val pubPem = peer["public_key"] as? String ?: ""
            require(pubPem.contains("BEGIN PUBLIC KEY")) { "MASQUE is not enabled for the device" }
            val addrs = (cfg["interface"] as? Map<String, Any?>)?.get("addresses") as? Map<String, Any?>
            return parse(MiniJson.write(linkedMapOf<String, Any?>(
                "private_key" to key.sec1Base64,
                "endpoint_v4" to hostOnly(ep?.get("v4") as? String).ifEmpty { ScanPlan.HOSTS[0] },
                "endpoint_v6" to hostOnly(ep?.get("v6") as? String),
                "endpoint_h2_v4" to "162.159.198.2",
                "endpoint_h2_v6" to "",
                "endpoint_pub_key" to pubPem,
                "id" to (root["id"] as? String ?: ""),
                "access_token" to token,
                "license" to license,
                "ipv4" to (addrs?.get("v4") as? String ?: ""),
                "ipv6" to (addrs?.get("v6") as? String ?: "")
            )))
        }

        /** "162.159.198.1:0" / "[2606:4700:103::1]:0" -> address. */
        internal fun hostOnly(v: String?): String {
            val s = v?.trim().orEmpty()
            if (s.startsWith("[")) return s.substringAfter('[').substringBefore(']')
            return if (s.count { it == ':' } == 1) s.substringBefore(':') else s
        }

        // SEC1 ECPrivateKey (RFC 5915) with the curve and public key, like
        // Go's x509.MarshalECPrivateKey.
        private fun sec1(priv: ECPrivateKey, pub: ECPublicKey): ByteArray {
            val d = fixed(priv.s, 32)
            val point = byteArrayOf(4) + fixed(pub.w.affineX, 32) + fixed(pub.w.affineY, 32)
            val oidP256 = byteArrayOf(0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07)
            val body = der(0x02, byteArrayOf(1)) +
                der(0x04, d) +
                der(0xa0, oidP256) +
                der(0xa1, der(0x03, byteArrayOf(0) + point))
            return der(0x30, body)
        }

        private fun fixed(v: BigInteger, len: Int): ByteArray {
            val b = v.toByteArray()
            return when {
                b.size == len -> b
                b.size > len -> b.copyOfRange(b.size - len, b.size)
                else -> ByteArray(len - b.size) + b
            }
        }

        private fun der(tag: Int, content: ByteArray): ByteArray {
            val len = content.size
            val l = when {
                len < 128 -> byteArrayOf(len.toByte())
                len < 256 -> byteArrayOf(0x81.toByte(), len.toByte())
                else -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), len.toByte())
            }
            return byteArrayOf(tag.toByte()) + l + content
        }
    }
}
