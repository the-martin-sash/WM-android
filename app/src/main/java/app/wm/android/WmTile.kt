package app.wm.android

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** WM's button among the quick settings. */
class WmTile : TileService() {
    override fun onStartListening() = draw()

    private fun draw() {
        val t = qsTile ?: return
        val s = Wm.state.value
        t.state = if (s.stage == Stage.OFF) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        val text = getString(
            when {
                s.direct -> R.string.tile_direct
                s.stage == Stage.OFF -> R.string.off
                s.stage == Stage.ON -> R.string.on
                s.stage == Stage.AGAIN -> R.string.again
                s.stage == Stage.FAIL -> R.string.fail
                s.stage == Stage.NONET -> R.string.nonet
                s.stage == Stage.WIFI -> R.string.wifi
                else -> R.string.trying
            }
        )
        t.label = "WM"
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = text
        t.contentDescription = "WM, $text"
        t.updateTile()
    }

    override fun onClick() {
        if (Wm.state.value.stage != Stage.OFF) {
            // nobody turns the protection off on a locked phone
            if (isLocked) unlockAndRun { Wm.send(this, WmService.STOP) } else Wm.send(this, WmService.STOP)
            return
        }
        if (VpnService.prepare(this) != null) return openApp()
        try { Wm.start(this) } catch (_: Exception) { openApp() }
    }

    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 2, i, PendingIntent.FLAG_IMMUTABLE))
        else @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated") startActivityAndCollapse(i)
    }

    companion object {
        fun refresh(c: Context) = try { requestListeningState(c, ComponentName(c, WmTile::class.java)) } catch (_: Exception) {}
    }
}
