package app.wm.core

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import javax.net.SocketFactory

/**
 * A socket that connects through a SOCKS5 proxy (RFC 1928, with
 * RFC 1929 login). Names are sent to the proxy, never resolved locally, so a
 * blocked or spoofed DNS on the phone's network does not matter.
 *
 * With [factory] and [placeholder] addresses an HTTP client (OkHttp) can run whole
 * requests through e.g. WM' own tunnel.
 */
class Socks5Socket(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val username: String?,
    private val password: String?
) : Socket() {

    override fun connect(endpoint: SocketAddress, timeout: Int) {
        val target = endpoint as? InetSocketAddress ?: throw IOException("Unsupported address $endpoint")
        super.connect(InetSocketAddress(proxyHost, proxyPort), timeout)
        val old = soTimeout
        soTimeout = if (timeout > 0) timeout else 15_000
        try {
            handshake(target)
        } catch (e: Exception) {
            close()
            throw if (e is IOException) e else IOException(e.message, e)
        } finally {
            if (!isClosed) soTimeout = old
        }
    }

    override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)

    private fun handshake(target: InetSocketAddress) {
        val out = getOutputStream()
        val inp = getInputStream()
        val auth = !username.isNullOrEmpty() && password != null
        out.write(if (auth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
        out.flush()
        val method = readN(inp, 2)
        if (method[0].toInt() != 5) throw IOException("Not a SOCKS5 proxy")
        when (method[1].toInt() and 0xff) {
            0 -> {}
            2 -> {
                if (!auth) throw IOException("Proxy wants a login")
                val u = username!!.toByteArray()
                val p = password!!.toByteArray()
                out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
                out.flush()
                val r = readN(inp, 2)
                if (r[1].toInt() != 0) throw IOException("Proxy login rejected")
            }
            else -> throw IOException("Proxy accepts no usable login method")
        }
        val req = java.io.ByteArrayOutputStream()
        req.write(byteArrayOf(5, 1, 0))
        val name = target.hostString
        val literal = target.address?.takeIf { !it.isAnyLocalAddress && Net.isIp(name) }
        when {
            literal != null && literal.address.size == 4 -> { req.write(1); req.write(literal.address) }
            literal != null -> { req.write(4); req.write(literal.address) }
            else -> {
                val n = name.toByteArray(Charsets.US_ASCII)
                if (n.size > 255) throw IOException("Name too long")
                req.write(3); req.write(n.size); req.write(n)
            }
        }
        req.write(target.port shr 8); req.write(target.port and 0xff)
        out.write(req.toByteArray())
        out.flush()
        val head = readN(inp, 4)
        if (head[1].toInt() != 0) throw IOException("Proxy could not connect (code ${head[1].toInt() and 0xff})")
        when (head[3].toInt()) {
            1 -> readN(inp, 4 + 2)
            4 -> readN(inp, 16 + 2)
            3 -> readN(inp, (inp.read() and 0xff) + 2)
            else -> throw IOException("Bad proxy reply")
        }
    }

    private fun readN(inp: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = inp.read(b, off, n - off)
            if (r < 0) throw IOException("Proxy closed the connection")
            off += r
        }
        return b
    }

    companion object {
        fun factory(host: String, port: Int, user: String?, pass: String?): SocketFactory = object : SocketFactory() {
            override fun createSocket(): Socket = Socks5Socket(host, port, user, pass)
            override fun createSocket(h: String, p: Int): Socket = createSocket().also { it.connect(InetSocketAddress(h, p)) }
            override fun createSocket(h: String, p: Int, la: InetAddress?, lp: Int): Socket = createSocket(h, p)
            override fun createSocket(a: InetAddress, p: Int): Socket = createSocket().also { it.connect(InetSocketAddress(a, p)) }
            override fun createSocket(a: InetAddress, p: Int, la: InetAddress?, lp: Int): Socket = createSocket(a, p)
        }

        /**
         * "Resolves" a name to a placeholder that keeps the name, so the
         * socket above passes the name itself to the proxy.
         */
        fun placeholder(host: String): InetAddress = InetAddress.getByAddress(host, byteArrayOf(0, 0, 0, 0))
    }
}
