package app.wm.core

import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom

/** Local SOCKS5 server of a core, with a login only WM knows. */
data class LocalSocks(val host: String, val port: Int, val username: String, val password: String)

object Net {
    private val V4 = Regex("^(25[0-5]|2[0-4]\\d|1?\\d?\\d)(\\.(25[0-5]|2[0-4]\\d|1?\\d?\\d)){3}$")
    private val V6 = Regex("^[0-9A-Fa-f:.]+$")
    private val DOMAIN = Regex("^(?=.{4,253}$)([A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z][A-Za-z0-9-]{0,61}[A-Za-z0-9]$")

    fun isIp(s: String): Boolean =
        V4.matches(s) || (V6.matches(s) && ("::" in s || s.count { it == ':' } == 7))

    fun isDomain(s: String): Boolean = DOMAIN.matches(s)

    fun freePort(): Int = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

    private val random = SecureRandom()
    fun token(bytes: Int = 12): String =
        ByteArray(bytes).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** java.util.Base64 is there only from Android 8 on. */
    fun base64(b: ByteArray): String {
        val abc = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val sb = StringBuilder()
        for (i in b.indices step 3) {
            fun at(k: Int) = if (i + k < b.size) b[i + k].toInt() and 0xff else 0
            val v = (at(0) shl 16) or (at(1) shl 8) or at(2)
            for (k in 0..3) sb.append(if (k <= b.size - i) abc[(v shr (18 - 6 * k)) and 63] else '=')
        }
        return sb.toString()
    }

    fun newSocks() = LocalSocks("127.0.0.1", freePort(), token(), token())
}

/** Set once by the user's "cancel"; long steps check it and stop their processes. */
class Cancel {
    @Volatile var cancelled = false
        private set
    private val hooks = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun cancel() {
        cancelled = true
        hooks.forEach { try { it() } catch (_: Exception) {} }
    }

    /** Run [block]; [onCancel] is called if the user cancels meanwhile. */
    fun <T> guard(onCancel: () -> Unit, block: () -> T): T {
        hooks.add(onCancel)
        try {
            check()
            return block()
        } finally {
            hooks.remove(onCancel)
        }
    }

    fun check() {
        if (cancelled) throw Cancelled()
    }

    fun sleep(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            check()
            Thread.sleep(minOf(100L, ms))
        }
    }
}

class Cancelled : RuntimeException("cancelled")
