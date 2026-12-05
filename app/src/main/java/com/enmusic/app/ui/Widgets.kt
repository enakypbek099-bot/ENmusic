package com.enmusic.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.enmusic.app.AppViewModel
import com.enmusic.app.data.CoverCache
import com.enmusic.app.data.Track
import kotlin.math.roundToInt

fun plr(n: Int): String {
    val a = n % 10
    val b = n % 100
    val w = if (a == 1 && b != 11) "трек" else if (a in 2..4 && (b < 10 || b >= 20)) "трека" else "треков"
    return "$n $w"
}

fun gradFor(s: String): Pair<Color, Color> {
    var h = 0
    for (ch in s) h = (h * 31 + ch.code) % 360
    return Color.hsl(h.toFloat(), 0.6f, 0.4f) to Color.hsl(((h + 50) % 360).toFloat(), 0.55f, 0.18f)
}

@Composable
fun Modifier.noRipple(onClick: () -> Unit): Modifier =
    this.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)

val CoverBase = Color(0xFF141416)

@Composable
fun FadeImage(
    bmp: ImageBitmap?,
    modifier: Modifier = Modifier.fillMaxSize(),
    colorFilter: ColorFilter? = null,
    key: Any? = null,
    alignment: Alignment = Alignment.Center
) {
    val alpha = remember(key) { Animatable(if (bmp != null) 1f else 0f) }
    LaunchedEffect(bmp, key) {
        if (bmp != null && alpha.value < 1f) alpha.animateTo(1f, tween(220))
    }
    if (bmp != null) {
        Image(
            bmp,
            null,
            modifier.graphicsLayer { this.alpha = alpha.value },
            alignment = alignment,
            contentScale = ContentScale.Crop,
            colorFilter = colorFilter
        )
    }
}

@Composable
fun CoverImage(t: Track, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val rev = CoverCache.rev
    var bmp by remember(t.id, rev) { mutableStateOf(CoverCache.peek(t)) }
    LaunchedEffect(t.id, rev) {
        if (bmp == null) bmp = CoverCache.load(ctx, t)
    }
    Box(modifier.background(CoverBase)) {
        FadeImage(bmp, key = t.id)
    }
}

@Composable
fun Cover(t: Track, size: Dp, shape: Shape) {
    CoverImage(t, Modifier.size(size).clip(shape))
}

private fun qLabel(t: Track): String {
    // Онлайн-треки и скачанные из онлайна (папка offline) без бейджа: только название и исполнитель
    val web = t.online || t.uri.contains("/offline/")
    if (t.online) return ""
    if (t.q.isNotEmpty()) return t.q
    if (web && (t.ext == "m4a" || t.ext == "mp4" || t.ext == "aac")) return ""
    return when (t.ext) {
        "" -> ""
        "flac", "wav", "alac" -> "CD"
        "m4a", "mp4", "aac" -> "M4A"
        "mp3" -> "MP3"
        else -> t.ext.uppercase()
    }
}

fun hasBadge(t: Track): Boolean = t.atmos || qLabel(t).isNotEmpty()

@Composable
private fun AtmosIcon() {
    val path = remember { PathParser().parsePathString("M1 1h3.2a7 7 0 0 1 0 14H1zM25 1h-3.2a7 7 0 0 0 0 14H25z").toPath() }
    Canvas(Modifier.size(20.dp, 12.dp)) {
        val s = this.size.height / 16f
        val dx = (this.size.width - 26f * s) / 2f
        withTransform({
            translate(dx, 0f)
            scale(s, s, pivot = Offset.Zero)
        }) {
            drawPath(path, Color.White, style = Fill)
        }
    }
}

@Composable
private fun AtmosBadge() {
    val c = Color(0xE0FFFFFF)
    Row(verticalAlignment = Alignment.CenterVertically) {
        AtmosIcon()
        Spacer(Modifier.width(4.dp))
        Text("Dolby", color = c, fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.ExtraBold)
        Spacer(Modifier.width(4.dp))
        Text("Atmos", color = c, fontSize = 12.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.Light)
    }
}

@Composable
fun QualityBadge(t: Track, big: Boolean = false, playing: Boolean = false) {
    if (t.atmos) {
        AtmosBadge()
        return
    }
    val q = qLabel(t)
    when (q) {
        "" -> {}
        "HI-RES" -> {
            val shape = RoundedCornerShape(10.dp)
            Row(
                Modifier
                    .height(if (big) 24.dp else 20.dp)
                    .clip(shape)
                    .background(C.Badge)
                    .border(1.dp, C.BadgeLine, shape)
                    .padding(horizontal = if (big) 13.dp else 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (playing) ShimmerWave() else WaveIcon(Color.White)
                Spacer(Modifier.width(5.dp))
                if (playing) {
                    ShimmerText(
                        "Hi-Res Lossless",
                        fontSize = if (big) 12.sp else 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.22.sp
                    )
                } else {
                    Text(
                        "Hi-Res Lossless",
                        color = Color.White,
                        fontSize = if (big) 12.sp else 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.22.sp
                    )
                }
            }
        }
        "CD" -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (playing) ShimmerWave() else WaveIcon(Color(0xD1FFFFFF))
                Spacer(Modifier.width(4.dp))
                if (playing) {
                    ShimmerText("Lossless", fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
                } else {
                    Text("Lossless", color = Color(0xD1FFFFFF), fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        else -> {
            Text(q, color = Color(0xD1FFFFFF), fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

val DOWNLOAD_ICON = listOf("M12 4v11M7 11l5 5 5-5M5 20h14")

/** Кнопка «Скачать» у онлайн-треков: стрелка, кольцо с процентами при загрузке, галочка когда скачано. */
@Composable
fun DownloadButton(vm: AppViewModel, t: Track, tint: Color = Color(0xD9FFFFFF), box: Dp = 38.dp) {
    val pc = vm.dl[t.id]
    val done = vm.isDownloaded(t.id)
    Box(
        Modifier
            .size(box)
            .noRipple { if (!done && pc == null) vm.download(t) },
        contentAlignment = Alignment.Center
    ) {
        when {
            done -> SvgIcon(Ic2.CHECK, 22.dp, tint, stroke = 2.2f)
            pc != null -> Canvas(Modifier.size(22.dp)) {
                val w = 2.5.dp.toPx()
                val sz = Size(size.width - w, size.height - w)
                drawCircle(tint.copy(alpha = 0.25f), radius = sz.width / 2f, style = Stroke(w))
                drawArc(
                    tint,
                    -90f,
                    maxOf(pc, 4) * 3.6f,
                    false,
                    topLeft = Offset(w / 2f, w / 2f),
                    size = sz,
                    style = Stroke(w, cap = StrokeCap.Round)
                )
            }
            else -> SvgIcon(DOWNLOAD_ICON, 24.dp, tint, stroke = 2f)
        }
    }
}

@Composable
fun ExBadge() {
    Canvas(
        Modifier
            .size(17.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(Color(0xFFA3A3A8))
    ) {
        val ink = Color(0xFF1C1C1E)
        val s = size.width
        val t = maxOf(2f, (s * 0.115f).roundToInt().toFloat())
        val w = (s * 0.37f).roundToInt().toFloat()
        var h = (s * 0.5f).roundToInt().toFloat()
        if ((h - t).toInt() % 2 != 0) h += 1f
        val x = ((s - w) / 2f).roundToInt().toFloat()
        val y = ((s - h) / 2f).roundToInt().toFloat()
        val midW = w - maxOf(1f, (t * 0.4f).roundToInt().toFloat())
        drawRect(ink, Offset(x, y), Size(t, h))
        drawRect(ink, Offset(x, y), Size(w, t))
        drawRect(ink, Offset(x, y + (h - t) / 2f), Size(midW, t))
        drawRect(ink, Offset(x, y + h - t), Size(w, t))
    }
}

@Composable
fun Header(title: String, gear: Boolean) {
    Row(
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 18.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top
    ) {
        Text(title, color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.ExtraBold, lineHeight = 35.sp)
        if (gear) {
            Box(
                Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(C.Btn)
                    .noRipple { SettingsNav.open() },
                contentAlignment = Alignment.Center
            ) {
                SvgIcon(Ic.GEAR, 22.dp, Color.White, stroke = 1.8f)
            }
        }
    }
}

@Composable
fun PillButton(text: String, icon: List<String>, active: Boolean = false, onClick: () -> Unit) {
    val compact = LocalConfiguration.current.screenWidthDp < 400
    val fg = if (active) Color(0xFF111111) else Color.White
    Row(
        Modifier
            .height(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(if (active) Color.White else C.Pill)
            .noRipple(onClick)
            .padding(horizontal = if (compact) 12.dp else 20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SvgIcon(icon, 18.dp, fg)
        Spacer(Modifier.width(if (compact) 6.dp else 8.dp))
        Text(
            text,
            color = fg,
            fontSize = if (compact) 14.sp else 15.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 1,
            softWrap = false
        )
    }
}

@Composable
fun TrackRow(
    t: Track,
    first: Boolean,
    onPlay: () -> Unit,
    onFav: () -> Unit,
    onMenu: () -> Unit,
    page: Boolean = false,
    last: Boolean = false
) {
    val vm: AppViewModel = viewModel()
    val playing = vm.currentId == t.id && vm.isPlaying
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                val lh = 1.dp.toPx()
                if (page) {
                    val s = 16.dp.toPx()
                    val w = size.width - 32.dp.toPx()
                    drawRect(Color(0x3DFFFFFF), Offset(s, 0f), Size(w, lh))
                    if (last) drawRect(Color(0x3DFFFFFF), Offset(s, size.height - lh), Size(w, lh))
                } else if (!first) {
                    val x = 130.dp.toPx()
                    drawRect(C.Line, Offset(x, 0f), Size(size.width - x, lh))
                }
            }
            .noRipple(onPlay)
            .padding(start = 16.dp, end = 16.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .width(34.dp)
                .height(40.dp)
                .noRipple(onFav),
            contentAlignment = Alignment.Center
        ) {
            if (!t.online) {
                if (t.fav) SvgIcon(Ic.STAR, 24.dp, Color.White, filled = true)
                SvgIcon(Ic.STAR, 24.dp, Color.White, stroke = 1.8f)
            }
        }
        Spacer(Modifier.width(12.dp))
        Cover(t, 56.dp, RoundedCornerShape(12.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    t.title,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (t.exp) {
                    Spacer(Modifier.width(5.dp))
                    ExBadge()
                }
            }
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                QualityBadge(t, playing = playing)
                if (hasBadge(t)) Spacer(Modifier.width(7.dp))
                Text(
                    t.artist,
                    color = if (page) Color(0xA6FFFFFF) else C.Mut,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
        }
        if (t.online) {
            DownloadButton(vm, t)
        } else {
            Box(Modifier.width(38.dp).height(38.dp).noRipple(onMenu), contentAlignment = Alignment.Center) {
                DotsIcon(Color(0xD9FFFFFF), 26.dp)
            }
        }
    }
}

@Composable
fun MiniPlayer(vm: AppViewModel) {
    val t = vm.tracks.firstOrNull { it.id == vm.currentId } ?: return
    val shape = RoundedCornerShape(31.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(62.dp)
            .clip(shape)
            .background(C.Mini)
            .border(1.dp, C.MiniLine, shape)
            .padding(start = 7.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Cover(t, 48.dp, CircleShape)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                t.title,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                QualityBadge(t)
                if (hasBadge(t)) Spacer(Modifier.width(7.dp))
                Text(
                    t.artist,
                    color = C.Mut,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }
        }
        Spacer(Modifier.width(2.dp))
        Box(Modifier.width(38.dp).height(44.dp).noRipple { vm.prev() }, contentAlignment = Alignment.Center) {
            SvgIcon(Ic.PREV, 22.dp, Color.White, filled = true)
        }
        Box(Modifier.width(40.dp).height(44.dp).noRipple { vm.togglePlay() }, contentAlignment = Alignment.Center) {
            SvgIcon(if (vm.isPlaying) Ic.PAUSE else Ic.PLAY, 28.dp, Color.White, filled = true)
        }
        Box(Modifier.width(38.dp).height(44.dp).noRipple { vm.next() }, contentAlignment = Alignment.Center) {
            SvgIcon(Ic.NEXT, 22.dp, Color.White, filled = true)
        }
    }
}

private val TABS = listOf("Главная", "Медиатека", "Плейлисты", "Поиск")

@Composable
fun TabBar(sel: Int, onSel: (Int) -> Unit) {
    val shape = RoundedCornerShape(31.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(62.dp)
            .clip(shape)
            .background(C.Matte)
            .border(1.dp, C.TabLine, shape)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceAround,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TABS.forEachIndexed { i, label ->
            val col = if (i == sel) C.Red else Color.White
            val lab = if (i == sel) C.Red else C.TabText
            Column(
                Modifier
                    .clip(RoundedCornerShape(26.dp))
                    .noRipple { onSel(i) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                when (i) {
                    0 -> SvgIcon(Ic.HOME, 22.dp, col)
                    1 -> LibraryIcon(col)
                    2 -> PlaylistsIcon(col, Color(0xFF2C2C30))
                    else -> SvgIcon(Ic.SEARCH, 22.dp, Color(0xFFFFFFFF).takeIf { false } ?: col)
                }
                Spacer(Modifier.height(2.dp))
                Text(label, color = lab, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.sp)
            }
        }
    }
}
