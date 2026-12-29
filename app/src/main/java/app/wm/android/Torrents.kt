package app.wm.android

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/** Torrent clients on the phone: the apps that open magnet links. */
object Torrents {
    /** Package and name. */
    fun find(c: Context): List<Pair<String, String>> {
        val pm = c.packageManager
        val link = Intent(Intent.ACTION_VIEW, Uri.parse("magnet:?xt=urn:btih:0000000000000000000000000000000000000000"))
        return try {
            pm.queryIntentActivities(link, PackageManager.MATCH_ALL).map { it.activityInfo }.filter { it.packageName != c.packageName && it.packageName != "android" }
                .distinctBy { it.packageName }.map { it.packageName to it.applicationInfo.loadLabel(pm).toString() }.sortedBy { it.second.lowercase() }
        } catch (_: Exception) {
            emptyList()
        }
    }
}

/** Which apps the tunnel is for, with everything taken into account. */
data class AppsRule(val mode: AppsMode, val apps: Set<String>, val torrents: Int) {
    companion object {
        fun of(c: Context, store: Store): AppsRule {
            // "only the chosen ones" already says everything
            if (store.appsMode == AppsMode.ONLY) return AppsRule(if (store.apps.isEmpty()) AppsMode.ALL else AppsMode.ONLY, store.apps, 0)
            val torrents = if (store.torrentsDirect) Torrents.find(c).map { it.first }.toSet() - store.torrentsKept else emptySet()
            val chosen = if (store.appsMode == AppsMode.EXCEPT) store.apps else emptySet()
            val all = chosen + torrents
            return AppsRule(if (all.isEmpty()) AppsMode.ALL else AppsMode.EXCEPT, all, (torrents - chosen).size)
        }
    }
}
