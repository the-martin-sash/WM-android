package app.wm.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wm.android.R
import app.wm.android.Store
import app.wm.core.Exit

private val Exit.title get() = when (this) {
    Exit.CLOUDFLARE -> R.string.exit_cf
    Exit.WARP -> R.string.exit_warp
    Exit.EUROPE -> R.string.exit_eu
    Exit.AMERICA -> R.string.exit_am
    Exit.ASIA -> R.string.exit_as
}

/** The line on the main screen; [country]: two letters, known a moment after the connection. */
@Composable
fun exitSummary(e: Exit, country: String?): String {
    val name = stringResource(e.title)
    return if (country == null) name else stringResource(R.string.exit_now, name, java.util.Locale("", country).displayCountry)
}

@Composable
fun ExitScreen(store: Store, back: () -> Unit, save: () -> Unit) {
    var pick by rememberSaveable { mutableStateOf(store.exit) }
    Page(stringResource(R.string.exit), back, {
        BigButton(stringResource(R.string.save_check)) { store.exit = pick; save() }
    }) {
        Text(stringResource(R.string.exit_text), Modifier.padding(bottom = 8.dp), Ink, style = Body.copy(fontSize = 16.sp))
        Column(Modifier.selectableGroup()) {
            for (e in Exit.entries) Choice(
                stringResource(e.title), stringResource(when (e) { Exit.CLOUDFLARE -> R.string.exit_cf_note; Exit.WARP -> R.string.exit_warp_note; else -> R.string.exit_opera_note }), pick == e
            ) { pick = e }
        }
        if (pick != Exit.CLOUDFLARE) {
            Text(stringResource(R.string.exit_what), Modifier.padding(top = 28.dp, bottom = 8.dp).semantics { heading() }, Ink, style = Section)
            Text(stringResource(if (pick == Exit.WARP) R.string.exit_what_warp else R.string.exit_what_opera), color = Ink, style = Body.copy(fontSize = 16.sp))
        }
    }
}
