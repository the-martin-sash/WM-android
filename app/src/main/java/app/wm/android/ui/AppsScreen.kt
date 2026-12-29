package app.wm.android.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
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
import app.wm.android.AppsRule
import app.wm.android.Torrents
import app.wm.android.R
import app.wm.android.Store
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
fun appsSummary(r: AppsRule) = if (r.torrents > 0 && r.torrents == r.apps.size) stringResource(R.string.torrents_short) else when (r.mode) {
    AppsMode.ALL -> stringResource(R.string.apps_all_short)
    AppsMode.EXCEPT -> stringResource(R.string.apps_except_short, r.apps.size)
    AppsMode.ONLY -> stringResource(R.string.apps_only_short, r.apps.size)
}

/** Every choice is kept at once; [back] applies them to a running tunnel. */
@Composable
fun AppsScreen(store: Store, back: () -> Unit) {
    val c = LocalContext.current
    var mode by remember { mutableStateOf(store.appsMode) }
    var chosen by remember { mutableStateOf(store.apps) }
    var find by remember { mutableStateOf("") }
    val all by produceState<List<AppItem>?>(null) { value = withContext(Dispatchers.IO) { load(c, chosen) } }
    var direct by remember { mutableStateOf(store.torrentsDirect) }
    var kept by remember { mutableStateOf(store.torrentsKept) }
    val torrents by produceState<List<Pair<String, String>>?>(null) { value = withContext(Dispatchers.IO) { Torrents.find(c) } }
    // with the switch on they have their own list
    val apart = if (direct && mode == AppsMode.EXCEPT) torrents.orEmpty().map { it.first }.toSet() else emptySet()
    val shown = all.orEmpty().filter { it.id !in apart }.filter { it.name.contains(find.trim(), true) || it.id.contains(find.trim(), true) }

    Column(Modifier.fillMaxSize().background(Paper).systemBarsPadding().imePadding().padding(horizontal = 28.dp)) {
        IconButton(back, Modifier.padding(top = 8.dp).offset(x = (-12).dp).size(48.dp)) {
            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back), Modifier.size(26.dp), Ink)
        }
        val list = rememberLazyListState()
        var typing by remember { mutableStateOf(false) }
        // the keyboard leaves little room: the search field goes to the top, its results under it
        LaunchedEffect(typing, find) {
            if (!typing) return@LaunchedEffect
            delay(350)
            val above = 1 + AppsMode.entries.size + if (mode == AppsMode.EXCEPT) 1 + (if (direct) torrents.orEmpty().size else 0) else 0
            list.animateScrollToItem(above)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), list) {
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
            if (mode != AppsMode.ONLY) {
                item {
                    HorizontalDivider(Modifier.padding(top = 8.dp), color = Hairline)
                    Toggle(
                        stringResource(R.string.torrents), when {
                            torrents == null -> stringResource(R.string.apps_loading)
                            torrents!!.isEmpty() -> stringResource(R.string.torrents_none)
                            direct -> stringResource(R.string.torrents_on)
                            else -> stringResource(R.string.torrents_off)
                        }, direct
                    ) { direct = it; store.torrentsDirect = it }
                }
                if (direct) items(torrents.orEmpty(), key = { "torrent " + it.first }) { (id, name) ->
                    AppRow(id, name, id !in kept) {
                        kept = if (it) kept - id else kept + id
                        store.torrentsKept = kept
                    }
                }
            }
            if (mode != AppsMode.ALL) {
                item {
                    OutlinedTextField(
                        find, { find = it.take(100) }, Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp).onFocusChanged { typing = it.isFocused }, textStyle = Body,
                        placeholder = { Text(stringResource(R.string.apps_find), style = Body, color = Quiet) }, singleLine = true, shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Color.White, unfocusedContainerColor = Color.White)
                    )
                }
                if (all == null) item { Text(stringResource(R.string.apps_loading), Modifier.padding(vertical = 16.dp), Quiet, style = Body) }
                else if (shown.isEmpty()) item { Text(stringResource(R.string.apps_none), Modifier.padding(vertical = 16.dp), Quiet, style = Body) }
                items(shown, key = { it.id }) { a ->
                    AppRow(a.id, a.name, a.id in chosen) {
                        chosen = if (it) chosen + a.id else chosen - a.id
                        store.apps = chosen
                    }
                }
            }
        }
        Text(
            stringResource(if (mode != AppsMode.ALL && chosen.isEmpty() && (mode == AppsMode.ONLY || !direct || torrents.orEmpty().all { it.first in kept })) R.string.apps_empty else R.string.apps_apply),
            Modifier.padding(top = 10.dp, bottom = 20.dp), Quiet, style = Small
        )
    }
}

@Composable
private fun AppRow(id: String, name: String, on: Boolean, change: (Boolean) -> Unit) {
    val c = LocalContext.current
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Checkbox, onValueChange = change).heightIn(min = 60.dp),
        Arrangement.spacedBy(14.dp), Alignment.CenterVertically
    ) {
        val icon by produceState<ImageBitmap?>(null, id) {
            value = withContext(Dispatchers.IO) { try { c.packageManager.getApplicationIcon(id).toBitmap(114, 114).asImageBitmap() } catch (_: Exception) { null } }
        }
        Box(Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(if (icon == null) Hairline else Color.Transparent)) {
            icon?.let { Image(it, null, Modifier.fillMaxSize()) }
        }
        Text(name, Modifier.weight(1f), Ink, style = Body)
        Checkbox(on, null, colors = CheckboxDefaults.colors(checkedColor = Green, uncheckedColor = Quiet))
    }
    HorizontalDivider(color = Hairline)
}
