package app.wm.core

import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Builds a genuine QUIC v1 Initial packet (RFC 9000/9001) carrying a
 * TLS 1.3 ClientHello for [sni], for use as an AmneziaWG "I1" signature packet.
 *
 * DPI can decrypt any QUIC Initial (its keys come from the public connection
 * id), so the packet must be real: a fake or random one is easy to tell
 * apart. The ClientHello mirrors a browser capture that passes Russian TSPU
 * (same extensions and order, transport parameters, ALPN h3); the client
 * random, key share and connection id are fresh for every profile.
 *
 * Pure JVM crypto (javax.crypto), available on Android and desktop.
 */
object QuicInitial {
    const val DEFAULT_SNI = "apteka.ru"
    private const val PACKET_SIZE = 1250
    private val INITIAL_SALT = hex("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")

    // Transport parameters from the capture (no per-connection values: the
    // initial_source_connection_id is empty, like the packet's SCID).
    private val TRANSPORT_PARAMS = hex(
        "0f0008024064090240670604806000007128045256434d80ff73db0c000000013eaeff3b00000001" +
            "050480600000f286cfcbf39566960d104eb39a4b351854224e8613b801048000753004048" +
            "0f00000070480600000800047520400000001030245c0200480010000"
    )

    /** Hostname usable as SNI: letters, digits, dots and dashes. */
    fun isValidSni(host: String): Boolean {
        val h = host.trim()
        return h.length in 3..253 && h.contains('.') &&
            h.split('.').all { l -> l.isNotEmpty() && l.length <= 63 && l.all { it.isLetterOrDigit() || it == '-' } } &&
            h.all { it.code < 128 }
    }

    /** I1 value: "<b 0x…>". */
    fun signature(sni: String = DEFAULT_SNI, random: SecureRandom = SecureRandom()): String =
        "<b 0x" + toHex(build(sni, random)) + ">"

    fun build(sni: String = DEFAULT_SNI, random: SecureRandom = SecureRandom()): ByteArray =
        buildConnection(sni, 1, random)[0]

    /**
     * [count] Initial packets of one connection (same connection id and
     * ClientHello, packet numbers 1..count), like a browser retransmitting
     * its Initial; each copy reshuffles the CRYPTO pieces.
     */
    fun buildConnection(sni: String = DEFAULT_SNI, count: Int, random: SecureRandom = SecureRandom()): List<ByteArray> {
        require(isValidSni(sni)) { "Bad SNI" }
        require(count in 1..5)
        val clientHello = clientHello(sni.trim().lowercase(), random)
        val dcid = ByteArray(8).also { random.nextBytes(it) }
        return (1..count).map { packet(clientHello, dcid, it, random) }
    }

    private fun packet(clientHello: ByteArray, dcid: ByteArray, packetNumber: Int, random: SecureRandom): ByteArray {
        val pnLen = 1
        val headerLen = 1 + 4 + 1 + dcid.size + 1 + 1 + 2 // first, version, dcid, scid, token, length
        val payloadLen = PACKET_SIZE - headerLen - pnLen - 16 // plaintext size

        // Frames: CRYPTO pieces in shuffled order with PINGs, then PADDING,
        // like browsers do since "chaos protection".
        val plain = ByteArrayOutputStream()
        val cuts = listOf(0, 1 + random.nextInt(clientHello.size / 3), clientHello.size / 2 + random.nextInt(clientHello.size / 3), clientHello.size)
            .distinct().sorted()
        val pieces = cuts.zipWithNext().shuffled(random)
        for ((from, to) in pieces) {
            plain.write(0x06) // CRYPTO
            writeVarint(plain, from.toLong())
            writeVarint(plain, (to - from).toLong())
            plain.write(clientHello, from, to - from)
            if (random.nextBoolean()) plain.write(0x01) // PING
        }
        require(plain.size() <= payloadLen) { "ClientHello too large" }
        while (plain.size() < payloadLen) plain.write(0x00) // PADDING
        val payload = plain.toByteArray()

        val header = ByteArrayOutputStream()
        header.write(0xc0 or (pnLen - 1)) // long header, Initial
        header.write(byteArrayOf(0, 0, 0, 1)) // QUIC v1
        header.write(dcid.size)
        header.write(dcid)
        header.write(0) // SCID length
        writeVarint(header, 0) // token length
        val length = pnLen + payload.size + 16
        header.write(0x40 or (length shr 8)) // 2-byte varint
        header.write(length and 0xff)
        val pnOffset = header.size()
        header.write(packetNumber)
        val aad = header.toByteArray()
        check(aad.size == headerLen + pnLen)

        // Keys (RFC 9001 §5.2)
        val initialSecret = hmac(INITIAL_SALT, dcid)
        val clientSecret = expandLabel(initialSecret, "client in", 32)
        val key = expandLabel(clientSecret, "quic key", 16)
        val iv = expandLabel(clientSecret, "quic iv", 12)
        val hp = expandLabel(clientSecret, "quic hp", 16)

        val nonce = iv.copyOf()
        nonce[11] = (nonce[11].toInt() xor packetNumber).toByte()
        val gcm = Cipher.getInstance("AES/GCM/NoPadding")
        gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        gcm.updateAAD(aad)
        val ciphertext = gcm.doFinal(payload)

        val packet = aad + ciphertext
        check(packet.size == PACKET_SIZE)

        // Header protection (RFC 9001 §5.4)
        val sample = packet.copyOfRange(pnOffset + 4, pnOffset + 20)
        val ecb = Cipher.getInstance("AES/ECB/NoPadding")
        ecb.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hp, "AES"))
        val mask = ecb.doFinal(sample)
        packet[0] = (packet[0].toInt() xor (mask[0].toInt() and 0x0f)).toByte()
        for (i in 0 until pnLen) {
            packet[pnOffset + i] = (packet[pnOffset + i].toInt() xor mask[1 + i].toInt()).toByte()
        }
        return packet
    }

    private fun clientHello(sni: String, random: SecureRandom): ByteArray {
        val ext = ByteArrayOutputStream()
        fun extension(type: Int, body: ByteArray) {
            ext.write(type shr 8); ext.write(type and 0xff)
            ext.write(body.size shr 8); ext.write(body.size and 0xff)
            ext.write(body)
        }
        extension(0x000a, hex("0006001d00170018")) // supported_groups: x25519, P-256, P-384
        extension(0x000d, hex("0012040308040401050308050501080606010201")) // signature_algorithms
        val name = sni.toByteArray(Charsets.US_ASCII)
        extension(0x0000, u16(name.size + 3) + byteArrayOf(0) + u16(name.size) + name) // server_name
        val share = ByteArray(32).also { random.nextBytes(it) }
        extension(0x0033, u16(36) + hex("001d0020") + share) // key_share x25519
        extension(0x0039, TRANSPORT_PARAMS) // quic_transport_parameters
        extension(0x4469, hex("0003026833")) // application_settings: h3
        extension(0x002d, hex("0101")) // psk_key_exchange_modes: psk_dhe_ke
        extension(0x0010, hex("0003026833")) // ALPN: h3
        extension(0x001b, hex("020002")) // compress_certificate: brotli
        extension(0x002b, hex("020304")) // supported_versions: TLS 1.3

        val body = ByteArrayOutputStream()
        body.write(byteArrayOf(0x03, 0x03)) // legacy_version
        body.write(ByteArray(32).also { random.nextBytes(it) }) // random
        body.write(0) // legacy_session_id (empty in QUIC)
        body.write(hex("0006130113021303")) // cipher suites
        body.write(byteArrayOf(1, 0)) // compression: null
        val e = ext.toByteArray()
        body.write(u16(e.size))
        body.write(e)
        val b = body.toByteArray()
        return byteArrayOf(0x01, (b.size shr 16).toByte(), (b.size shr 8).toByte(), b.size.toByte()) + b
    }

    // ── helpers ────────────────────────────────────────────────────────────

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun expandLabel(secret: ByteArray, label: String, length: Int): ByteArray {
        val full = ("tls13 $label").toByteArray(Charsets.US_ASCII)
        val info = u16(length) + byteArrayOf(full.size.toByte()) + full + byteArrayOf(0)
        val out = ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < length) {
            t = hmac(secret, t + info + byteArrayOf(i.toByte()))
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun writeVarint(out: ByteArrayOutputStream, v: Long) {
        when {
            v < 64 -> out.write(v.toInt())
            v < 16384 -> { out.write(0x40 or (v shr 8).toInt()); out.write((v and 0xff).toInt()) }
            else -> {
                out.write(0x80 or (v shr 24).toInt()); out.write(((v shr 16) and 0xff).toInt())
                out.write(((v shr 8) and 0xff).toInt()); out.write((v and 0xff).toInt())
            }
        }
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), (v and 0xff).toByte())

    internal fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    internal fun toHex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append("0123456789abcdef"[(x.toInt() shr 4) and 15]).append("0123456789abcdef"[x.toInt() and 15])
        return sb.toString()
    }
}
