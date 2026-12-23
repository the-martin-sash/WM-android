package app.wm.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager

/** The network under the tunnel (WM itself is outside its own VPN). */
data class NetInfo(val network: Network, val cellular: Boolean, val captive: Boolean, val key: String)

class NetWatch(context: Context, private val changed: () -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val tm = context.getSystemService(TelephonyManager::class.java)
    @Volatile var current: NetInfo? = null
        private set

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, c: NetworkCapabilities) {
            // another app's VPN is not a network to stand on
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return
            val cell = c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val key = when {
                cell -> "cell-" + (tm?.networkOperator?.ifEmpty { null } ?: "any")
                c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                else -> "other"
            }
            put(NetInfo(network, cell, c.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL), key))
        }

        override fun onLost(network: Network) {
            if (current?.network == network) put(null)
        }
    }

    private fun put(n: NetInfo?) {
        if (n == current) return
        current = n
        changed()
    }

    fun start() = cm.registerDefaultNetworkCallback(callback)
    fun stop() = try { cm.unregisterNetworkCallback(callback) } catch (_: IllegalArgumentException) {}
}
