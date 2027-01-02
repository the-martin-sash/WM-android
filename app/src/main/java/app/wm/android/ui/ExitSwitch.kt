package app.wm.android.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wm.android.R
import app.wm.core.Exit
import app.wm.core.Nat64
import app.wm.core.Tor

private const val DONATE = "https://pay.cloudtips.ru/p/0088c427"

/** Opens the donation page in the browser. */
fun donate(c: Context) {
    try { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DONATE))) } catch (_: Exception) {}
}

/** The name of a country by its two letters, in the phone's language. */
private fun land(cc: String) = java.util.Locale("", cc).displayCountry.ifEmpty { cc }

/**
 * WARP, WARP² and the spare ways the user has turned on; under it what the
 * sites see. For WARP² and Tor the line opens a choice of the exit country.
 * [country]: two letters, known a moment after the connection; [want]: the chosen one.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExitSwitch(exit: Exit, spare: List<Exit>, country: String?, want: String?, onCountry: (String?) -> Unit, ink: Color, back: Color, pick: (Exit) -> Unit) {
    var sheet by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth().border(2.dp, ink, RoundedCornerShape(28.dp)).padding(4.dp).selectableGroup()) {
            @Composable fun part(name: AnnotatedString, on: Boolean, spoken: String? = null, choose: () -> Unit) = Box(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(if (on) ink else Color.Transparent)
                    .selectable(on, role = Role.RadioButton) { if (!on) choose() }
                    .semantics { if (spoken != null) contentDescription = spoken }, Alignment.Center
            ) { Text(name, color = if (on) back else ink, style = Strong.copy(fontSize = 16.sp), maxLines = 1) }
            part(AnnotatedString("WARP"), exit == Exit.CLOUDFLARE) { pick(Exit.CLOUDFLARE) }
            part(buildAnnotatedString {
                append("WARP")
                withStyle(SpanStyle(fontSize = 12.sp, baselineShift = BaselineShift(.45f))) { append("2") }
            }, exit == Exit.WARP, stringResource(R.string.exit_warp_spoken)) { pick(Exit.WARP) }
            for (e in spare) part(AnnotatedString(if (e == Exit.TOR) "Tor" else "Psiphon"), exit == e) { pick(e) }
        }
        val seen = country?.let { stringResource(R.string.exit_seen, land(it)) }
        if (exit == Exit.WARP || exit == Exit.TOR) {
            val chosen = want?.let { land(it) } ?: stringResource(R.string.warp2_auto_word)
            val spoken = stringResource(R.string.warp2_spoken)
            Column(
                Modifier.clickable(role = Role.Button) { sheet = true }.semantics { contentDescription = spoken }
                    .heightIn(min = 40.dp).padding(horizontal = 8.dp, vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (seen != null) Text(seen, color = ink, style = Small, textAlign = TextAlign.Center)
                Text(
                    stringResource(R.string.warp2_pick, chosen) + "  ⌄", color = ink,
                    style = Small.copy(textDecoration = TextDecoration.Underline), textAlign = TextAlign.Center
                )
            }
        } else {
            val note = when (exit) {
                Exit.PSIPHON -> seen ?: stringResource(R.string.exit_psiphon_note)
                else -> seen ?: stringResource(R.string.exit_cf_note)
            }
            Text(note, Modifier.heightIn(min = 40.dp).wrapContentHeight().padding(horizontal = 8.dp), ink, style = Small, textAlign = TextAlign.Center)
        }
    }
    if (sheet) CountrySheet(exit == Exit.TOR, want, { sheet = false }) { sheet = false; if (it != want) onCountry(it) }
}

/** Finland and Britain carried most in the tests, the Netherlands and the USA least. */
private fun speed(cc: String): Int? = when (cc) {
    "FI", "GB" -> R.string.warp2_fast
    "NL", "US" -> R.string.warp2_slow
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CountrySheet(tor: Boolean, now: String?, close: () -> Unit, pick: (String?) -> Unit) = ModalBottomSheet(close, containerColor = Paper, contentColor = Ink, dragHandle = null) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 28.dp).padding(top = 20.dp, bottom = 28.dp)) {
        Text(stringResource(if (tor) R.string.tor_title else R.string.warp2_title), Modifier.semantics { heading() }, Ink, style = Section.copy(fontSize = 24.sp, lineHeight = 29.sp))
        Text(stringResource(if (tor) R.string.tor_sub else R.string.warp2_sub), Modifier.padding(top = 6.dp, bottom = 8.dp), Quiet, style = Body.copy(fontSize = 15.sp))
        Column(Modifier.selectableGroup()) {
            @Composable fun row(title: String, note: String?, on: Boolean, choose: () -> Unit) {
                Row(
                    Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton, onClick = choose).heightIn(min = 60.dp).padding(vertical = 8.dp),
                    Arrangement.spacedBy(14.dp), Alignment.CenterVertically
                ) {
                    RadioButton(on, null, colors = RadioButtonDefaults.colors(selectedColor = Green, unselectedColor = Quiet))
                    Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
                        Text(title, color = Ink, style = Body)
                        if (note != null) Text(note, color = Quiet, style = Small)
                    }
                }
                HorizontalDivider(color = Hairline)
            }
            row(stringResource(R.string.warp2_auto), stringResource(if (tor) R.string.tor_auto_note else R.string.warp2_auto_note), now == null) { pick(null) }
            for (cc in if (tor) Tor.COUNTRIES else Nat64.countries) row(land(cc), (if (tor) null else speed(cc))?.let { stringResource(it) }, now == cc) { pick(cc) }
        }
        Box(Modifier.padding(top = 20.dp)) { BigButton(stringResource(R.string.done)) { close() } }
    }
}
