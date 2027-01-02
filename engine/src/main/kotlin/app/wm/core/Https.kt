package app.wm.core

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** How the TCP connection under TLS is made. */
fun interface Dialer {
    fun dial(host: String, port: Int, timeoutMs: Int): Socket
}

object Dialers {
    /** Straight to a known address, without DNS. */
    fun direct(ip: String) = Dialer { _, port, t -> connect(ip, port, t) }

    /** Straight to an address with the ClientHello cut in two, see [HelloSplit]. */
    fun split(ip: String, mode: HelloSplit.Mode) = Dialer { host, port, t -> HelloSplit.connect(ip, host, port, t, mode) }

    /** Through a SOCKS5 server, e.g. WM's own tunnel; names are resolved at its far end. */
    fun socks(s: LocalSocks) = Dialer { host, port, t ->
        val socket = Socks5Socket(s.host, s.port, s.username, s.password)
        try {
            socket.connect(InetSocketAddress.createUnresolved(host, port), t)
        } catch (e: Exception) {
            socket.close()
            throw e
        }
        socket
    }

    /** Through an HTTP proxy with a login (CONNECT). */
    fun httpProxy(p: LocalSocks) = Dialer { host, port, t ->
        val s = connect(p.host, p.port, t)
        try {
            s.soTimeout = t
            val login = Net.base64("${p.username}:${p.password}".toByteArray())
            s.getOutputStream().write(
                "CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\nProxy-Authorization: Basic $login\r\n\r\n".toByteArray()
            )
            val status = Http.readLine(s.getInputStream())
            while (Http.readLine(s.getInputStream()).isNotEmpty()) Unit
            if (status.split(' ').getOrNull(1) != "200") throw IOException("proxy: ${status.take(60)}")
        } catch (e: Exception) {
            s.close()
            throw e
        }
        s
    }

    internal fun connect(ip: String, port: Int, timeoutMs: Int): Socket {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(InetAddress.getByName(ip), port), timeoutMs)
        } catch (e: Exception) {
            s.close()
            throw e
        }
        return s
    }
}

/**
 * A small HTTPS client: one request per connection, certificate and host name
 * always checked. Its own because the TCP side has to be replaceable.
 */
object Http {
    class Response(val code: Int, val body: ByteArray) {
        val text: String get() = String(body, Charsets.UTF_8)
    }

    fun request(
        method: String, host: String, path: String, dialer: Dialer,
        headers: Map<String, String> = emptyMap(), body: String? = null,
        timeoutMs: Int = 8_000, maxBytes: Int = 1 shl 20
    ): Response = open(host, dialer, timeoutMs) { out, inp ->
        val payload = body?.toByteArray(Charsets.UTF_8)
        val h = StringBuilder("$method $path HTTP/1.1\r\nHost: $host\r\n")
        if ("User-Agent" !in headers) h.append("User-Agent: Mozilla/5.0\r\n")
        headers.forEach { (k, v) -> h.append("$k: $v\r\n") }
        if (payload != null) h.append("Content-Length: ${payload.size}\r\n")
        h.append("Connection: close\r\n\r\n")
        out.write(h.toString().toByteArray(Charsets.ISO_8859_1) + (payload ?: ByteArray(0)))
        out.flush()
        val a = readHead(inp)
        Response(a.code, readAll(a.stream, maxBytes))
    }

    /** An answer being read. [total]: size of the whole file, -1 = not said. */
    class Answer(val code: Int, val stream: InputStream, val total: Long, val location: String?)

    /** A file of a GitHub release, from byte [from] on; GitHub sends on to its storage, and nowhere else is followed. */
    fun <T> fetch(url: String, dialer: Dialer, from: Long = 0, timeoutMs: Int = 15_000, block: (Answer) -> T): T {
        var next = java.net.URI(url)
        repeat(5) {
            val host = next.host.orEmpty().lowercase()
            if (next.scheme != "https" || next.port !in listOf(-1, 443) || host != "github.com" && !host.endsWith(".githubusercontent.com")) throw IOException("sent to a strange address")
            var done: Pair<T, Unit>? = null
            open(host, dialer, timeoutMs) { out, inp ->
                val path = next.rawPath + (next.rawQuery?.let { "?$it" } ?: "")
                val range = if (from > 0) "Range: bytes=$from-\r\n" else ""
                out.write("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\n${range}Connection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
                val a = readHead(inp)
                if (a.code in listOf(301, 302, 303, 307, 308)) next = next.resolve(a.location ?: throw IOException("HTTP ${a.code} without an address"))
                else done = block(a) to Unit
            }
            done?.let { return it.first }
        }
        throw IOException("too many redirects")
    }

    /** Does a file of [bytes] stop on its way or take longer than [maxMs]? A site that refuses to give it says nothing about the road. */
    fun stalls(host: String, path: String, dialer: Dialer, bytes: Int, maxMs: Long): Boolean {
        val start = System.nanoTime()
        var begun = false
        return try {
            open(host, dialer, 5_000) { out, inp ->
                out.write("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val a = readHead(inp)
                if (a.code != 200) return@open false
                begun = true
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (total < bytes && System.nanoTime() - start < maxMs * 1_000_000) {
                    val n = a.stream.read(buf)
                    if (n < 0) break
                    total += n
                }
                total < bytes
            }
        } catch (_: Exception) {
            // silence, whatever it is called here; a quick no (an old phone does not know the certificate, say) is the site's
            begun || System.nanoTime() - start > 4_500_000_000
        }
    }

    /** Download up to [maxMs]; bytes per second, 0 when it failed. */
    fun speed(host: String, path: String, dialer: Dialer, maxMs: Long, openMs: Int = 5_000): Long = try {
        open(host, dialer, openMs) { out, inp ->
            out.write("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val a = readHead(inp)
            if (a.code != 200) return@open 0L
            val stream = a.stream
            val start = System.nanoTime()
            val buf = ByteArray(32 * 1024)
            var total = 0L
            while (System.nanoTime() - start < maxMs * 1_000_000) {
                val n = try { stream.read(buf) } catch (_: IOException) { -1 }
                if (n < 0) break
                total += n
            }
            total * 1_000_000_000L / (System.nanoTime() - start).coerceAtLeast(1)
        }
    } catch (_: Exception) {
        0L
    }

    private fun <T> open(host: String, dialer: Dialer, timeoutMs: Int, block: (OutputStream, InputStream) -> T): T {
        val raw = dialer.dial(host, 443, timeoutMs)
        try {
            raw.soTimeout = timeoutMs
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 443, true) as SSLSocket
            tls.use {
                val p = it.sslParameters
                p.serverNames = listOf(SNIHostName(host))
                p.endpointIdentificationAlgorithm = "HTTPS"
                it.sslParameters = p
                it.soTimeout = timeoutMs
                it.startHandshake()
                // Checked a second time: some old Android versions ignore the
                // endpoint identification setting
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, it.session) && !namesMatch(host, it))
                    throw IOException("certificate is not for $host")
                return block(it.outputStream, it.inputStream)
            }
        } finally {
            try { raw.close() } catch (_: Exception) {}
        }
    }

    /** The desktop JVM's default verifier always says no; its own check has been done in the handshake. */
    private fun namesMatch(host: String, s: SSLSocket): Boolean {
        val cert = s.session.peerCertificates.firstOrNull() as? java.security.cert.X509Certificate ?: return false
        val names = cert.subjectAlternativeNames.orEmpty().filter { it[0] == 2 }.map { it[1].toString().lowercase() }
        return names.any { it == host || (it.startsWith("*.") && host.substringAfter('.') == it.drop(2)) }
    }

    private fun readHead(inp: InputStream): Answer {
        val status = readLine(inp)
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("bad answer: ${status.take(40)}")
        var length = -1L
        var total = -1L
        var location: String? = null
        var chunked = false
        while (true) {
            val l = readLine(inp)
            if (l.isEmpty()) break
            val v = l.substringAfter(':').trim()
            when (l.substringBefore(':').lowercase()) {
                "content-length" -> length = v.toLongOrNull() ?: -1
                "content-range" -> total = v.substringAfter('/', "").toLongOrNull() ?: -1
                "location" -> location = v
                "transfer-encoding" -> chunked = v.contains("chunked", true)
            }
        }
        val stream = when {
            code == 204 || code == 304 -> Limited(inp, 0)
            chunked -> Chunked(inp)
            length >= 0 -> Limited(inp, length)
            else -> inp
        }
        return Answer(code, stream, if (code == 206) total else length, location)
    }

    private fun readAll(inp: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < max) {
            val n = inp.read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    internal fun readLine(inp: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read()
            if (c < 0) throw EOFException("connection closed")
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 16_384) throw IOException("line too long")
        }
        return sb.toString()
    }

    private class Limited(val inp: InputStream, var left: Long) : InputStream() {
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = inp.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw EOFException("connection closed early")
            left -= n
            return n
        }
    }

    internal class Chunked(val inp: InputStream) : InputStream() {
        private var left = 0L
        private var done = false
        private var first = true
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (done) return -1
            if (left == 0L) {
                if (!first) readLine(inp)
                first = false
                left = readLine(inp).substringBefore(';').trim().toLongOrNull(16) ?: throw IOException("bad chunk")
                if (left == 0L) { done = true; return -1 }
            }
            val n = inp.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw EOFException("connection closed early")
            left -= n
            return n
        }
    }
}

/**
 * Sends the TLS ClientHello in two parts cut in the middle of the site name
 * (the idea of ByeDPI), so a filter that reads single packets does not see it.
 * Works through a one-connection relay on 127.0.0.1: Android's TLS writes to
 * the socket's descriptor directly and would bypass a wrapped stream.
 */
object HelloSplit {
    enum class Mode {
        /** Two TLS records, each in a TCP segment of its own. */
        RECORDS,
        /** One TLS record cut into two TCP segments. */
        SEGMENTS
    }

    fun connect(ip: String, host: String, port: Int, timeoutMs: Int, mode: Mode): Socket {
        val remote = Dialers.connect(ip, port, timeoutMs)
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val client = Socket()
        try {
            listener.soTimeout = 2_000
            client.connect(listener.localSocketAddress, 2_000)
            val local = listener.accept()
            if (local.port != client.localPort) {
                local.close()
                throw IOException("another program took the relay")
            }
            pump("hello-up", local, remote) { out, inp -> firstRecord(inp)?.let { writeParts(out, cut(it, host, mode)) } }
            pump("hello-down", remote, local) { _, _ -> }
            return client
        } catch (e: Exception) {
            remote.close()
            client.close()
            throw e
        } finally {
            listener.close()
        }
    }

    private fun pump(name: String, from: Socket, to: Socket, first: (OutputStream, InputStream) -> Unit) {
        Thread({
            try {
                val inp = from.getInputStream()
                val out = to.getOutputStream()
                first(out, inp)
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            } catch (_: Exception) {
            } finally {
                try { from.close() } catch (_: Exception) {}
                try { to.close() } catch (_: Exception) {}
            }
        }, name).apply { isDaemon = true }.start()
    }

    private fun writeParts(out: OutputStream, parts: List<ByteArray>) {
        for ((i, p) in parts.withIndex()) {
            if (i > 0) Thread.sleep(60)
            out.write(p)
            out.flush()
        }
    }

    /** The first TLS record: header (5 bytes) and body; what was read if it isn't one. */
    private fun firstRecord(inp: InputStream): ByteArray? {
        val head = readUpTo(inp, 5)
        if (head.isEmpty()) return null
        if (head.size < 5 || head[0].toInt() != 0x16) return head
        val len = ((head[3].toInt() and 0xff) shl 8) or (head[4].toInt() and 0xff)
        return head + readUpTo(inp, len)
    }

    private fun readUpTo(inp: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = inp.read(b, off, n - off)
            if (r < 0) break
            off += r
        }
        return b.copyOf(off)
    }

    internal fun cut(record: ByteArray, host: String, mode: Mode): List<ByteArray> {
        if (record.size < 60 || record[0].toInt() != 0x16) return listOf(record)
        val name = host.toByteArray(Charsets.US_ASCII)
        val at = (5..record.size - name.size).firstOrNull { i -> name.indices.all { record[i + it] == name[it] } }
        // in the middle of the name, or of the record if there is no name
        val pos = if (at != null) at + name.size / 2 else record.size / 2
        val a = record.copyOfRange(0, pos)
        val b = record.copyOfRange(pos, record.size)
        if (mode == Mode.SEGMENTS) return listOf(a, b)
        fun rec(body: ByteArray) =
            byteArrayOf(0x16, record[1], record[2], (body.size shr 8).toByte(), body.size.toByte()) + body
        return listOf(rec(a.copyOfRange(5, a.size)), rec(b))
    }
}

/** Addresses of a name over DNS-over-HTTPS, then from the phone's own DNS. */
object Doh {
    private val SERVERS = listOf("1.1.1.1" to "cloudflare-dns.com", "8.8.8.8" to "dns.google")
    private val SERVERS_V6 = listOf("2606:4700:4700::1111" to "cloudflare-dns.com", "2001:4860:4860::8888" to "dns.google")

    /** IPv4 addresses, or IPv6 ones if there are none; with [v6First] both, IPv6 ahead. */
    fun resolve(name: String, v6First: Boolean = false): List<String> {
        for ((ip, host) in if (v6First) SERVERS_V6 + SERVERS else SERVERS + SERVERS_V6) {
            try {
                val found = if (v6First) ask(ip, host, name, 28) + ask(ip, host, name, 1) else ask(ip, host, name, 1).ifEmpty { ask(ip, host, name, 28) }
                if (found.isNotEmpty()) return found
            } catch (_: Exception) {
            }
        }
        return try {
            InetAddress.getAllByName(name).mapNotNull { it.hostAddress?.substringBefore('%') }.sortedBy { (':' in it) != v6First }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /** IPv4 addresses of a name, asked through a tunnel. */
    fun over(dialer: Dialer, name: String): List<String> {
        for ((_, host) in SERVERS) try { ask(dialer, host, name, 1).let { if (it.isNotEmpty()) return it } } catch (_: Exception) {}
        return emptyList()
    }

    private fun ask(ip: String, host: String, name: String, type: Int) = ask(Dialers.direct(ip), host, name, type)

    @Suppress("UNCHECKED_CAST")
    private fun ask(dialer: Dialer, host: String, name: String, type: Int): List<String> {
        val path = if (host == "dns.google") "/resolve" else "/dns-query"
        val r = Http.request("GET", host, "$path?name=$name&type=$type", dialer, mapOf("Accept" to "application/dns-json"), timeoutMs = 4_000)
        val answers = MiniJson.parseObject(r.text)?.get("Answer") as? List<Map<String, Any?>> ?: return emptyList()
        return answers.filter { (it["type"] as? Number)?.toInt() == type }.mapNotNull { it["data"] as? String }.filter { Net.isIp(it) }
    }
}
