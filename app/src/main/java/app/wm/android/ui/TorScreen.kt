package app.wm.android.ui

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wm.android.*
import app.wm.android.R
import app.wm.core.Mode

/** Tries Tor's two rendezvous on this network; the log is for whoever helps to find out what works. */
@Composable
fun TorScreen(back: () -> Unit, start: () -> Unit) {
    val c = LocalContext.current
    val s by TorCheckService.state.collectAsState()
    val all = Mode.entries
    val running = s.now != null
    val net = stringResource(if (s.network.startsWith("MOBILE")) R.string.psi_mobile else R.string.psi_wifi)
    Page(stringResource(R.string.tor_check), back, {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (running) BigButton(stringResource(R.string.scanner_stop), outlined = true) { TorCheckService.stop(c) }
            else {
                if (s.done.isNotEmpty()) BigButton(stringResource(R.string.psi_send)) { send(c, s) }
                BigButton(stringResource(R.string.scanner_start), outlined = s.done.isNotEmpty(), onClick = start)
            }
        }
    }) {
        Text(
            when {
                s.now != null -> stringResource(R.string.tor_running, s.now!!.title, net)
                s.noNet -> stringResource(R.string.psi_nonet)
                s.done.isEmpty() -> stringResource(R.string.tor_intro)
                else -> stringResource(R.string.tor_done, s.done.count { it.works }, all.size, net)
            }, Modifier.padding(bottom = 8.dp), Ink, style = Body.copy(fontSize = 16.sp)
        )
        for (m in all) {
            val r = s.done.firstOrNull { it.mode == m }
            val loud = r?.works == true || m == s.now
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.heightIn(min = 40.dp).padding(vertical = 6.dp),
                Arrangement.spacedBy(12.dp), Alignment.CenterVertically
            ) {
                val style = (if (loud) Strong else Body).copy(fontSize = 16.sp)
                Text(m.title, Modifier.weight(1f), Ink, style = style)
                val text = when {
                    r == null -> if (m == s.now) stringResource(R.string.psi_now) else if (running) stringResource(R.string.psi_wait) else ""
                    r.works -> stringResource(R.string.psi_sec, (r.ms / 1000).toInt())
                    else -> stringResource(R.string.psi_no)
                }
                Text(text, color = if (r?.works == true) Green else if (m == s.now) Ink else Quiet, style = style)
            }
            HorizontalDivider(color = Hairline)
        }
    }
}

private fun send(c: Context, s: TorCheckState) {
    val text = buildString {
        append("WM ${BuildConfig.VERSION_NAME}/${BuildConfig.TEST_BUILD}, Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}, ${s.network}\n")
        s.done.forEach { append(it).append('\n') }
        append('\n')
        append(Wm.log.value.joinToString("\n"))
    }
    LogFile.send(c, "WM-tor-${s.network}.txt", text)
}
