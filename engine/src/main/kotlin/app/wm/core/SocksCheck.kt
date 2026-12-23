package app.wm.core

import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Fetches a "204 No Content" page through a SOCKS5 proxy and times it
 * (from the CONNECT request to the HTTP status line). Pure JVM.
 */
object SocksCheck {
    const val TARGET_HOST = "cp.cloudflare.com"
    const val TARGET_PATH = "/generate_204"

    data class Result(val ok: Boolean, val latencyMs: Long = 0, val error: String? = null, val body: String? = null)

    fun check(
        host: String,
        port: Int,
        user: String?,
        pass: String?,
        timeoutMs: Int = 8_000,
        targetHost: String = TARGET_HOST,
        targetPort: Int = 80,
        path: String = TARGET_PATH,
        readBody: Boolean = false
    ): Result {
        val connectHost = if (host == "0.0.0.0" || host == "::") "127.0.0.1" else host
        return try {
            Socket().use { s ->
                s.soTimeout = timeoutMs
                s.connect(InetSocketAddress(connectHost, port), 2_000)
                val out = s.getOutputStream()
                val input = s.getInputStream()
                val auth = !user.isNullOrEmpty() && !pass.isNullOrEmpty()
                out.write(byteArrayOf(5, 1, if (auth) 2 else 0))
                out.flush()
                val greet = readN(input, 2)
                if (greet[0].toInt() != 5) return Result(false, error = "not a SOCKS5 proxy")
                if (auth) {
                    if (greet[1].toInt() != 2) return Result(false, error = "proxy refused auth")
                    val u = user!!.toByteArray()
                    val p = pass!!.toByteArray()
                    out.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
                    out.flush()
                    if (readN(input, 2)[1].toInt() != 0) return Result(false, error = "proxy auth failed")
                } else if (greet[1].toInt() != 0) {
                    return Result(false, error = "proxy wants auth")
                }
                val start = System.nanoTime()
                val portBytes = byteArrayOf((targetPort shr 8).toByte(), (targetPort and 0xff).toByte())
                val literal = if (Net.isIp(targetHost)) java.net.InetAddress.getByName(targetHost) else null
                val addr = when {
                    literal is java.net.Inet6Address -> byteArrayOf(4) + literal.address
                    literal != null -> byteArrayOf(1) + literal.address
                    else -> targetHost.toByteArray().let { byteArrayOf(3, it.size.toByte()) + it }
                }
                out.write(byteArrayOf(5, 1, 0) + addr + portBytes)
                out.flush()
                val head = readN(input, 4)
                if (head[1].toInt() != 0) return Result(false, error = "connect failed (${head[1]})")
                when (head[3].toInt()) {
                    1 -> readN(input, 4 + 2)
                    4 -> readN(input, 16 + 2)
                    3 -> readN(input, (input.read() and 0xff) + 2)
                    else -> return Result(false, error = "bad reply")
                }
                val hostHeader = if (targetHost.contains(':')) "[$targetHost]" else targetHost
                out.write("GET $path HTTP/1.1\r\nHost: $hostHeader\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val status = readLine(input)
                val ms = (System.nanoTime() - start) / 1_000_000
                if (status.startsWith("HTTP/1.") && (status.contains(" 204") || status.contains(" 200"))) {
                    if (!readBody) return Result(true, ms)
                    val rest = String(input.readBytes().let { if (it.size > 65536) it.copyOf(65536) else it }, Charsets.UTF_8)
                    Result(true, ms, body = rest.substringAfter("\r\n\r\n", rest))
                } else {
                    Result(false, error = status.ifEmpty { "no answer" }.take(60))
                }
            }
        } catch (e: java.net.SocketTimeoutException) {
            Result(false, error = "timeout")
        } catch (e: Exception) {
            Result(false, error = e.message ?: e.javaClass.simpleName)
        }
    }

    private fun readN(input: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(b, off, n - off)
            if (r < 0) throw java.io.EOFException("closed")
            off += r
        }
        return b
    }

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (sb.length < 200) {
            val c = input.read()
            if (c < 0 || c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
        }
        return sb.toString()
    }
}
