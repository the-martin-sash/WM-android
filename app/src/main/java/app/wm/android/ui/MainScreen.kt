package app.wm.android.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wm.android.R
import app.wm.android.Stage
import app.wm.android.UiState
import app.wm.android.WmService
import app.wm.android.Wm
import app.wm.core.Exit
import kotlinx.coroutines.delay

private const val TERMS = "https://www.cloudflare.com/application/terms/"

@Composable
fun MainScreen(
    s: UiState, firstRun: Boolean, apps: String, pause: Boolean, update: String?, onUpdate: () -> Unit,
    onPress: () -> Unit, onSettings: () -> Unit, onImport: () -> Unit, onApps: () -> Unit, onPause: (Boolean) -> Unit, onAuto: () -> Unit,
    exit: Exit, spare: List<Exit>, countryOf: (Exit) -> String?, onCountry: (Exit, String?) -> Unit, onHelp: () -> Unit, onTor: () -> Unit, onExit: (Exit) -> Unit, onDonate: () -> Unit
) {
    val on = s.stage == Stage.ON
    val back by animateColorAsState(
        when (s.stage) {
            Stage.ON -> Green
            Stage.SCAN, Stage.TRY, Stage.AGAIN, Stage.NOEXIT -> Amber
            Stage.FAIL -> Coral
            else -> Paper
        }, tween(300), label = "back"
    )
    val ink = if (on) Color.White else Ink
    val disc = if (s.stage == Stage.OFF) Ink else Color.White
    val mark = when (s.stage) { Stage.OFF -> Color.White; Stage.ON -> Green; else -> Ink }

    BoxWithConstraints(Modifier.fillMaxSize().background(back).systemBarsPadding()) {
        val full = maxHeight
        // a large font on a small screen: the page scrolls instead of being cut
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).heightIn(min = full), Arrangement.SpaceBetween, Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp, start = 28.dp, end = 16.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    if (update != null) Text(
                        stringResource(R.string.update_out, update), Modifier.clickable(role = Role.Button, onClick = onUpdate).heightIn(min = 48.dp).wrapContentHeight(),
                        ink, style = Strong.copy(fontSize = 16.sp, textDecoration = TextDecoration.Underline)
                    ) else Text(
                        stringResource(R.string.donate_short), Modifier.clip(RoundedCornerShape(24.dp)).border(2.dp, ink, RoundedCornerShape(24.dp))
                            .clickable(role = Role.Button, onClick = onDonate).heightIn(min = 48.dp).padding(horizontal = 20.dp).wrapContentHeight(),
                        ink, style = Strong.copy(fontSize = 16.sp)
                    )
                }
                IconButton(onHelp, Modifier.size(48.dp)) {
                    Icon(painterResource(R.drawable.ic_help), stringResource(R.string.help), Modifier.size(26.dp), ink)
                }
                IconButton(onSettings, Modifier.size(48.dp)) {
                    Icon(painterResource(R.drawable.ic_settings), stringResource(R.string.settings), Modifier.size(26.dp), ink)
                }
            }
            Column(
                Modifier.padding(horizontal = 28.dp).fillMaxWidth().heightIn(min = 130.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
                Arrangement.spacedBy(12.dp, Alignment.Bottom), Alignment.CenterHorizontally
            ) {
                val (title, text) = words(s)
                Text(title, color = ink, style = Title, textAlign = TextAlign.Center)
                Text(text, color = ink, style = Body, textAlign = TextAlign.Center)
            }
            LogoButton(s.stage, disc, mark, (full - 588.dp).coerceIn(150.dp, 240.dp), onPress)
            Column(
                Modifier.padding(horizontal = 28.dp).fillMaxWidth().heightIn(min = 214.dp),
                Arrangement.spacedBy(14.dp, Alignment.Bottom), Alignment.CenterHorizontally
            ) {
                Below(s, ink, firstRun, onImport, onAuto, onTor) { onExit(Exit.CLOUDFLARE) }
                // not before the first connection: that one needs no choice
                if (s.stage == Stage.ON || s.stage == Stage.OFF && (!firstRun || spare.isNotEmpty())) ExitSwitch(exit, spare, s.country, countryOf(exit), { onCountry(exit, it) }, ink, back, onExit)
            }
            Column(Modifier.padding(horizontal = 28.dp).padding(top = 8.dp, bottom = 12.dp)) {
                Link(stringResource(R.string.apps), apps, ink, onApps)
                Row(
                    Modifier.fillMaxWidth().toggleable(pause, role = Role.Switch, onValueChange = onPause).heightIn(min = 56.dp),
                    Arrangement.spacedBy(16.dp), Alignment.CenterVertically
                ) {
                    TwoLines(stringResource(R.string.pause), stringResource(if (pause) R.string.pause_on else R.string.pause_off), ink)
                    Box(
                        Modifier.size(54.dp, 32.dp).clip(RoundedCornerShape(16.dp)).background(if (pause) ink else Color.Transparent)
                            .border(2.dp, ink, RoundedCornerShape(16.dp)).padding(5.dp),
                        if (pause) Alignment.CenterEnd else Alignment.CenterStart
                    ) { Box(Modifier.size(22.dp).clip(CircleShape).background(if (pause) back else ink)) }
                }
            }
        }
    }
}

@Composable
private fun Link(title: String, note: String, ink: Color, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp),
    Arrangement.spacedBy(16.dp), Alignment.CenterVertically
) {
    TwoLines(title, note, ink)
    Icon(painterResource(R.drawable.ic_next), null, Modifier.size(24.dp), ink)
}

@Composable
private fun RowScope.TwoLines(title: String, note: String, ink: Color) = Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
    Text(title, color = ink, style = Strong)
    Text(note, color = ink, style = Small)
}

/** AGAIN on mobile data that lets nothing through. */
private val UiState.mobileHint get() = (hint || stuck) && cellular && spare == null

private val UiState.spareFailed get() = if (spare == Exit.TOR) R.string.fail_tor else R.string.fail_psiphon

@Composable
private fun words(s: UiState): Pair<String, String> = when (s.stage) {
    Stage.OFF -> stringResource(R.string.off) to stringResource(if (s.revoked) R.string.off_revoked else R.string.off_text)
    Stage.SCAN -> stringResource(R.string.scan) to stringResource(R.string.scan_text, s.done, s.total, s.working)
    Stage.TRY -> stringResource(R.string.trying) to if (s.exiting) stringResource(R.string.try_exit)
        else if (s.spare != null) stringResource(if (s.spare == Exit.TOR) R.string.try_tor else R.string.try_psiphon)
        else if (s.stuck) stringResource(R.string.try_stuck)
        else if (s.known) stringResource(R.string.try_known) else when (s.attempt) {
        0 -> stringResource(R.string.try_account)
        1 -> stringResource(if (s.awg) R.string.try_awg else R.string.try_first)
        2 -> stringResource(R.string.try_second)
        else -> stringResource(R.string.try_next, s.attempt)
    }
    Stage.ON -> stringResource(R.string.on) to stringResource(when { s.awg -> if (s.manual) R.string.on_awg_manual else R.string.on_awg; s.classicInstead -> R.string.on_classic; else -> R.string.on_text })
    Stage.AGAIN -> stringResource(R.string.again) to (if (s.mobileHint) stringResource(R.string.again_stuck) + " " else if (s.spare != null && s.hint) stringResource(s.spareFailed) + ". " else "") +
        stringResource(if (s.direct) R.string.again_direct else R.string.again_paused)
    Stage.FAIL -> stringResource(R.string.fail) to stringResource(
        when { s.spare != null -> s.spareFailed; s.noAccount -> R.string.fail_account; s.manual -> R.string.fail_manual; s.cellular -> R.string.fail_mobile; else -> R.string.fail_other }
    )
    Stage.NOEXIT -> stringResource(R.string.noexit) to stringResource(if (s.paused) R.string.noexit_paused else if (s.direct) R.string.again_direct else R.string.noexit_text)
    Stage.NONET -> stringResource(R.string.nonet) to stringResource(if (s.hint) R.string.nonet_back else R.string.nonet_text)
    Stage.WIFI -> stringResource(R.string.wifi) to stringResource(R.string.wifi_text)
}

@Composable
private fun LogoButton(stage: Stage, disc: Color, mark: Color, side: androidx.compose.ui.unit.Dp, onPress: () -> Unit) {
    val moving = animationsOn()
    val reach = remember { Animatable(1f) }
    LaunchedEffect(stage) {
        if (stage == Stage.ON && moving) {
            reach.snapTo(.55f)
            reach.animateTo(1f, tween(700, 250, CubicBezierEasing(.2f, .8f, .2f, 1f)))
        } else reach.snapTo(1f)
    }
    val label = stringResource(
        when (stage) { Stage.OFF -> R.string.do_connect; Stage.ON -> R.string.turn_off; else -> R.string.do_cancel }
    )
    Box(
        Modifier.fillMaxWidth().padding(vertical = 20.dp).drawBehind {
            if (stage == Stage.ON) {
                // the line of the logo goes on to both edges of the screen
                val half = size.width / 2 * reach.value
                drawLine(Color.White, Offset(center.x - half, center.y), Offset(center.x + half, center.y), side.toPx() * 8 / 240)
            }
        }, Alignment.Center
    ) {
        Box(
            Modifier.size(side).clip(RoundedCornerShape(side * 64 / 240)).background(disc)
                .clickable(onClickLabel = label, role = Role.Button, onClick = onPress)
                .semantics { contentDescription = label }
        ) { Logo(stage, mark, Modifier.fillMaxSize()) }
    }
}

@Composable
private fun ColumnScope.Below(s: UiState, ink: Color, firstRun: Boolean, onImport: () -> Unit, onAuto: () -> Unit, onTor: () -> Unit, onCloudflare: () -> Unit) {
    val c = LocalContext.current
    @Composable fun line(id: Int) = Text(stringResource(id), color = ink, style = Body.copy(fontSize = 16.sp), textAlign = TextAlign.Center)
    fun open(i: Intent) = try { c.startActivity(i) } catch (_: Exception) {
        try { c.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) } catch (_: Exception) {}
    }
    @Composable fun openMobile() = BigButton(stringResource(R.string.open_mobile)) {
        open(if (Build.VERSION.SDK_INT >= 29) Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(Settings.ACTION_DATA_ROAMING_SETTINGS))
    }
    @Composable fun mobileHint(id: Int) {
        line(id)
        openMobile()
    }
    @Composable fun spareHint() {
        line(if (s.spare == Exit.TOR) R.string.fail_tor_hint else R.string.fail_psiphon_hint)
        BigButton(stringResource(R.string.noexit_cloudflare)) { onCloudflare() }
    }
    when (s.stage) {
        Stage.OFF -> if (firstRun) {
            val whole = stringResource(R.string.first_run)
            val link = stringResource(R.string.first_run_link)
            Text(buildAnnotatedString {
                append(whole)
                val at = whole.indexOf(link)
                if (at >= 0) addLink(LinkAnnotation.Url(TERMS, TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))), at, at + link.length)
            }, color = ink, style = Body.copy(fontSize = 15.sp, lineHeight = 22.sp), textAlign = TextAlign.Center)
        }
        Stage.SCAN -> {
            line(R.string.scan_note)
            BigButton(stringResource(R.string.scan_take), outlined = true, enabled = s.working > 0) { Wm.send(c, WmService.ENOUGH) }
        }
        Stage.TRY -> if (s.stuck) mobileHint(R.string.stuck_hint) else {
            if (s.since != 0L) Timer(s.since, ink)
            line(R.string.press_cancel)
        }
        Stage.NONET -> if (s.hint) openMobile() else line(R.string.press_cancel)
        Stage.NOEXIT -> {
            line(R.string.noexit_hint)
            BigButton(stringResource(R.string.noexit_cloudflare)) { onCloudflare() }
        }
        Stage.AGAIN -> if (s.mobileHint) mobileHint(R.string.stuck_hint) else if (s.spare != null && s.hint) spareHint() else line(R.string.press_cancel)
        Stage.ON -> {
            Timer(s.since, ink)
            line(R.string.press_off)
        }
        Stage.WIFI -> BigButton(stringResource(R.string.wifi_open)) {
            // Any plain page is turned into the sign-in page. While the tunnel is being
            // restored the browser has no internet: Android's Wi-Fi settings have the page too
            open(if (s.paused) Intent(Settings.ACTION_WIFI_SETTINGS) else Intent(Intent.ACTION_VIEW, Uri.parse("http://neverssl.com/")))
        }
        Stage.FAIL -> when {
            s.spare != null -> spareHint()
            s.noAccount -> {
                line(R.string.fail_account_hint)
                BigButton(stringResource(R.string.set_import)) { onImport() }
            }
            s.manual -> {
                line(R.string.fail_manual_hint)
                BigButton(stringResource(R.string.back_to_auto)) { onAuto() }
            }
            s.cellular -> mobileHint(R.string.fail_mobile_hint)
            else -> line(R.string.fail_other_hint)
        }
    }
    if (s.offerTor) {
        line(R.string.tor_offer)
        BigButton(stringResource(R.string.tor_offer_do), outlined = true, onClick = onTor)
    }
}

@Composable
private fun Timer(since: Long, ink: Color) {
    var now by remember(since) { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(since) { while (true) { now = SystemClock.elapsedRealtime(); delay(1000 - (now - since) % 1000) } }
    val s = (now - since).coerceAtLeast(0) / 1000
    Text(
        "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60), color = ink,
        style = Body.copy(fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Medium, fontFeatureSettings = "tnum"),
        modifier = Modifier.clearAndSetSemantics {}
    )
}
