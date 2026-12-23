package app.wm.android.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import app.wm.android.AppsMode
import app.wm.android.R
import app.wm.android.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private class AppItem(val id: String, val name: String)

private fun load(c: Context, chosen: Set<String>): List<AppItem> {
    val pm = c.packageManager
    val order = java.text.Collator.getInstance()
    return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
        .filter { it.activityInfo.packageName != c.packageName }
        .distinctBy { it.activityInfo.packageName }
        .map { AppItem(it.activityInfo.packageName, it.activityInfo.applicationInfo.loadLabel(pm).toString()) }
        .sortedWith(compareByDescending<AppItem> { it.id in chosen }.thenComparator { a, b -> order.compare(a.name, b.name) })
}

/** What the main screen says about the choice of apps. */
@Composable
fun appsSummary(mode: AppsMode, count: Int) = when (mode) {
    AppsMode.ALL -> stringResource(R.string.apps_all_short)
    AppsMode.EXCEPT -> stringResource(R.string.apps_except_short, count)
    AppsMode.ONLY -> stringResource(R.string.apps_only_short, count)
}

/** Every choice is kept at once; [back] applies them to a running tunnel. */
@Composable
fun AppsScreen(store: Store, back: () -> Unit) {
    val c = LocalContext.current
    var mode by remember { mutableStateOf(store.appsMode) }
    var chosen by remember { mutableStateOf(store.apps) }
    var find by remember { mutableStateOf("") }
    val all by produceState<List<AppItem>?>(null) { value = withContext(Dispatchers.IO) { load(c, chosen) } }
    val shown = all.orEmpty().filter { it.name.contains(find.trim(), true) || it.id.contains(find.trim(), true) }

    Column(Modifier.fillMaxSize().background(Paper).systemBarsPadding().imePadding().padding(horizontal = 28.dp)) {
        IconButton(back, Modifier.padding(top = 8.dp).offset(x = (-12).dp).size(48.dp)) {
            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back), Modifier.size(26.dp), Ink)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            item { Text(stringResource(R.string.apps), Modifier.padding(top = 8.dp, bottom = 12.dp).semantics { heading() }, Ink, style = Heading) }
            items(AppsMode.entries) { m ->
                Row(
                    Modifier.fillMaxWidth().selectable(mode == m, role = Role.RadioButton) { mode = m; store.appsMode = m }.heightIn(min = 52.dp),
                    Arrangement.spacedBy(16.dp), Alignment.CenterVertically
                ) {
                    RadioButton(mode == m, null, colors = RadioButtonDefaults.colors(selectedColor = Green, unselectedColor = Quiet))
                    Text(stringResource(when (m) { AppsMode.ALL -> R.string.apps_all; AppsMode.EXCEPT -> R.string.apps_except; AppsMode.ONLY -> R.string.apps_only }), color = Ink, style = Body)
                }
            }
            if (mode != AppsMode.ALL) {
                item {
                    OutlinedTextField(
                        find, { find = it.take(100) }, Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp), textStyle = Body,
                        placeholder = { Text(stringResource(R.string.apps_find), style = Body, color = Quiet) }, singleLine = true, shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Color.White, unfocusedContainerColor = Color.White)
                    )
                }
                if (all == null) item { Text(stringResource(R.string.apps_loading), Modifier.padding(vertical = 16.dp), Quiet, style = Body) }
                else if (shown.isEmpty()) item { Text(stringResource(R.string.apps_none), Modifier.padding(vertical = 16.dp), Quiet, style = Body) }
                items(shown, key = { it.id }) { a ->
                    val on = a.id in chosen
                    Row(
                        Modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox) {
                            chosen = if (it) chosen + a.id else chosen - a.id
                            store.apps = chosen
                        }.heightIn(min = 60.dp),
                        Arrangement.spacedBy(14.dp), Alignment.CenterVertically
                    ) {
                        val icon by produceState<ImageBitmap?>(null, a.id) {
                            value = withContext(Dispatchers.IO) { try { c.packageManager.getApplicationIcon(a.id).toBitmap(114, 114).asImageBitmap() } catch (_: Exception) { null } }
                        }
                        Box(Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(if (icon == null) Hairline else Color.Transparent)) {
                            icon?.let { Image(it, null, Modifier.fillMaxSize()) }
                        }
                        Text(a.name, Modifier.weight(1f), Ink, style = Body)
                        Checkbox(on, null, colors = CheckboxDefaults.colors(checkedColor = Green, uncheckedColor = Quiet))
                    }
                    HorizontalDivider(color = Hairline)
                }
            }
        }
        Text(
            stringResource(if (mode != AppsMode.ALL && chosen.isEmpty()) R.string.apps_empty else R.string.apps_apply),
            Modifier.padding(top = 10.dp, bottom = 20.dp), Quiet, style = Small
        )
    }
}
