package app.wm.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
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
import androidx.core.content.FileProvider
import app.wm.android.*
import app.wm.android.R
import app.wm.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class Screen { MAIN, SETTINGS, SNI, KEYS, LOG, ABOUT, APPS, PROTOCOL, ADDRESS, SCANNER, LICENSE, UPDATE, SHARE, PSIPHON }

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
internal fun Toggle(title: String, note: String?, on: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().toggleable(on, role = Role.Switch, onValueChange = change).heightIn(min = 64.dp).padding(vertical = 8.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Text(title, color = Ink, style = Body)
            if (note != null) Text(note, color = Quiet, style = Small)
        }
        Switch(on, null, colors = SwitchDefaults.colors(
            checkedTrackColor = Green, uncheckedTrackColor = Color(0xFF6B7672), uncheckedThumbColor = Color.White, uncheckedBorderColor = Color.Transparent
        ))
    }
    HorizontalDivider(color = Hairline)
}

@Composable
private fun UpdateNow(store: Store, found: Update?, open: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf<Int?>(null) }
    if (found != null) return Item(stringResource(R.string.update_there), found.name, stringResource(R.string.open), open)
    Item(stringResource(R.string.update_check), text?.let { stringResource(it) }, if (text == null) stringResource(R.string.check) else null) {
        text = R.string.update_looking
        scope.launch {
            text = withContext(Dispatchers.IO) {
                try { if (Updater.look(c, store) != null) null else R.string.update_none } catch (e: Exception) {
                    Wm.note("Look for a new version: ${e.message}")
                    R.string.update_failed
                }
            }
        }
    }
}

/** The WARP+ key: checked with Cloudflare at once, on the main account; the others get it after a connection. */
@Composable
fun LicenseScreen(store: Store, back: () -> Unit, reconnect: () -> Unit, remove: () -> Unit) {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by rememberSaveable { mutableStateOf("") }
    var has by remember { mutableStateOf(store.license != null) }
    var busy by remember { mutableStateOf(false) }
    var answer by remember { mutableStateOf<Int?>(null) }
    val key = text.trim()
    fun apply() {
        busy = true
        answer = R.string.license_checking
        scope.launch {
            answer = withContext(Dispatchers.IO) {
                val a = store.account
                if (a == null || a.token.isEmpty()) {
                    store.license = key
                    R.string.license_later
                } else try {
                    val reg = Registrar(Env(File(c.applicationInfo.nativeLibraryDir), File(c.noBackupFilesDir, "core"), Wm::note), Cancel())
                    val kind = Wm.socks?.let { reg.setLicenseVia(Registrar.Road("our tunnel", WarpApi.HOST_NEW, Dialers.socks(it)), a.deviceId, a.token, key) }
                        ?: reg.setLicense(a.deviceId, a.token, key)
                    Wm.note("WARP+ key: taken, the account is $kind")
                    store.license = key
                    store.licensed = setOf(a.deviceId)
                    if (kind == "free") R.string.license_free else R.string.license_ok
                } catch (e: Registrar.Refused) {
                    Wm.note("WARP+ key: ${e.message}")
                    if (e.code == 429 || e.code >= 500) R.string.license_unreachable else R.string.license_bad
                } catch (e: Exception) {
                    Wm.note("WARP+ key: ${e.message}")
                    R.string.license_unreachable
                }
            }
            busy = false
            has = store.license != null
            if (answer == R.string.license_ok && Wm.state.value.stage == Stage.ON) reconnect()
        }
    }
    Page(stringResource(R.string.set_license), back, {
        BigButton(stringResource(R.string.license_apply), enabled = !busy && Updates.isLicense(key)) { apply() }
    }) {
        Text(stringResource(R.string.license_text), Modifier.padding(bottom = 12.dp), Ink, style = Body.copy(fontSize = 16.sp))
        if (has) Text(stringResource(R.string.license_have), Modifier.padding(bottom = 12.dp), Green, style = Strong.copy(fontSize = 16.sp))
        OutlinedTextField(
            text, { text = it.take(40); answer = null }, Modifier.fillMaxWidth(), enabled = !busy, textStyle = Body,
            label = { Text(stringResource(R.string.license_label), fontFamily = Onest) }, placeholder = { Text("xxxxxxxx-xxxxxxxx-xxxxxxxx", style = Body, color = Quiet) },
            singleLine = true, shape = RoundedCornerShape(14.dp), isError = answer == R.string.license_bad,
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, false, KeyboardType.Password),
            colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Color.White, unfocusedContainerColor = Color.White, errorContainerColor = Color.White, disabledContainerColor = Color.White)
        )
        answer?.let { Text(stringResource(it), Modifier.padding(top = 12.dp), Ink, style = Body.copy(fontSize = 16.sp)) }
        if (has && !busy) {
            Spacer(Modifier.height(20.dp))
            BigButton(stringResource(R.string.license_remove), outlined = true, onClick = remove)
            Text(stringResource(R.string.license_remove_note), Modifier.padding(top = 8.dp), Quiet, style = Small)
        }
    }
}

@Composable
fun SettingsScreen(store: Store, found: Update?, openUpdate: () -> Unit, account: Boolean, spare: Boolean, go: (Screen) -> Unit, scan: () -> Unit, newAccount: () -> Unit, import: () -> Unit, opera: Boolean, onOpera: (Boolean) -> Unit, psiphon: Boolean, onPsiphon: (Boolean) -> Unit) {
    val c = LocalContext.current
    var ask by rememberSaveable { mutableStateOf(false) }
    Page(stringResource(R.string.settings), { go(Screen.MAIN) }) {
        var autostart by remember { mutableStateOf(store.autostart) }
        if (found != null) Item(stringResource(R.string.update_there), found.name, stringResource(R.string.open), openUpdate)
        Toggle(stringResource(R.string.set_autostart), null, autostart) { autostart = it; store.autostart = it }
        Head(R.string.set_connection)
        Item(stringResource(R.string.set_scan), stringResource(R.string.set_scan_note), stringResource(R.string.set_scan_do), scan)
        Item(stringResource(R.string.set_protocol), value = protocolName(store.protocol)) { go(Screen.PROTOCOL) }
        Item(stringResource(R.string.set_address), value = store.fixed?.toString() ?: stringResource(R.string.auto)) { go(Screen.ADDRESS) }
        Item(stringResource(R.string.set_sni), stringResource(R.string.set_sni_note), sniName(store.sni ?: store.lastWay?.takeIf { !it.awg }?.sni ?: "ozon.ru")) { go(Screen.SNI) }
        Item(stringResource(R.string.set_keys), value = stringResource(if (store.postQuantum) R.string.keys_pq_short else R.string.keys_classic)) { go(Screen.KEYS) }
        Item(stringResource(R.string.set_scanner), stringResource(R.string.set_scanner_note)) { go(Screen.SCANNER) }
        var ipv6 by remember { mutableStateOf(store.ipv6) }
        Toggle(stringResource(R.string.set_ipv6), stringResource(if (ipv6) R.string.set_ipv6_on else R.string.set_ipv6_off), ipv6) {
            ipv6 = it
            store.ipv6 = it
            Wm.send(c, WmService.APPS)
        }
        Item(stringResource(R.string.set_always), stringResource(R.string.set_always_note), stringResource(R.string.open)) {
            try { c.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) } catch (_: Exception) {}
        }
        store.lastWay?.let { w ->
            Text(stringResource(R.string.set_way, "${w.transport}, ${w.endpoint}"), Modifier.padding(top = 12.dp), Quiet, style = Small)
        }
        Head(R.string.set_more)
        Toggle(stringResource(R.string.set_opera), stringResource(R.string.set_opera_note), opera, onOpera)
        Toggle(stringResource(R.string.set_psiphon), stringResource(R.string.set_psiphon_note), psiphon, onPsiphon)
        Item(stringResource(R.string.psi_check), stringResource(R.string.psi_check_note), stringResource(R.string.open)) { go(Screen.PSIPHON) }
        store.psiphonLast?.let { Text(stringResource(R.string.psi_last, it), Modifier.padding(top = 12.dp), Quiet, style = Small) }
        Head(R.string.set_account)
        Item(stringResource(R.string.set_license), value = stringResource(if (store.license == null) R.string.license_none else R.string.license_is)) { go(Screen.LICENSE) }
        Item(stringResource(R.string.set_new_account), stringResource(when { !account -> R.string.set_no_account; spare -> R.string.set_have_both; else -> R.string.set_have_account })) { ask = true }
        Item(stringResource(R.string.set_import), stringResource(R.string.set_import_note), onClick = import)
        Item(stringResource(R.string.set_share), stringResource(R.string.set_share_note)) { go(Screen.SHARE) }
        Head(R.string.set_help)
        Item(stringResource(R.string.set_log)) { go(Screen.LOG) }
        var updates by remember { mutableStateOf(store.checkUpdates) }
        Toggle(stringResource(R.string.set_updates), stringResource(R.string.set_updates_note), updates) { updates = it; store.checkUpdates = it }
        UpdateNow(store, found, openUpdate)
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

/** A log goes out as a file: messengers cut a long text into pieces. */
object LogFile {
    fun send(c: Context, name: String, text: String) = try {
        val f = File(c.cacheDir, "share/$name")
        f.parentFile?.mkdirs()
        f.writeText(text)
        val uri = FileProvider.getUriForFile(c, "app.wm.android.files", f)
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        i.clipData = ClipData.newRawUri(name, uri)
        c.startActivity(Intent.createChooser(i, null))
    } catch (e: Exception) {
        Wm.note("Log: $e")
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
                    LogFile.send(c, "WM-log.txt", log.joinToString("\n"))
                }
            }
        }
    }) {
        Text(stringResource(R.string.log_text), Modifier.padding(bottom = 12.dp), Quiet, style = Small)
        SelectionContainer { Text(log.asReversed().joinToString("\n"), color = Ink, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp) }
    }
}

@Composable
fun AboutScreen(back: () -> Unit) {
    val c = LocalContext.current
    Page(stringResource(R.string.set_about), back, {
        Column(Modifier.padding(top = 16.dp), Arrangement.spacedBy(14.dp)) {
            Text(stringResource(R.string.donate_text), color = Ink, style = Body.copy(fontSize = 16.sp))
            BigButton(stringResource(R.string.donate), outlined = true) { donate(c) }
        }
    }) {
        Text("WM (Warp Masque) ${BuildConfig.VERSION_NAME}", color = Ink, style = Strong)
        Text(stringResource(R.string.about_author), Modifier.padding(top = 4.dp), Ink, style = Body.copy(fontSize = 16.sp))
        Text(stringResource(R.string.about_text), Modifier.padding(vertical = 12.dp), Ink, style = Body.copy(fontSize = 16.sp))
        Text(stringResource(R.string.about_exits), Modifier.padding(bottom = 12.dp), Ink, style = Body.copy(fontSize = 16.sp))
        fun link(url: String): () -> Unit = { try { c.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) } catch (_: Exception) {} }
        Item(stringResource(R.string.about_source), "GitHub", onClick = link("https://github.com/the-martin-sash/WM-android"))
        Item("Trames", stringResource(R.string.about_base), onClick = link("https://github.com/the-martin-sash/Trames"))
        Item(stringResource(R.string.about_terms), "cloudflare.com", onClick = link("https://www.cloudflare.com/application/terms/"))
    }
}
