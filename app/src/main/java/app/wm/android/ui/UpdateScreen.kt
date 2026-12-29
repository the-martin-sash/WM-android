package app.wm.android.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wm.android.*
import app.wm.android.R
import app.wm.core.Update

/** [allow]: Android's permission to install apps is still missing, and the user has said yes to the update. */
@Composable
fun UpdateScreen(u: Update, step: UpdateStep, allow: Boolean, on: Boolean, back: () -> Unit, go: () -> Unit, skip: () -> Unit) {
    val c = LocalContext.current
    val now = "${BuildConfig.VERSION_NAME}" + if (BuildConfig.TEST_BUILD > 0) " (test-${BuildConfig.TEST_BUILD})" else ""
    fun page() = try { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u.url))) } catch (_: Exception) {}
    fun mb(n: Long) = ((n + 524_288) shr 20).toInt()
    @Composable fun buttons(content: @Composable ColumnScope.() -> Unit) = Column(Modifier.padding(top = 12.dp), Arrangement.spacedBy(14.dp), content = content)
    @Composable fun text(s: String, top: Int = 0) = Text(s, Modifier.padding(top = top.dp), Ink, style = Body)

    when {
        step is UpdateStep.Loading -> Page(stringResource(R.string.update_loading, u.name), back, {
            BigButton(stringResource(R.string.do_cancel), outlined = true) { Updater.stop() }
        }) {
            text(stringResource(R.string.update_loading_text))
            LinearProgressIndicator(
                { if (step.total == 0L) 0f else step.done.toFloat() / step.total }, Modifier.fillMaxWidth().padding(top = 40.dp, bottom = 12.dp).height(8.dp),
                color = Green, trackColor = Hairline, gapSize = 0.dp, drawStopIndicator = {}
            )
            text(stringResource(R.string.update_progress, mb(step.done), mb(step.total)))
        }
        step == UpdateStep.Installing -> Page(stringResource(R.string.update_installing), back) {
            text(stringResource(if (on) R.string.update_installing_on else R.string.update_installing_off))
        }
        step == UpdateStep.BadFile || step == UpdateStep.NoLink || step is UpdateStep.Refused -> Page(
            stringResource(when (step) { UpdateStep.BadFile -> R.string.update_bad; UpdateStep.NoLink -> R.string.update_nolink; else -> R.string.update_refused }), back, {
                buttons {
                    BigButton(stringResource(R.string.update_again), onClick = go)
                    BigButton(stringResource(R.string.update_page), outlined = true) { page() }
                }
            }
        ) {
            when (step) {
                UpdateStep.BadFile -> text(stringResource(R.string.update_bad_text, now))
                UpdateStep.NoLink -> text(stringResource(R.string.update_nolink_text, now))
                is UpdateStep.Refused -> {
                    text(stringResource(R.string.update_refused_text, now))
                    if (step.why.isNotEmpty()) Text(step.why, Modifier.padding(top = 16.dp), Quiet, style = Small)
                }
                else -> Unit
            }
        }
        allow -> Page(stringResource(R.string.update_allow), back, {
            buttons {
                BigButton(stringResource(R.string.update_allow_open)) {
                    try { c.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + c.packageName))) } catch (_: Exception) { page() }
                }
                BigButton(stringResource(R.string.update_by_hand), outlined = true) { page() }
            }
        }) {
            text(stringResource(R.string.update_allow_text))
            text(stringResource(R.string.update_allow_own), 16)
        }
        else -> Page(stringResource(R.string.update_version, u.name), back, {
            buttons {
                Text(stringResource(if (on) R.string.update_note_on else R.string.update_note_off, mb(u.size)), color = Ink, style = Body.copy(fontSize = 16.sp))
                BigButton(stringResource(R.string.update_go), onClick = go)
                BigButton(stringResource(R.string.update_skip), outlined = true, onClick = skip)
            }
        }) {
            Text(stringResource(R.string.update_yours, now), color = Quiet, style = Body.copy(fontSize = 16.sp))
            if (u.notes.isNotEmpty()) {
                Text(stringResource(R.string.update_new), Modifier.padding(top = 28.dp, bottom = 4.dp).semantics { heading() }, Ink, style = Section)
                u.notes.forEach {
                    Text(it, Modifier.padding(vertical = 12.dp), Ink, style = Body)
                    HorizontalDivider(color = Hairline)
                }
            }
        }
    }
}
