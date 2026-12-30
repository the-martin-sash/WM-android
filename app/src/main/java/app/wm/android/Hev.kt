package app.wm.android

import android.os.ParcelFileDescriptor
import app.wm.core.LocalSocks

/** hev-socks5-tunnel: carries the phone's traffic from the VPN interface to a SOCKS5 server. */
object Hev {
    init {
        System.loadLibrary("hev-socks5-tunnel")
        System.loadLibrary("hev-tunnel-jni")
    }

    val running: Boolean get() = nativeIsRunning()

    /**
     * [names]: for a server without UDP. The apps' DNS questions are answered
     * here with stand-in addresses, and the server gets the names themselves.
     */
    fun start(tun: ParcelFileDescriptor, socks: LocalSocks, mtu: Int, names: Boolean = false): Boolean {
        stop()
        // Apps then use TCP instead of QUIC: a tunnel carries it faster
        nativeSetRejectQuic(true)
        nativeSetRejectNonDnsUdp(names)
        val config = """
            tunnel:
              mtu: $mtu
              ipv4: $ADDRESS
              ipv6: $ADDRESS6
            socks5:
              address: ${socks.host}
              port: ${socks.port}
              udp: 'udp'
              username: '${socks.username}'
              password: '${socks.password}'
            mapdns:
              address: ${app.wm.core.Account.DNS[0]}
              port: 53
              network: 100.64.0.0
              netmask: 255.192.0.0
              cache-size: ${if (names) 10000 else 0}
            misc:
              task-stack-size: 32768
              connect-timeout: 8000
              tcp-read-write-timeout: 120000
              udp-read-write-timeout: 60000
              log-level: warn
        """.trimIndent()
        return nativeStart(config, tun.fd) == 0
    }

    fun stop() {
        if (nativeIsRunning()) nativeStop()
    }

    /** Bytes from the apps and to the apps. */
    fun traffic(): Pair<Long, Long> = nativeGetStats()?.let { it[1] to it[3] } ?: (0L to 0L)

    const val ADDRESS = "10.255.255.1"
    const val ADDRESS6 = "fd00::1"

    private external fun nativeStart(config: String, tunFd: Int): Int
    private external fun nativeStop()
    private external fun nativeSetRejectQuic(enabled: Boolean)
    private external fun nativeSetRejectNonDnsUdp(enabled: Boolean)
    private external fun nativeIsRunning(): Boolean
    private external fun nativeGetStats(): LongArray?
}
