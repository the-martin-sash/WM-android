package app.wm.android.ui

import android.content.Context
import android.content.Intent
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
import app.wm.core.Wrap

/** Tries every wrapping of Psiphon on this network; the log is for whoever helps to find out what works. */
@Composable
fun PsiphonScreen(back: () -> Unit, start: () -> Unit) {
    val c = LocalContext.current
    val s by CheckService.state.collectAsState()
    val all = Wrap.entries
    val running = s.now != null
    val net = stringResource(if (s.network.startsWith("cell")) R.string.psi_mobile else R.string.psi_wifi)
    Page(stringResource(R.string.psi_check), back, {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (running) BigButton(stringResource(R.string.scanner_stop), outlined = true) { CheckService.stop(c) }
            else {
                if (s.done.isNotEmpty()) BigButton(stringResource(R.string.psi_send)) { send(c, s) }
                BigButton(stringResource(R.string.scanner_start), outlined = s.done.isNotEmpty(), onClick = start)
            }
        }
    }) {
        Text(
            when {
                s.now != null -> stringResource(R.string.psi_running, s.now!!.ordinal + 1, all.size, net)
                s.noNet -> stringResource(R.string.psi_nonet)
                s.done.isEmpty() -> stringResource(R.string.psi_intro)
                s.done.size < all.size -> stringResource(R.string.psi_stopped, s.done.size, all.size)
                else -> stringResource(R.string.psi_done, s.done.count { it.works }, all.size, net) + if (s.done.any { it.works }) ". " + stringResource(R.string.psi_done_next) else ""
            }, Modifier.padding(bottom = 8.dp), Ink, style = Body.copy(fontSize = 16.sp)
        )
        for (w in all) {
            val r = s.done.firstOrNull { it.wrap == w }
            val loud = r?.works == true || w == s.now
            Row(
                Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.heightIn(min = 40.dp).padding(vertical = 6.dp),
                Arrangement.spacedBy(12.dp), Alignment.CenterVertically
            ) {
                val style = (if (loud) Strong else Body).copy(fontSize = 16.sp)
                Text(w.title, Modifier.weight(1f), Ink, style = style)
                val text = when {
                    r == null -> if (w == s.now) stringResource(R.string.psi_now) else if (running) stringResource(R.string.psi_wait) else ""
                    r.works -> stringResource(R.string.psi_sec, (r.ms / 1000).toInt())
                    r.noServers -> stringResource(R.string.psi_none)
                    r.noSettings -> stringResource(R.string.psi_closed)
                    else -> stringResource(R.string.psi_no)
                }
                Text(text, color = if (r?.works == true) Green else if (w == s.now) Ink else Quiet, style = style)
            }
            HorizontalDivider(color = Hairline)
        }
    }
}

private fun send(c: Context, s: CheckState) {
    val text = buildString {
        append("WM ${BuildConfig.VERSION_NAME}/${BuildConfig.TEST_BUILD}, Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}, ${s.network}\n")
        s.done.forEach { append(it).append('\n') }
        append('\n')
        // a message that is too long is refused by Android
        append(Wm.log.value.joinToString("\n").takeLast(60_000))
    }
    try { c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null)) } catch (_: Exception) {}
}
