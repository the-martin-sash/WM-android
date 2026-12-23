package app.wm.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.telephony.TelephonyManager
import java.util.concurrent.ConcurrentHashMap

/** The network under the tunnel (WM itself is outside its own VPN). */
data class NetInfo(val network: Network, val cellular: Boolean, val captive: Boolean, val key: String)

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
            all[network] = NetInfo(network, cell, c.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL), key)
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
