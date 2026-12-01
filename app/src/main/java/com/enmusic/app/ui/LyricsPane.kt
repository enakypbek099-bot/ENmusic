package com.enmusic.app.ui

import androidx.compose.animation.animateColorAsState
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
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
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
fun LyricsPane(vm: AppViewModel, trackId: String, bottomInset: Dp) {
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
                    .statusBarsPadding()
                    .padding(start = 24.dp, top = 14.dp)
            )
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(top = 14.dp, end = 16.dp)
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color(0xD1222028))
                    .border(1.dp, Color(0x17FFFFFF), CircleShape)
                    .lyTap { vm.fetchLyrics(trackId, true) },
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
                                0.14f to Color.Black,
                                0.86f to Color.Black,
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
                            LyricRow(i, data, active, tick, trm?.get(i)) { vm.seekTo(it) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricRow(i: Int, data: LyricsData, active: Int, tick: LongState, tr: String?, onSeek: (Long) -> Unit) {
    val line = data.lines[i]
    if (line.text.isEmpty()) {
        Spacer(Modifier.height(16.dp))
        return
    }
    val dn = LocalDensity.current.density
    val d = if (data.synced) active - i else -1000
    val target = when {
        !data.synced -> Color(0x99FFFFFF)
        d == 0 -> Color(0x4DFFFFFF)
        d == 1 -> Color(0x8CFFFFFF)
        d == 2 -> Color(0x61FFFFFF)
        d == 3 -> Color(0x4DFFFFFF)
        else -> Color(0x3DFFFFFF)
    }
    val color by animateColorAsState(target, tween(600), label = "lyc")

    var brush: Brush? = null
    var shadow: Shadow? = null
    if (d == 0) {
        val tm = tick.longValue
        val next = data.lines.getOrNull(i + 1)?.ms ?: Long.MAX_VALUE
        val dd = minOf(next - line.ms, maxOf(1200L, line.text.length * 75L)).coerceAtLeast(1L)
        val p = ((tm - line.ms).toFloat() / dd).coerceIn(0f, 1f)
        val dim = Color(0x4DFFFFFF)
        brush = Brush.horizontalGradient(
            0f to Color.White,
            (p - 0.05f).coerceIn(0f, 1f) to Color.White,
            p to dim,
            1f to dim
        )
        shadow = Shadow(Color(0x99FFFFFF), Offset.Zero, 12f * dn)
    } else if (d == 1) {
        shadow = Shadow(Color(0x4DFFFFFF), Offset.Zero, 9f * dn)
    } else if (d == 2) {
        shadow = Shadow(Color(0x1FFFFFFF), Offset.Zero, 5f * dn)
    }

    val style = if (brush != null) {
        TextStyle(
            brush = brush,
            fontSize = 28.sp,
            fontWeight = FontWeight.ExtraBold,
            lineHeight = 34.sp,
            textAlign = TextAlign.Center,
            shadow = shadow
        )
    } else {
        TextStyle(
            color = color,
            fontSize = 28.sp,
            fontWeight = FontWeight.ExtraBold,
            lineHeight = 34.sp,
            textAlign = TextAlign.Center,
            shadow = shadow
        )
    }
    Box(Modifier.fillMaxWidth().padding(bottom = 22.dp), contentAlignment = Alignment.TopCenter) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.lyTap { if (data.synced) onSeek(line.ms) }
        ) {
            BasicText(line.text, style = style)
            if (!tr.isNullOrEmpty()) {
                BasicText(
                    tr,
                    style = TextStyle(
                        color = if (d == 0) Color(0xD9FFFFFF) else Color(0x80FFFFFF),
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
