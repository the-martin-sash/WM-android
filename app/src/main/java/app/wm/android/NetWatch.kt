package app.wm.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.telephony.TelephonyManager
import app.wm.core.Net6
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.ConcurrentHashMap

/** The network under the tunnel (WM itself is outside its own VPN). */
data class NetInfo(val network: Network, val cellular: Boolean, val captive: Boolean, val key: String, val net6: Net6)

/** IPv6 of a network: a public address and a way out. IPv4 of a phone behind the operator's NAT64 is not listed among the addresses. */
fun net6(p: LinkProperties?): Net6 {
    if (p == null) return Net6.NONE
    val v6 = p.linkAddresses.any { l ->
        val a = l.address
        // not fe80::, ::1, fc00::/7
        a is Inet6Address && !a.isLinkLocalAddress && !a.isLoopbackAddress && (a.address[0].toInt() and 0xfe) != 0xfc
    } && p.routes.any { it.isDefaultRoute && it.destination.address is Inet6Address }
    return if (!v6) Net6.NONE else if (p.linkAddresses.any { it.address is Inet4Address }) Net6.BESIDE else Net6.ONLY
}

/**
 * Follows every network that is not a VPN. The default-network callback is not
 * enough: once WM's own VPN was up it no longer reported a lost network (Android 14).
 */
class NetWatch(context: Context, private val changed: () -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val tm = context.getSystemService(TelephonyManager::class.java)
    private val all = ConcurrentHashMap<Network, NetInfo>()
    @Volatile var current: NetInfo? = null
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        // before Android 8 the capabilities don't come by themselves
        override fun onAvailable(network: Network) {
            cm.getNetworkCapabilities(network)?.let { onCapabilitiesChanged(network, it) }
        }

        override fun onCapabilitiesChanged(network: Network, c: NetworkCapabilities) {
            val cell = c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val key = when {
                cell -> "cell-" + (tm?.networkOperator?.ifEmpty { null } ?: "any")
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                else -> "other"
            }
            all[network] = NetInfo(network, cell, c.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL), key, net6(cm.getLinkProperties(network)))
            refresh()
        }

        // addresses of one kind may come later than those of the other
        override fun onLinkPropertiesChanged(network: Network, p: LinkProperties) {
            val n = all[network] ?: return
            all[network] = n.copy(net6 = net6(p))
            refresh()
        }

        override fun onLost(network: Network) {
            all.remove(network)
            refresh()
        }
    }

    /** The one Android uses now; it can change without a callback, so the session asks from time to time. */
    fun refresh() {
        synchronized(this) {
            val n = cm.activeNetwork?.let { all[it] } ?: all.values.sortedBy { it.cellular }.firstOrNull()
            if (n == current) return
            current = n
        }
        changed()
    }

    fun start() = cm.registerNetworkCallback(
        NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback
    )
    fun stop() = try { cm.unregisterNetworkCallback(callback) } catch (_: IllegalArgumentException) {}
}
