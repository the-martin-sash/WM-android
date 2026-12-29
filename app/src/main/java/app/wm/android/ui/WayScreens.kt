package app.wm.android.ui

import android.content.Context
import android.net.ConnectivityManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wm.android.R
import app.wm.android.Stage
import app.wm.android.Store
import app.wm.android.Wm
import app.wm.android.net6
import app.wm.core.*
import java.io.File

@Composable
fun protocolName(p: Protocol) = when (p) {
    Protocol.AUTO -> stringResource(R.string.auto)
    Protocol.H3 -> "HTTP/3"
    Protocol.H2 -> "HTTP/2"
    Protocol.AWG -> "AmneziaWG"
}

@Composable
fun ProtocolScreen(store: Store, back: () -> Unit, save: () -> Unit) {
    var pick by rememberSaveable { mutableStateOf(store.protocol) }
    Page(stringResource(R.string.set_protocol), back, {
        BigButton(stringResource(R.string.save_check)) {
            store.protocol = pick
            // an address of the other kind would leave nothing to try
            store.fixed?.let { f -> if (pick != Protocol.AUTO && Awg.isAddress(f.host) != (pick == Protocol.AWG)) store.fixed = null }
            save()
        }
    }) {
        Column(Modifier.selectableGroup()) {
            Choice(stringResource(R.string.auto_long), stringResource(R.string.protocol_auto_note), pick == Protocol.AUTO) { pick = Protocol.AUTO }
            Choice("MASQUE, HTTP/3", stringResource(R.string.protocol_h3_note), pick == Protocol.H3) { pick = Protocol.H3 }
            Choice("MASQUE, HTTP/2", stringResource(R.string.protocol_h2_note), pick == Protocol.H2) { pick = Protocol.H2 }
            Choice("AmneziaWG", stringResource(R.string.protocol_awg_note), pick == Protocol.AWG) { pick = Protocol.AWG }
        }
        val instead = store.fixed?.let { f -> ScanPlan.insteadForHttp2(f.host)?.let { Endpoint(it, f.port) } }
        if (instead != null && pick == Protocol.H2) Text(stringResource(R.string.protocol_no_h2, store.fixed.toString(), instead.toString()), Modifier.padding(top = 16.dp), Ink, style = Body.copy(fontSize = 16.sp))
    }
}

@Composable
fun AddressScreen(store: Store, back: () -> Unit, scanner: () -> Unit, save: () -> Unit) {
    var own by rememberSaveable { mutableStateOf(store.fixed != null) }
    var text by rememberSaveable { mutableStateOf(store.fixed?.toString().orEmpty()) }
    val value = Endpoint.parse(text)
    Page(stringResource(R.string.set_address), back, {
        BigButton(stringResource(R.string.save_check), enabled = !own || value != null) {
            store.fixed = if (own) value else null
            if (own && value != null && store.protocol != Protocol.AUTO && Awg.isAddress(value.host) != (store.protocol == Protocol.AWG))
                store.protocol = Protocol.AUTO
            save()
        }
    }) {
        Column(Modifier.selectableGroup()) {
            Choice(stringResource(R.string.auto_long), stringResource(R.string.address_auto_note), !own) { own = false }
            Choice(stringResource(R.string.address_own), stringResource(R.string.address_own_note), own) { own = true }
        }
        OutlinedTextField(
            text, { text = it.take(60); own = true }, Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp), textStyle = Body,
            label = { Text(stringResource(R.string.address_label), fontFamily = Onest) }, placeholder = { Text("162.159.198.2:443", style = Body, color = Quiet) },
            isError = own && value == null && text.isNotEmpty(), singleLine = true, shape = RoundedCornerShape(14.dp),
            supportingText = { if (own && value == null && text.isNotEmpty()) Text(stringResource(R.string.address_bad), fontFamily = Onest) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
            colors = OutlinedTextFieldDefaults.colors(focusedContainerColor = Color.White, unfocusedContainerColor = Color.White, errorContainerColor = Color.White)
        )
        val instead = value?.let { ScanPlan.insteadForHttp2(it.host) }
        if (own && instead != null && store.protocol == Protocol.H2) Text(stringResource(R.string.address_no_h2, Endpoint(instead, value.port).toString()), Modifier.padding(bottom = 12.dp), Ink, style = Body.copy(fontSize = 16.sp))
        BigButton(stringResource(R.string.address_find), outlined = true, onClick = scanner)
    }
}

/** A scan started by hand; it lives as long as its screen. */
class HandScan(private val app: Context, private val store: Store) {
    private val env = Env(File(app.applicationInfo.nativeLibraryDir), File(app.noBackupFilesDir, "core"), {})
    private var cancel: Cancel? = null
    var running by mutableStateOf(false)
        private set
    var done by mutableIntStateOf(0)
        private set
    var total by mutableIntStateOf(0)
        private set
    var found by mutableStateOf(emptyList<Scanner.Found>())
        private set
    /** A text to show instead of results. */
    var problem by mutableStateOf<Int?>(null)
        private set

    fun start(protocol: Protocol, ports: List<Int>, v6: Boolean) {
        stop()
        val on = Wm.state.value
        // Cloudflare does not take two connections of one key, so beside a
        // working tunnel an account is used that the tunnel does not use
        val masque = if (on.stage == Stage.OFF || on.awg) store.account else store.spare
        val awg = store.awg.takeIf { on.stage == Stage.OFF || !on.awg }
        val cm = app.getSystemService(ConnectivityManager::class.java)
        problem = when {
            v6 && net6(cm.getLinkProperties(cm.activeNetwork)) == Net6.NONE -> R.string.scanner_no_v6
            store.account == null && store.awg == null -> R.string.scanner_no_account
            protocol == Protocol.AWG && awg == null || protocol != Protocol.AWG && masque == null ->
                if (on.stage == Stage.OFF) R.string.scanner_no_account else R.string.scanner_turn_off
            else -> null
        }
        found = emptyList()
        if (problem != null) return
        val plan = store.plan()
        val names = plan.sni?.let { listOf(it) } ?: ScanPlan.DEFAULT_SNI
        val ways = ScanPlan.byHand(protocol, ports, names, plan.mask, v6)
        val c = Cancel()
        cancel = c
        running = true
        done = 0
        total = ways.size
        Wm.note("Scan by hand: $protocol, ports $ports, ${if (v6) "IPv6" else "IPv4"}, ${ways.size} ways")
        Thread({
            fun add(f: Scanner.Found) = synchronized(this) { if (cancel === c) found = (found + f).sortedBy { it.latencyMs } }
            try {
                if (protocol == Protocol.AWG) Awg.scan(env, awg!!, ways, c) { w, ms -> if (cancel === c) done++; if (ms != null) add(Scanner.Found(w, ms)) }
                else Scanner(env, masque!!, store.postQuantum, c, ::add) { p -> if (cancel === c) done = p.done }.check(ways)
            } catch (_: Cancelled) {
            } catch (e: Exception) {
                Wm.note("Scan by hand: ${e.message}")
            }
            if (cancel === c) {
                running = false
                Wm.note("Scan by hand: ${found.size} of ${ways.size} work")
                found.take(10).forEach { Wm.note("  ${it.way.label}: ${it.latencyMs} ms") }
            }
        }, "hand-scan").start()
    }

    fun stop() {
        cancel?.cancel()
        cancel = null
        running = false
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ScannerScreen(store: Store, back: () -> Unit, use: (Way) -> Unit) {
    val c = LocalContext.current
    val scan = remember { HandScan(c.applicationContext, store) }
    DisposableEffect(Unit) { onDispose { scan.stop() } }
    var protocol by rememberSaveable { mutableStateOf(if (store.protocol == Protocol.AUTO) Protocol.H3 else store.protocol) }
    val all = when (protocol) {
        Protocol.AWG -> Awg.PORTS
        Protocol.H2 -> listOf(443)
        else -> ScanPlan.PORTS + ScanPlan.EXTRA_PORTS
    }
    var ports by remember(protocol) { mutableStateOf(if (protocol == Protocol.AWG) all.toSet() else (all.toSet() intersect ScanPlan.PORTS.toSet())) }
    var v6 by rememberSaveable { mutableStateOf(false) }
    var pick by remember { mutableStateOf<Way?>(null) }
    Page(stringResource(R.string.set_scanner), { scan.stop(); back() }, {
        val chosen = pick
        when {
            scan.running && chosen == null -> BigButton(stringResource(R.string.scanner_stop), outlined = true) { scan.stop() }
            chosen != null -> BigButton(stringResource(R.string.scanner_use)) { scan.stop(); use(chosen) }
            else -> BigButton(stringResource(R.string.scanner_start), enabled = ports.isNotEmpty()) { scan.start(protocol, all.filter { it in ports }, v6) }
        }
    }) {
        Text(stringResource(R.string.set_protocol), Modifier.padding(bottom = 8.dp), Ink, style = Strong)
        FlowRow(Modifier.selectableGroup(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
            for (p in listOf(Protocol.H3, Protocol.H2, Protocol.AWG))
                Chip(protocolName(p), protocol == p, Modifier.selectable(protocol == p, !scan.running, Role.RadioButton) { protocol = p })
        }
        Text(stringResource(R.string.scanner_family), Modifier.padding(top = 16.dp, bottom = 8.dp), Ink, style = Strong)
        FlowRow(Modifier.selectableGroup(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
            for (f in listOf(false, true))
                Chip(if (f) "IPv6" else "IPv4", v6 == f, Modifier.selectable(v6 == f, !scan.running, Role.RadioButton) { v6 = f })
        }
        Text(stringResource(R.string.scanner_ports), Modifier.padding(top = 16.dp, bottom = 8.dp), Ink, style = Strong)
        FlowRow(Modifier, Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp)) {
            for (p in all)
                Chip(p.toString(), p in ports, Modifier.toggleable(p in ports, !scan.running, Role.Checkbox) { ports = if (it) ports + p else ports - p })
        }
        val note = when {
            scan.problem != null -> stringResource(scan.problem!!)
            scan.running -> stringResource(R.string.scan_text, scan.done, scan.total, scan.found.size)
            scan.total > 0 && scan.found.isEmpty() -> stringResource(R.string.scanner_nothing)
            scan.total > 0 -> stringResource(R.string.scanner_done, scan.found.size, scan.total)
            else -> stringResource(R.string.scanner_text)
        }
        Text(note, Modifier.padding(top = 16.dp, bottom = 4.dp), Quiet, style = Body.copy(fontSize = 16.sp))
        if (scan.running) LinearProgressIndicator(
            { if (scan.total == 0) 0f else scan.done.toFloat() / scan.total }, Modifier.fillMaxWidth().padding(vertical = 8.dp), color = Green, trackColor = Hairline
        )
        // the rest is slower and would only make the list long
        Column(Modifier.selectableGroup()) {
            scan.found.take(30).forEach { f ->
                Row(
                    Modifier.fillMaxWidth().selectable(pick == f.way, role = Role.RadioButton) { pick = f.way }.heightIn(min = 60.dp).padding(vertical = 8.dp),
                    Arrangement.spacedBy(14.dp), Alignment.CenterVertically
                ) {
                    RadioButton(pick == f.way, null, colors = RadioButtonDefaults.colors(selectedColor = Green, unselectedColor = Quiet))
                    Column(Modifier.weight(1f)) {
                        Text(f.way.endpoint, color = Ink, style = Body)
                        if (!f.way.awg) Text(f.way.sni.ifEmpty { "Cloudflare" }, color = Quiet, style = Small)
                    }
                    Text(stringResource(R.string.ms, f.latencyMs), color = Green, style = Strong.copy(fontSize = 16.sp))
                }
                HorizontalDivider(color = Hairline)
            }
        }
    }
}

@Composable
private fun Chip(text: String, on: Boolean, modifier: Modifier) = Box(
    Modifier.clip(RoundedCornerShape(24.dp)).then(modifier).background(if (on) Ink else Color.Transparent)
        .border(2.dp, Ink, RoundedCornerShape(24.dp)).heightIn(min = 48.dp).padding(horizontal = 18.dp), Alignment.Center
) { Text(text, color = if (on) Color.White else Ink, style = Strong.copy(fontSize = 16.sp)) }
