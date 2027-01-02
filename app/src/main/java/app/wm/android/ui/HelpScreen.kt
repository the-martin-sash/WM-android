package app.wm.android.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.wm.android.R

/** The ways to connect in a few plain words. */
@Composable
fun HelpScreen(back: () -> Unit) = Page(stringResource(R.string.help_title), back) {
    for ((title, text) in listOf(
        "WARP" to R.string.help_warp, "WARP²" to R.string.help_warp2, "Tor" to R.string.help_tor,
        stringResource(R.string.help_fail) to R.string.help_fail_text
    )) {
        Text(title, Modifier.padding(top = 20.dp, bottom = 4.dp).semantics { heading() }, Ink, style = Section)
        Text(stringResource(text), color = Ink, style = Body)
    }
}
