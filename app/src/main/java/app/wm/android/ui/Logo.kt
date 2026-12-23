package app.wm.android.ui

import android.animation.ValueAnimator
import android.os.Build
import android.provider.Settings
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.platform.LocalContext
import app.wm.android.Stage

private fun path(vararg p: Float) = Path().apply {
    moveTo(p[0], p[1])
    for (i in 2 until p.size step 2) lineTo(p[i], p[i + 1])
}

private val W = path(48f, 32f, 94f, 110f, 120f, 70f, 146f, 110f, 192f, 32f)
private val M = path(48f, 208f, 94f, 130f, 120f, 170f, 146f, 130f, 192f, 208f)
/** M walked from the right: the way back of the pulse. */
private val M_BACK = path(192f, 208f, 146f, 130f, 120f, 170f, 94f, 130f, 48f, 208f)
private val LETTER = Stroke(15f, cap = StrokeCap.Round, join = StrokeJoin.Round)
private const val RUN = .34f

@Composable
fun animationsOn(): Boolean {
    val c = LocalContext.current
    return remember {
        if (Build.VERSION.SDK_INT >= 26) ValueAnimator.areAnimatorsEnabled()
        else Settings.Global.getFloat(c.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) != 0f
    }
}

/**
 * The logo as the state: the request runs along W, over the line and back
 * along M; connected, both letters stand on the line.
 */
@Composable
fun Logo(stage: Stage, color: Color, modifier: Modifier) {
    val moving = animationsOn()
    val busy = stage == Stage.SCAN || stage == Stage.TRY || stage == Stage.AGAIN
    val time = if (busy && moving) {
        rememberInfiniteTransition(label = "pulse").animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = LinearEasing)), label = "t")
    } else remember { mutableFloatStateOf(-1f) }
    val snap = remember { Animatable(0f) }
    LaunchedEffect(stage) {
        if (stage == Stage.ON && moving) {
            snap.snapTo(1f)
            snap.animateTo(0f, tween(450, easing = CubicBezierEasing(.3f, 1.5f, .5f, 1f)))
        } else snap.snapTo(0f)
    }
    val measure = remember { PathMeasure() }
    Canvas(modifier) {
        val k = size.width / 240f
        withTransform({ scale(k, k, Offset.Zero) }) {
            fun letter(p: Path, dy: Float = 0f, alpha: Float = 1f) = translate(0f, dy) { drawPath(p, color, alpha, LETTER) }
            fun line(from: Float, to: Float, cap: StrokeCap = StrokeCap.Round) =
                drawLine(color, Offset(from, 120f), Offset(to, 120f), 8f, cap)
            /** The pulse on [p]; [t] 0..1 from before its start to past its end. */
            fun pulse(p: Path, t: Float) {
                if (t < 0f || t > 1f) return
                measure.setPath(p, false)
                val start = -.38f + 1.46f * t
                val out = Path()
                val a = start.coerceAtLeast(0f) * measure.length
                val b = (start + RUN).coerceAtMost(1f) * measure.length
                if (b > a && measure.getSegment(a, b, out, true)) drawPath(out, color, style = LETTER)
            }
            val t = time.value
            when (stage) {
                Stage.OFF -> { letter(W, -9f); line(28f, 212f); letter(M, 9f) }
                Stage.SCAN, Stage.TRY -> {
                    letter(W, alpha = .2f); letter(M, alpha = .2f); line(28f, 212f)
                    pulse(W, t * 2); pulse(M_BACK, t * 2 - 1)
                }
                Stage.AGAIN -> {
                    letter(W); line(28f, 212f); letter(M, alpha = .2f)
                    pulse(M_BACK, t * 2 - 1)
                }
                Stage.ON -> {
                    letter(W, -14f * snap.value); line(0f, 240f, StrokeCap.Butt); letter(M, 14f * snap.value)
                }
                else -> { letter(W); line(28f, 84f); line(156f, 212f); letter(M, 9f, .2f) }
            }
        }
    }
}
