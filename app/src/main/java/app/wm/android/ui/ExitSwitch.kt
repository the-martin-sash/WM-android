package app.wm.android.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.text.style.TextAlign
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

/** WARP, WARP inside WARP and, those of Opera and Psiphon that are not hidden; under it what the sites see; [country]: two letters, known a moment after the connection. */
@Composable
fun ExitSwitch(exit: Exit, spare: List<Exit>, country: String?, ink: Color, back: Color, pick: (Exit) -> Unit) {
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
            for (e in spare) part(AnnotatedString(if (e == Exit.OPERA) "Opera" else "Psiphon"), exit == e) { pick(e) }
        }
        val seen = country?.let { stringResource(R.string.exit_seen, java.util.Locale("", it).displayCountry) }
        val note = when (exit) {
            Exit.CLOUDFLARE -> seen ?: stringResource(R.string.exit_cf_note)
            Exit.WARP -> seen ?: stringResource(R.string.exit_warp_note)
            Exit.PSIPHON -> seen ?: stringResource(R.string.exit_psiphon_note)
            Exit.OPERA -> if (seen != null) "${stringResource(R.string.exit_eu)}. $seen" else stringResource(R.string.exit_opera_note)
        }
        Text(
            note, Modifier.heightIn(min = 40.dp).wrapContentHeight().padding(horizontal = 8.dp),
            ink, style = Small, textAlign = TextAlign.Center
        )
    }
}
