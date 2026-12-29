package app.wm.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService

/** Connects after the phone has started, if the user wants that, and after an update of WM, if it was on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val store = Store(c)
        if (i.action == Intent.ACTION_MY_PACKAGE_REPLACED && store.installing) {
            store.installing = false
            Updater.done(c)
        }
        val go = when (i.action) {
            Intent.ACTION_BOOT_COMPLETED -> store.autostart
            Intent.ACTION_MY_PACKAGE_REPLACED -> store.wanted
            else -> false
        }
        // without Android's permission for the VPN there is nobody to ask now
        if (!go || VpnService.prepare(c) != null) return
        Wm.note(if (i.action == Intent.ACTION_BOOT_COMPLETED) "Started with the phone" else "Started after the update")
        try { Wm.start(c) } catch (e: Exception) { Wm.note("Start: $e") }
    }
}
