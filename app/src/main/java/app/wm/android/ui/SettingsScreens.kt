package app.wm.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wm.android.*
import app.wm.android.R
import app.wm.core.Net

enum class Screen { MAIN, SETTINGS, SNI, KEYS, LOG, ABOUT, LICENSES, APPS, PROTOCOL, ADDRESS, SCANNER }

@Composable
internal fun Page(title: String, back: () -> Unit, bottom: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().background(Paper).systemBarsPadding().imePadding().padding(horizontal = 28.dp)) {
        IconButton(back, Modifier.padding(top = 8.dp).offset(x = (-12).dp).size(48.dp)) {
            Icon(painterResource(R.drawable.ic_back), stringResource(R.string.back), Modifier.size(26.dp), Ink)
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            Text(title, Modifier.padding(top = 8.dp, bottom = 12.dp).semantics { heading() }, Ink, style = Heading)
            content()
            Spacer(Modifier.height(24.dp))
        }
        Box(Modifier.padding(bottom = 20.dp)) { bottom() }
    }
}

@Composable
private fun Head(id: Int) = Text(stringResource(id), Modifier.padding(top = 28.dp, bottom = 4.dp).semantics { heading() }, Ink, style = Section)

@Composable
private fun Item(title: String, note: String? = null, value: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 64.dp).padding(vertical = 8.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Text(title, color = Ink, style = Body)
            if (note != null) Text(note, color = Quiet, style = Small)
        }
        if (value != null) Text(value, color = Green, style = Strong.copy(fontSize = 16.sp))
    }
    HorizontalDivider(color = Hairline)
}

@Composable
fun SettingsScreen(store: Store, account: Boolean, spare: Boolean, go: (Screen) -> Unit, scan: () -> Unit, newAccount: () -> Unit, import: () -> Unit) {
    val c = LocalContext.current
    var ask by rememberSaveable { mutableStateOf(false) }
    Page(stringResource(R.string.settings), { go(Screen.MAIN) }) {
        Head(R.string.set_connection)
        Item(stringResource(R.string.set_scan), stringResource(R.string.set_scan_note), stringResource(R.string.set_scan_do), scan)
        Item(stringResource(R.string.set_protocol), value = protocolName(store.protocol)) { go(Screen.PROTOCOL) }
        Item(stringResource(R.string.set_address), value = store.fixed?.toString() ?: stringResource(R.string.auto)) { go(Screen.ADDRESS) }
        Item(stringResource(R.string.set_sni), stringResource(R.string.set_sni_note), sniName(store.sni ?: store.lastWay?.sni ?: "ozon.ru")) { go(Screen.SNI) }
        Item(stringResource(R.string.set_keys), value = stringResource(if (store.postQuantum) R.string.keys_pq_short else R.string.keys_classic)) { go(Screen.KEYS) }
        Item(stringResource(R.string.set_scanner), stringResource(R.string.set_scanner_note)) { go(Screen.SCANNER) }
        Item(stringResource(R.string.set_always), stringResource(R.string.set_always_note), stringResource(R.string.open)) {
            try { c.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) } catch (_: Exception) {}
        }
        store.lastWay?.let { w ->
            Text(stringResource(R.string.set_way, "${w.transport}, ${w.endpoint}"), Modifier.padding(top = 12.dp), Quiet, style = Small)
        }
        Head(R.string.set_account)
        Item(stringResource(R.string.set_new_account), stringResource(when { !account -> R.string.set_no_account; spare -> R.string.set_have_both; else -> R.string.set_have_account })) { ask = true }
        Item(stringResource(R.string.set_import), stringResource(R.string.set_import_note), onClick = import)
        Head(R.string.set_help)
        Item(stringResource(R.string.set_log)) { go(Screen.LOG) }
        Item(stringResource(R.string.set_about)) { go(Screen.ABOUT) }
    }
    if (ask) AlertDialog(
        onDismissRequest = { ask = false },
        confirmButton = { TextButton({ ask = false; newAccount() }) { Text(stringResource(R.string.create), style = Strong) } },
        dismissButton = { TextButton({ ask = false }) { Text(stringResource(R.string.do_cancel), style = Strong) } },
        title = { Text(stringResource(R.string.new_account_title), style = Section) },
        text = { Text(stringResource(R.string.new_account_text), style = Body) },
        containerColor = Color.White
    )
}

@Composable
private fun sniName(sni: String) = sni.ifEmpty { "Cloudflare" }

@Composable
internal fun Choice(title: String, note: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton, onClick = onClick).heightIn(min = 68.dp).padding(vertical = 10.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically
    ) {
        RadioButton(selected, null, colors = RadioButtonDefaults.colors(selectedColor = Green, unselectedColor = Quiet))
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Text(title, color = Ink, style = Body)
            Text(note, color = Quiet, style = Small)
        }
    }
    HorizontalDivider(color = Hairline)
}

@Composable
fun SniScreen(store: Store, back: () -> Unit, save: () -> Unit) {
    val own = "own"
    val auto = "auto"
    val saved = store.sni
    var pick by rememberSaveable { mutableStateOf(when (saved) { null -> auto; "ozon.ru", "wb.ru", "" -> saved; else -> own }) }
    var text by rememberSaveable { mutableStateOf(if (pick == own) saved.orEmpty() else "") }
    val clean = text.trim().lowercase()
    val good = pick != own || Net.isDomain(clean)
    Page(stringResource(R.string.set_sni), back, {
        BigButton(stringResource(R.string.save_check), enabled = good) {
            store.sni = when (pick) { auto -> null; own -> clean; else -> pick }
            save()
        }
    }) {
        Text(stringResource(R.string.sni_text), Modifier.padding(bottom = 8.dp), Ink, style = Body.copy(fontSize = 16.sp))
        Column(Modifier.selectableGroup()) {
            Choice(stringResource(R.string.sni_auto), stringResource(R.string.sni_auto_note), pick == auto) { pick = auto }
            Choice("ozon.ru", stringResource(R.string.sni_ozon_note), pick == "ozon.ru") { pick = "ozon.ru" }
            Choice("wb.ru", stringResource(R.string.sni_wb_note), pick == "wb.ru") { pick = "wb.ru" }
            Choice(stringResource(R.string.sni_cf), stringResource(R.string.sni_cf_note), pick == "") { pick = "" }
            Choice(stringResource(R.string.sni_own), stringResource(R.string.sni_own_note), pick == own) { pick = own }
        }
        OutlinedTextField(
            text, { text = it.take(253); pick = own }, Modifier.fillMaxWidth().padding(top = 20.dp), textStyle = Body,
            label = { Text(stringResource(R.string.sni_own_label), fontFamily = Onest) }, placeholder = { Text("example.ru", style = Body, color = Quiet) },
            isError = !good && clean.isNotEmpty(), singleLine = true, shape = RoundedCornerShape(14.dp),
            supportingText = { if (!good && clean.isNotEmpty()) Text(stringResource(R.string.sni_bad), fontFamily = Onest) },
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, false, KeyboardType.Uri),
            colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Color.White, unfocusedContainerColor = Color.White, errorContainerColor = Color.White)
        )
    }
}

@Composable
fun KeysScreen(store: Store, back: () -> Unit, save: () -> Unit) {
    var pq by rememberSaveable { mutableStateOf(store.postQuantum) }
    Page(stringResource(R.string.set_keys), back, { BigButton(stringResource(R.string.save_check)) { store.postQuantum = pq; save() } }) {
        Text(stringResource(R.string.keys_text), Modifier.padding(bottom = 8.dp), Ink, style = Body.copy(fontSize = 16.sp))
        Column(Modifier.selectableGroup()) {
            Choice(stringResource(R.string.keys_classic), stringResource(R.string.keys_classic_note), !pq) { pq = false }
            Choice(stringResource(R.string.keys_pq), stringResource(R.string.keys_pq_note), pq) { pq = true }
        }
    }
}

@Composable
fun LogScreen(back: () -> Unit) {
    val c = LocalContext.current
    val log by Wm.log.collectAsState()
    Page(stringResource(R.string.set_log), back, {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.weight(1f)) {
                BigButton(stringResource(R.string.copy), outlined = true) {
                    c.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("WM", log.joinToString("\n")))
                }
            }
            Box(Modifier.weight(1f)) {
                BigButton(stringResource(R.string.share)) {
                    c.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, log.joinToString("\n")), null))
                }
            }
        }
    }) {
        Text(stringResource(R.string.log_text), Modifier.padding(bottom = 12.dp), Quiet, style = Small)
        SelectionContainer { Text(log.asReversed().joinToString("\n"), color = Ink, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp) }
    }
}

@Composable
fun AboutScreen(back: () -> Unit, licenses: () -> Unit) {
    val c = LocalContext.current
    Page(stringResource(R.string.set_about), back) {
        Text("WM (Warp Masque) ${BuildConfig.VERSION_NAME}", color = Ink, style = Strong)
        Text(stringResource(R.string.about_text), Modifier.padding(vertical = 12.dp), Ink, style = Body.copy(fontSize = 16.sp))
        fun link(url: String): () -> Unit = { try { c.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } catch (_: Exception) {} }
        Item(stringResource(R.string.about_source), "AGPL-3.0", onClick = link("https://github.com/the-martin-sash/WM-android"))
        Item("Trames, SlipNet", stringResource(R.string.about_base), onClick = link("https://github.com/the-martin-sash/Trames"))
        Item("usque", stringResource(R.string.about_usque), onClick = link("https://github.com/Diniboy1123/usque"))
        Item("amneziawg-go", stringResource(R.string.about_awg), onClick = link("https://github.com/amnezia-vpn/amneziawg-go"))
        Item("hev-socks5-tunnel", stringResource(R.string.about_hev), onClick = link("https://github.com/heiher/hev-socks5-tunnel"))
        Item("opera-proxy", stringResource(R.string.about_opera), onClick = link("https://github.com/Alexey71/opera-proxy"))
        Item("Onest", stringResource(R.string.about_onest), onClick = link("https://github.com/simpals/onest"))
        Item(stringResource(R.string.about_licenses), onClick = licenses)
        Item(stringResource(R.string.about_terms), "cloudflare.com", onClick = link("https://www.cloudflare.com/application/terms/"))
    }
}

@Composable
fun LicensesScreen(back: () -> Unit) {
    val c = LocalContext.current
    var name by rememberSaveable { mutableStateOf<String?>(null) }
    val files = remember { c.assets.list("")!!.filter { it.endsWith(".txt") } }
    val shown = name
    Page(shown?.removeSuffix(".txt") ?: stringResource(R.string.about_licenses), { if (shown != null) name = null else back() }) {
        if (shown == null) files.forEach { Item(it.removeSuffix(".txt")) { name = it } }
        else Text(remember(shown) { c.assets.open(shown).bufferedReader().use { it.readText() } }, color = Ink, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
    }
}
