package app.wm.android.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wm.android.R
import app.wm.core.Exit

private const val DONATE = "https://pay.cloudtips.ru/p/0088c427"

/** Opens the donation page in the browser. */
fun donate(c: Context) {
    try { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DONATE))) } catch (_: Exception) {}
}

/** WARP, WARP inside WARP or Opera, and under it what the sites see; [country]: two letters, known a moment after the connection. */
@Composable
fun ExitSwitch(exit: Exit, country: String?, ink: Color, back: Color, pick: (Exit) -> Unit) {
    var regions by remember { mutableStateOf(false) }
    val opera = exit.opera != null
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
            part(AnnotatedString("Opera"), opera) { pick(Exit.EUROPE) }
        }
        val seen = country?.let { stringResource(R.string.exit_seen, java.util.Locale("", it).displayCountry) }
        val note = when (exit) {
            Exit.CLOUDFLARE -> seen ?: stringResource(R.string.exit_cf_note)
            Exit.WARP -> seen ?: stringResource(R.string.exit_warp_note)
            else -> stringResource(region(exit)).let { r -> if (seen != null) "$r. $seen" else stringResource(R.string.exit_opera_note, r) }
        }
        Text(
            note, (if (opera) Modifier.clickable(role = Role.Button) { regions = true } else Modifier).heightIn(min = 40.dp).wrapContentHeight().padding(horizontal = 8.dp),
            ink, style = Small.copy(textDecoration = if (opera) TextDecoration.Underline else null), textAlign = TextAlign.Center
        )
    }
    if (regions) Regions(exit, { regions = false }) { regions = false; if (it != exit) pick(it) }
}

private fun region(e: Exit) = if (e == Exit.AMERICA) R.string.exit_am else R.string.exit_eu

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Regions(now: Exit, close: () -> Unit, pick: (Exit) -> Unit) = ModalBottomSheet(close, containerColor = Paper, contentColor = Ink, dragHandle = null) {
    Column(Modifier.padding(28.dp)) {
        Text(stringResource(R.string.exit_region), Modifier.semantics { heading() }, Ink, style = Section.copy(fontSize = 24.sp, lineHeight = 29.sp))
        Text(stringResource(R.string.exit_region_text), Modifier.padding(top = 8.dp, bottom = 20.dp), Ink, style = Body.copy(fontSize = 16.sp))
        Row(Modifier.fillMaxWidth().selectableGroup(), Arrangement.spacedBy(8.dp)) {
            for (e in listOf(Exit.EUROPE, Exit.AMERICA)) Box(
                Modifier.weight(1f).heightIn(min = 56.dp).clip(RoundedCornerShape(28.dp)).background(if (e == now) Ink else Color.Transparent)
                    .border(2.dp, Ink, RoundedCornerShape(28.dp)).selectable(e == now, role = Role.RadioButton) { pick(e) }, Alignment.Center
            ) { Text(stringResource(region(e)), color = if (e == now) Color.White else Ink, style = Strong) }
        }
    }
}
