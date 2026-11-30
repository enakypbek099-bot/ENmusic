package com.enmusic.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.AppViewModel
import com.enmusic.app.data.CoverCache
import com.enmusic.app.data.Track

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
fun Cover(t: Track, size: Dp, shape: Shape) {
    val ctx = LocalContext.current
    val bmp by produceState<ImageBitmap?>(null, t.id) { value = CoverCache.load(ctx, t) }
    val g = gradFor(t.title)
    val b = bmp
    Box(
        Modifier
            .size(size)
            .clip(shape)
            .background(Brush.linearGradient(listOf(g.first, g.second))),
        contentAlignment = Alignment.Center
    ) {
        if (b != null) {
            Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Text("♪", color = Color(0xD9FFFFFF), fontSize = (size.value * 0.4f).sp)
        }
    }
}

fun hasBadge(t: Track): Boolean = t.ext.isNotEmpty()

@Composable
fun QualityBadge(t: Track, big: Boolean = false) {
    val hi = t.q == "HI-RES"
    val lossless = hi || t.q == "CD" || (t.q.isEmpty() && t.ext in setOf("flac", "wav", "alac"))
    if (hi) {
        val shape = RoundedCornerShape(10.dp)
        Row(
            Modifier
                .height(if (big) 24.dp else 20.dp)
                .clip(shape)
                .background(Color(0x529696A5))
                .background(Brush.linearGradient(listOf(Color(0x5CFFFFFF), Color(0x24FFFFFF), Color(0x42FFFFFF))))
                .border(1.dp, Color(0x57FFFFFF), shape)
                .padding(horizontal = if (big) 13.dp else 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            WaveIcon(Color.White)
            Spacer(Modifier.width(5.dp))
            Text(
                "Hi-Res Lossless",
                color = Color.White,
                fontSize = if (big) 12.sp else 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.2.sp
            )
        }
    } else if (lossless) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            WaveIcon(Color(0xD1FFFFFF))
            Spacer(Modifier.width(4.dp))
            Text("Lossless", color = Color(0xD1FFFFFF), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    } else if (t.ext.isNotEmpty()) {
        Text(t.ext.uppercase(), color = Color(0xD1FFFFFF), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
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
                    .background(C.Btn),
                contentAlignment = Alignment.Center
            ) {
                SvgIcon(Ic.GEAR, 22.dp, Color.White, stroke = 1.8f)
            }
        }
    }
}

@Composable
fun PillButton(text: String, icon: List<String>, active: Boolean = false, onClick: () -> Unit) {
    val fg = if (active) Color(0xFF111111) else Color.White
    Row(
        Modifier
            .height(44.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(if (active) Color.White else C.Btn)
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        SvgIcon(icon, 18.dp, fg)
        Spacer(Modifier.width(8.dp))
        Text(text, color = fg, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun TrackRow(t: Track, first: Boolean, onPlay: () -> Unit, onFav: () -> Unit) {
    Column {
        if (!first) {
            Box(
                Modifier
                    .padding(start = 130.dp)
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(C.Line)
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onPlay)
                .padding(start = 16.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .width(34.dp)
                    .height(40.dp)
                    .clickable(onClick = onFav),
                contentAlignment = Alignment.Center
            ) {
                SvgIcon(Ic.STAR, 24.dp, Color.White, filled = t.fav, stroke = 1.8f)
            }
            Spacer(Modifier.width(12.dp))
            Cover(t, 56.dp, RoundedCornerShape(12.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    t.title,
                    color = Color.White,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    QualityBadge(t)
                    if (hasBadge(t)) Spacer(Modifier.width(7.dp))
                    Text(
                        t.artist,
                        color = C.Mut,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Box(Modifier.width(38.dp).height(38.dp), contentAlignment = Alignment.Center) {
                DotsIcon(Color.White, 26.dp)
            }
        }
    }
}

@Composable
fun MiniPlayer(vm: AppViewModel) {
    val t = vm.tracks.firstOrNull { it.id == vm.currentId } ?: return
    Row(
        Modifier
            .fillMaxWidth()
            .height(62.dp)
            .clip(RoundedCornerShape(31.dp))
            .background(C.Mini)
            .padding(start = 7.dp, end = 10.dp),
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
            Text(
                t.artist,
                color = C.Mut,
                fontSize = 13.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Box(Modifier.size(40.dp).clickable { vm.prev() }, contentAlignment = Alignment.Center) {
            SvgIcon(Ic.PREV, 22.dp, Color.White, filled = true)
        }
        Box(Modifier.size(44.dp).clickable { vm.togglePlay() }, contentAlignment = Alignment.Center) {
            SvgIcon(if (vm.isPlaying) Ic.PAUSE else Ic.PLAY, 28.dp, Color.White, filled = true)
        }
        Box(Modifier.size(40.dp).clickable { vm.next() }, contentAlignment = Alignment.Center) {
            SvgIcon(Ic.NEXT, 22.dp, Color.White, filled = true)
        }
    }
}

private val TABS = listOf("Главная", "Медиатека", "Плейлисты", "Поиск")

@Composable
fun TabBar(sel: Int, onSel: (Int) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(62.dp)
            .clip(RoundedCornerShape(31.dp))
            .background(C.Matte)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceAround,
        verticalAlignment = Alignment.CenterVertically
    ) {
        TABS.forEachIndexed { i, label ->
            val col = if (i == sel) C.Red else Color.White
            Column(
                Modifier
                    .clip(RoundedCornerShape(26.dp))
                    .clickable { onSel(i) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                when (i) {
                    0 -> SvgIcon(Ic.HOME, 22.dp, col)
                    1 -> LibraryIcon(col)
                    2 -> PlaylistsIcon(col, Color(0xFF2C2C30))
                    else -> SvgIcon(Ic.SEARCH, 22.dp, col)
                }
                Spacer(Modifier.height(2.dp))
                Text(label, color = col, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
