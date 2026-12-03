package com.enmusic.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private const val MicBody = "M9 6a3 3 0 0 1 6 0v6a3 3 0 0 1 -6 0z"
private const val MicStem = "M5 11a7 7 0 0 0 14 0M12 18v3"

private val GlassBg = Color(0xD1222028)
private val GlassLine = Color(0x17FFFFFF)

@Composable
private fun Modifier.ctlTap(onClick: () -> Unit): Modifier =
    this.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)

@Composable
private fun TranslateIcon() {
    val tm = rememberTextMeasurer()
    Canvas(Modifier.size(22.dp)) {
        val s = size.width / 24f
        val st = TextStyle(color = Color.White, fontSize = (12f * s).toSp(), fontWeight = FontWeight.ExtraBold)
        val a = tm.measure("文", st)
        drawText(a, topLeft = Offset(1f * s, 12f * s - a.firstBaseline))
        val b = tm.measure("A", st)
        drawText(b, topLeft = Offset(11.5f * s, 21.5f * s - b.firstBaseline))
    }
}

@Composable
private fun PulseRing() {
    val tr = rememberInfiniteTransition(label = "pulse")
    val ph by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = LinearOutSlowInEasing)), label = "ph")
    Canvas(Modifier.fillMaxSize()) {
        drawCircle(
            Color(0xFFAAB4FF).copy(alpha = 0.6f * (1f - ph)),
            radius = size.minDimension / 2f + 18.dp.toPx() * ph
        )
    }
}

@Composable
private fun MicButton(pulse: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.size(40.dp)) {
        if (pulse) PulseRing()
        Box(
            Modifier
                .fillMaxSize()
                .clip(CircleShape)
                .background(GlassBg)
                .border(1.dp, GlassLine, CircleShape)
                .ctlTap(onClick),
            contentAlignment = Alignment.Center
        ) {
            SvgIcon(listOf(MicBody, MicStem), 22.dp, Color(0xFFD8DBFF), stroke = 2f, fillPaths = listOf(MicBody))
        }
    }
}

@Composable
private fun PrepPill() {
    val tr = rememberInfiniteTransition(label = "prep")
    val ph by tr.animateFloat(0f, 1f, infiniteRepeatable(tween(1150, easing = LinearEasing)), label = "ph")
    val dots = ".".repeat((ph * 4).toInt().coerceAtMost(3))
    val x = (1f - ph) * 220f - 60f
    val shape = RoundedCornerShape(15.dp)
    Box(
        Modifier
            .height(30.dp)
            .clip(shape)
            .background(Color(0x73141422))
            .border(1.dp, Color(0x24FFFFFF), shape)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            "Готовим$dots",
            style = TextStyle(
                brush = Brush.horizontalGradient(
                    listOf(Color(0x47FFFFFF), Color.White, Color(0x47FFFFFF)),
                    startX = x,
                    endX = x + 200f
                ),
                fontSize = 14.sp,
                fontWeight = FontWeight.ExtraBold
            ),
            maxLines = 1,
            softWrap = false
        )
    }
}

/**
 * Ряд над полосой прогресса на странице текста: переводчик слева, микрофон справа.
 * trShown / micShown: false болса түйме жасырылады (орны сақталады, басқанда әрекет етпейді).
 */
@Composable
fun LyricsToolRow(
    trOn: Boolean,
    micMode: Int,
    trShown: Boolean = true,
    micShown: Boolean = true,
    onTr: () -> Unit,
    onMic: () -> Unit,
    onVocalOff: () -> Unit
) {
    val trA by animateFloatAsState(if (trShown) 1f else 0f, tween(350), label = "trA")
    val micA by animateFloatAsState(if (micShown) 1f else 0f, tween(350), label = "micA")
    Box(Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 4.dp)) {
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .size(40.dp)
                .graphicsLayer { alpha = trA }
                .clip(CircleShape)
                .background(if (trOn) Color(0x47FFFFFF) else GlassBg)
                .border(1.dp, GlassLine, CircleShape)
                .then(if (trShown) Modifier.ctlTap(onTr) else Modifier),
            contentAlignment = Alignment.Center
        ) {
            TranslateIcon()
        }
        Box(Modifier.matchParentSize().graphicsLayer { alpha = micA }) {
            Box(Modifier.align(Alignment.CenterEnd).size(width = 52.dp, height = 40.dp)) {
                if (micMode != 2) MicButton(micMode == 1, Modifier.padding(start = 6.dp), if (micShown) onMic else ({}))
            }
            if (micMode == 1) {
                Box(Modifier.align(Alignment.CenterEnd).padding(end = 56.dp)) { PrepPill() }
            }
            if (micMode == 2) {
                BasicText(
                    "Вокал ✕",
                    style = TextStyle(color = Color(0x8CFFFFFF), fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 60.dp, bottom = 10.dp)
                        .ctlTap(if (micShown) onVocalOff else ({}))
                )
            }
        }
    }
}

private fun DrawScope.drawMic(body: Path, stem: Path, color: Color, x: Float, y: Float) {
    val d = density
    withTransform({
        translate(x, y)
        scale(d, d, Offset.Zero)
    }) {
        drawPath(body, color, style = Fill)
        drawPath(body, color, style = Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPath(stem, color, style = Stroke(width = 2f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/** Вертикальный ползунок уровня вокала 52x132, заливка растёт снизу. */
@Composable
fun VocalSlider(value: Float, onChange: (Float) -> Unit, modifier: Modifier = Modifier) {
    val body = remember { PathParser().parsePathString(MicBody).toPath() }
    val stem = remember { PathParser().parsePathString(MicStem).toPath() }
    val cb by rememberUpdatedState(onChange)
    Canvas(
        modifier
            .size(width = 52.dp, height = 132.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    fun pos(y: Float): Float =
                        ((size.height - y - 8.dp.toPx()) / (size.height - 16.dp.toPx())).coerceIn(0f, 1f)
                    cb(pos(down.position.y))
                    down.consume()
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull() ?: break
                        if (!c.pressed) break
                        cb(pos(c.position.y))
                        c.consume()
                    }
                }
            }
    ) {
        val w = size.width
        val h = size.height
        val r = 26.dp.toPx()
        val shape = Path().apply { addRoundRect(RoundRect(0f, 0f, w, h, r, r)) }
        val ix = (w - 24.dp.toPx()) / 2f
        val iy = h - 36.dp.toPx()
        clipPath(shape) {
            drawRect(Color(0x24FFFFFF))
            drawMic(body, stem, Color(0xFFD8DBFF), ix, iy)
            val fh = h * value.coerceIn(0f, 1f)
            clipRect(top = h - fh) {
                drawRect(
                    Brush.verticalGradient(listOf(Color(0xFFDFE2FF), Color(0xFFA9AFFF)), startY = h - fh, endY = h),
                    topLeft = Offset(0f, h - fh),
                    size = Size(w, fh)
                )
                drawMic(body, stem, Color(0xFF4B4D94), ix, iy)
            }
        }
    }
}
