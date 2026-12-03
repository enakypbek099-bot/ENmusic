package com.enmusic.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max
import kotlin.math.min

val SetBg = Color(0xD91E1E22)
val SetLine = Color(0x12FFFFFF)
val SetGray = Color(0xFF8E8E93)

private val BackIc = listOf("M15 5l-7 7 7 7")
private val ChevIc = listOf("M9 5l7 7-7 7")

@Composable
fun Modifier.pressFade(onClick: () -> Unit): Modifier {
    var pressed by remember { mutableStateOf(false) }
    val cb = rememberUpdatedState(onClick)
    return this
        .alpha(if (pressed) 0.6f else 1f)
        .pointerInput(Unit) {
            detectTapGestures(
                onPress = {
                    pressed = true
                    tryAwaitRelease()
                    pressed = false
                },
                onTap = { cb.value() }
            )
        }
}

/** Касание без задержки на порог движения: сразу onDown, затем onMove, двойное касание по желанию. */
@Composable
fun Modifier.touchDrag(
    onDown: (Offset) -> Unit,
    onMove: (Offset) -> Unit,
    onDoubleTap: (() -> Unit)? = null,
    accept: ((Offset) -> Boolean)? = null
): Modifier {
    val acc = rememberUpdatedState(accept)
    val down = rememberUpdatedState(onDown)
    val move = rememberUpdatedState(onMove)
    val dbl = rememberUpdatedState(onDoubleTap)
    var lastTap by remember { mutableLongStateOf(0L) }
    return this.pointerInput(Unit) {
        awaitEachGesture {
            val d = awaitFirstDown(requireUnconsumed = false)
            val ok = acc.value
            if (ok != null && !ok(d.position)) return@awaitEachGesture
            d.consume()
            down.value(d.position)
            var moved = false
            val t0 = System.currentTimeMillis()
            drag(d.id) { ch ->
                if ((ch.position - d.position).getDistance() > viewConfiguration.touchSlop) moved = true
                move.value(ch.position)
                ch.consume()
            }
            val now = System.currentTimeMillis()
            if (!moved && dbl.value != null && now - t0 < 350) {
                if (now - lastTap < 350) {
                    lastTap = 0L
                    dbl.value?.invoke()
                } else {
                    lastTap = now
                }
            }
        }
    }
}

@Composable
fun EnSwitch(on: Boolean, small: Boolean = false, onToggle: (() -> Unit)? = null) {
    val w = if (small) 46.dp else 62.dp
    val h = if (small) 28.dp else 38.dp
    val k = if (small) 22.dp else 30.dp
    val pad = if (small) 3.dp else 4.dp
    val travel = if (small) 18.dp else 24.dp
    val bg by animateColorAsState(if (on) Color(0xEBFFFFFF) else Color(0x2EFFFFFF), tween(200), label = "swbg")
    val kc by animateColorAsState(if (on) Color(0xFF16161A) else Color.White, tween(200), label = "swk")
    val off by animateDpAsState(if (on) pad + travel else pad, tween(200), label = "swo")
    val base = Modifier
        .size(w, h)
        .clip(RoundedCornerShape(h / 2))
        .background(bg)
    Box(if (onToggle != null) base.noRipple(onToggle) else base) {
        Box(
            Modifier
                .offset(x = off, y = pad)
                .size(k)
                .clip(CircleShape)
                .background(kc)
        )
    }
}

@Composable
fun SettingsPage(
    title: String,
    onBack: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) { detectTapGestures { } }
            .verticalScroll(rememberScrollState())
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color(0xD9222028))
                    .border(1.dp, Color(0x17FFFFFF), CircleShape)
                    .noRipple(onBack),
                contentAlignment = Alignment.Center
            ) {
                SvgIcon(BackIc, 20.dp, Color.White, stroke = 2.2f)
            }
            if (trailing != null) {
                Spacer(Modifier.weight(1f))
                trailing()
            }
        }
        Text(
            title,
            color = Color.White,
            fontSize = 32.sp,
            fontWeight = FontWeight.ExtraBold,
            lineHeight = 35.sp,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 14.dp)
        )
        content()
        Spacer(Modifier.navigationBarsPadding().height(48.dp))
    }
}

@Composable
fun SetGroup(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(22.dp)
    Column(
        Modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(SetBg)
            .border(1.dp, SetLine, shape)
            .then(modifier),
        content = content
    )
}

@Composable
fun SetRow(
    icon: List<String>,
    title: String,
    desc: String? = null,
    divider: Boolean = false,
    iconFill: List<String> = emptyList(),
    trailing: @Composable () -> Unit,
    onClick: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                if (divider) drawRect(SetLine, Offset.Zero, Size(size.width, 1.dp.toPx()))
            }
            .pressFade(onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SvgIcon(icon, 24.dp, Color.White, stroke = 1.9f, fillPaths = iconFill)
        Spacer(Modifier.size(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            if (desc != null) Hint14(desc)
        }
        trailing()
    }
}

@Composable
fun Chevron() {
    SvgIcon(ChevIc, 18.dp, SetGray, stroke = 1.9f)
}

@Composable
fun Hint14(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        color = SetGray,
        fontSize = 14.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 19.sp,
        modifier = modifier.padding(top = 3.dp)
    )
}

@Composable
fun EqHint(text: String) {
    Text(
        text,
        color = SetGray,
        fontSize = 13.sp,
        lineHeight = 17.5.sp,
        modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 10.dp)
    )
}

@Composable
fun EqHeader(title: String, value: String? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 20.dp, top = 26.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            title.uppercase(),
            color = SetGray,
            fontSize = 14.sp,
            fontWeight = FontWeight.ExtraBold,
            letterSpacing = 1.12.sp
        )
        if (value != null) {
            Text(value, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** Затемняет блок и блокирует касания, когда функция выключена. */
@Composable
fun Dim(off: Boolean, content: @Composable () -> Unit) {
    val a by animateFloatAsState(if (off) 0.4f else 1f, tween(250), label = "dim")
    Box {
        Box(Modifier.alpha(a)) { content() }
        if (off) {
            Box(
                Modifier
                    .matchParentSize()
                    .pointerInput(Unit) { detectTapGestures { } }
            )
        }
    }
}

/** Ручка 84dp: вращение пальцем вокруг центра. onDelta получает изменение угла в градусах. */
@Composable
fun Knob(angle: Float, onDelta: (Float) -> Unit, onReset: () -> Unit) {
    var sz by remember { mutableIntStateOf(0) }
    var prev by remember { mutableStateOf(0f) }
    fun ang(p: Offset): Float {
        val cx = sz / 2f
        val cy = sz / 2f
        return Math.toDegrees(Math.atan2((p.x - cx).toDouble(), -(p.y - cy).toDouble())).toFloat()
    }
    Box(
        Modifier
            .size(84.dp)
            .onSizeChanged { sz = it.width }
            .touchDrag(
                onDown = { prev = ang(it) },
                onMove = {
                    val a = ang(it)
                    var d = a - prev
                    if (d > 180f) d -= 360f
                    if (d < -180f) d += 360f
                    prev = a
                    onDelta(d)
                },
                onDoubleTap = onReset
            )
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val r = size.width / 2f
            drawCircle(Color(0x0FFFFFFF), r)
            drawCircle(Color(0x1AFFFFFF), r - 0.5.dp.toPx(), style = Stroke(1.dp.toPx()))
            val inner = r - 8.dp.toPx()
            drawCircle(Color(0x1FFFFFFF), inner)
            drawCircle(Color(0x33FFFFFF), inner - 0.5.dp.toPx(), style = Stroke(1.dp.toPx()))
            rotate(angle) {
                val bw = 4.dp.toPx()
                val bh = 15.dp.toPx()
                val top = 8.dp.toPx() + 6.dp.toPx()
                drawRoundRect(
                    Color.White,
                    Offset(r - bw / 2f, top),
                    Size(bw, bh),
                    CornerRadius(2.dp.toPx())
                )
            }
        }
    }
}

/** Ползунок 6dp с белым бегунком 20dp. fillFrom: от какой доли закрашивать (null — без заливки). */
@Composable
fun LineSlider(
    frac: Float,
    fillFrom: Float?,
    onFrac: (Float) -> Unit,
    onDoubleTap: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    var w by remember { mutableIntStateOf(0) }
    val pad = with(LocalDensity.current) { 10.dp.toPx() }
    fun toFrac(x: Float): Float =
        if (w <= 2 * pad) 0f else ((x - pad) / (w - 2 * pad)).coerceIn(0f, 1f)
    Box(
        modifier
            .fillMaxWidth()
            .height(32.dp)
            .onSizeChanged { w = it.width }
            .touchDrag(
                onDown = { onFrac(toFrac(it.x)) },
                onMove = { onFrac(toFrac(it.x)) },
                onDoubleTap = onDoubleTap
            )
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val th = 6.dp.toPx()
            val y = (size.height - th) / 2f
            drawRoundRect(Color(0x29FFFFFF), Offset(0f, y), Size(size.width, th), CornerRadius(th / 2f))
            if (fillFrom != null) {
                val a = min(fillFrom, frac) * size.width
                val b = max(fillFrom, frac) * size.width
                drawRect(Color.White, Offset(a, y), Size(b - a, th))
            }
            val cx = pad + (size.width - 2 * pad) * frac
            drawCircle(Color(0x66000000), 11.dp.toPx(), Offset(cx, size.height / 2f + 1.dp.toPx()))
            drawCircle(Color.White, 10.dp.toPx(), Offset(cx, size.height / 2f))
        }
    }
}
