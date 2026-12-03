package com.enmusic.app.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.AppViewModel
import com.enmusic.app.data.LyricsData
import com.enmusic.app.data.LyricsParser

private val LyRefresh = listOf(
    "M4 6h12M4 11h6M4 16h5",
    "M12 15.5a4.5 4.5 0 1 0 9 0a4.5 4.5 0 1 0 -9 0",
    "M16.5 13.2v2.4l1.6 1"
)

@Composable
private fun Modifier.lyTap(onClick: () -> Unit): Modifier =
    this.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)

private fun activeIndex(d: LyricsData?, ms: Long): Int {
    if (d == null || !d.synced) return -1
    var r = -1
    for (k in d.lines.indices) {
        if (d.lines[k].ms <= ms) r = k else break
    }
    return r
}

@Composable
fun LyricsPane(vm: AppViewModel, trackId: String, bottomInset: Dp, uiAlpha: Float = 1f) {
    key(trackId) {
        val raw = vm.lyrics[trackId]
        val data = remember(raw) { raw?.let { LyricsParser.parse(it) } }
        val busy = trackId in vm.lyBusy
        val trm = if (vm.trOn) vm.trMap[trackId] else null
        LaunchedEffect(trackId, vm.trOn, raw) {
            if (vm.trOn) vm.ensureTranslation(trackId)
        }

        val tick = remember { mutableLongStateOf(vm.position) }
        LaunchedEffect(vm.position, vm.isPlaying) {
            val base = vm.position
            val t0 = System.nanoTime()
            tick.longValue = base
            if (vm.isPlaying) {
                while (true) {
                    withFrameNanos { }
                    tick.longValue = base + (System.nanoTime() - t0) / 1_000_000L
                }
            }
        }
        val active by remember(data) { derivedStateOf { activeIndex(data, tick.longValue) } }

        val glow = Color(0x8C2D2064)
        Box(
            Modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(Color(0xFF07070C))
                    withTransform({
                        translate(size.width * 0.9f, size.height * 0.78f)
                        scale(size.width * 0.6f, size.height * 0.4f, Offset.Zero)
                    }) {
                        drawCircle(
                            Brush.radialGradient(
                                0f to glow,
                                0.7f to glow.copy(alpha = 0f),
                                1f to glow.copy(alpha = 0f),
                                center = Offset.Zero,
                                radius = 1f
                            ),
                            radius = 1f,
                            center = Offset.Zero
                        )
                    }
                }
        ) {
            Text(
                "Текст",
                color = Color.White,
                fontSize = 30.sp,
                fontWeight = FontWeight.ExtraBold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .graphicsLayer { alpha = uiAlpha }
                    .statusBarsPadding()
                    .padding(start = 24.dp, top = 14.dp)
            )
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 14.dp, end = 16.dp)
                    .size(40.dp)
                    .graphicsLayer { alpha = uiAlpha }
                    .clip(CircleShape)
                    .background(Color(0xD1222028))
                    .border(1.dp, Color(0x17FFFFFF), CircleShape)
                    .then(if (uiAlpha > 0.6f) Modifier.lyTap { vm.fetchLyrics(trackId, true) } else Modifier),
                contentAlignment = Alignment.Center
            ) {
                SvgIcon(LyRefresh, 20.dp, Color.White, stroke = 2f)
            }

            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .padding(top = 92.dp, bottom = bottomInset)
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        drawRect(
                            Brush.verticalGradient(
                                0f to Color.Transparent,
                                0.07f to Color.Black,
                                0.93f to Color.Black,
                                1f to Color.Transparent
                            ),
                            blendMode = BlendMode.DstIn
                        )
                    }
            ) {
                val half = maxHeight / 2
                if (data == null) {
                    if (!busy) {
                        val screenH = LocalConfiguration.current.screenHeightDp
                        Text(
                            "Текст не найден.",
                            color = Color(0xFFA29FAE),
                            fontSize = 18.sp,
                            lineHeight = 27.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 24.dp, end = 24.dp, top = half + (screenH * 0.1f).dp)
                        )
                    }
                } else {
                    val ls = rememberLazyListState()
                    var lockUntil by remember { mutableLongStateOf(0L) }
                    var placed by remember { mutableStateOf(false) }
                    LaunchedEffect(ls) {
                        ls.interactionSource.interactions.collect {
                            if (it is DragInteraction) lockUntil = System.currentTimeMillis() + 2500L
                        }
                    }
                    LaunchedEffect(active) {
                        if (active < 0) return@LaunchedEffect
                        if (!placed) {
                            placed = true
                            ls.scrollToItem(active)
                        } else if (System.currentTimeMillis() >= lockUntil) {
                            ls.animateScrollToItem(active)
                        }
                    }
                    LazyColumn(
                        state = ls,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = half, bottom = half)
                    ) {
                        itemsIndexed(data.lines) { i, _ ->
                            LyricRow(i, data, active, tick, tr = trm?.get(i)) { vm.seekTo(it) }
                        }
                    }
                }
            }
        }
    }
}

// Жарықтық деңгейлері (браузердегідей): айтылмаған қара, айтылғанда жарықтың ізі қалады
private const val A_FUTURE = 0.28f
private const val A_ACTIVE_BASE = 0.36f
private const val A_PAST = 0.50f

@Composable
private fun LyricRow(i: Int, data: LyricsData, active: Int, tick: LongState, tr: String?, onSeek: (Long) -> Unit) {
    val line = data.lines[i]
    if (line.text.isEmpty()) {
        Spacer(Modifier.height(16.dp))
        return
    }
    val synced = data.synced
    val d = if (synced) active - i else -1000
    val baseA = when {
        !synced -> 0.95f
        d == 0 -> A_ACTIVE_BASE
        d > 0 -> A_PAST
        else -> A_FUTURE
    }
    val baseColor by animateColorAsState(Color.White.copy(alpha = baseA), tween(600), label = "lyc")
    // ақ толтыру қабаты: белсенді жолда көрінеді, жол біткен соң баяу сөніп "із" қалдырады
    val sweepA by animateFloatAsState(if (synced && d == 0) 1f else 0f, tween(450), label = "lys")

    // жолдың толу ұзақтығы: келесі жолға дейін, бірақ ұзақ үзілісте шамадан тыс созылмайды
    val dur = remember(i, data) {
        val start = line.ms
        val cap = line.text.length * 130L + 700L
        val end = data.lines.getOrNull(i + 1)?.ms ?: (start + cap)
        minOf(cap, (end - start - 80L).coerceAtLeast(300L)).coerceAtLeast(300L)
    }
    var lr by remember { mutableStateOf<TextLayoutResult?>(null) }
    val len = line.text.length

    val style = TextStyle(
        color = baseColor,
        fontSize = 28.sp,
        fontWeight = FontWeight.ExtraBold,
        lineHeight = 34.sp,
        textAlign = TextAlign.Center
    )
    Box(Modifier.fillMaxWidth().padding(bottom = 22.dp), contentAlignment = Alignment.TopCenter) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.lyTap { if (synced) onSeek(line.ms) }
        ) {
            BasicText(
                line.text,
                style = style,
                onTextLayout = { lr = it },
                modifier = Modifier.drawWithContent {
                    drawContent()
                    val l = lr
                    val a = sweepA
                    if (l != null && a > 0.01f && synced) {
                        val p = when {
                            d > 0 -> 1f
                            d == 0 -> ((tick.longValue - line.ms).toFloat() / dur).coerceIn(0f, 1f)
                            else -> 0f
                        }
                        drawSweep(l, p * len, a)
                    }
                }
            )
            if (!tr.isNullOrEmpty()) {
                val trA = when {
                    !synced -> 0.55f
                    d == 0 -> 0.85f
                    d > 0 -> 0.40f
                    else -> 0.28f
                }
                BasicText(
                    tr,
                    style = TextStyle(
                        color = Color.White.copy(alpha = trA),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        lineHeight = 22.sp,
                        textAlign = TextAlign.Center
                    ),
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
        }
    }
}

/** Әріп-әріппен ақ толтыру: әр көрінетін жол бойынша солдан оңға, жұмсақ жиекпен. */
private fun DrawScope.drawSweep(lr: TextLayoutResult, off: Float, alpha: Float) {
    val n = lr.layoutInput.text.length
    if (n == 0) return
    val o = off.coerceIn(0f, n.toFloat())
    val edge = 14.dp.toPx()
    for (l in 0 until lr.lineCount) {
        val s = lr.getLineStart(l)
        val e = lr.getLineEnd(l, visibleEnd = true)
        if (o <= s) continue
        val top = lr.getLineTop(l)
        val bot = lr.getLineBottom(l)
        val left = lr.getLineLeft(l) - 4.dp.toPx()
        val right = lr.getLineRight(l) + 4.dp.toPx()
        if (o >= e) {
            clipRect(left, top, right, bot) {
                drawText(lr, brush = SolidColor(Color.White), alpha = alpha)
            }
        } else {
            val i = o.toInt()
            val f = o - i
            val x0 = lr.getHorizontalPosition(i, true)
            val x1 = lr.getHorizontalPosition((i + 1).coerceAtMost(e), true)
            val x = x0 + (x1 - x0) * f
            val brush = Brush.horizontalGradient(
                colorStops = arrayOf(0f to Color.White, 1f to Color.White.copy(alpha = 0f)),
                startX = x - edge * 0.3f,
                endX = x + edge * 1.2f
            )
            clipRect(left, top, minOf(right, x + edge * 1.2f), bot) {
                drawText(lr, brush = brush, alpha = alpha)
            }
        }
    }
}
