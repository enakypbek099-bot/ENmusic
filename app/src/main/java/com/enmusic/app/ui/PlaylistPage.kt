package com.enmusic.app.ui

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.AppViewModel
import com.enmusic.app.Sheet
import com.enmusic.app.data.CoverCache
import com.enmusic.app.data.Track

private val PageBarBg = Color(0xCC222028)
private val PageBarLine = Color(0x17FFFFFF)

private fun pageColors(bmp: ImageBitmap?): Pair<Color, Color> {
    if (bmp == null) return Color(0xFF3A3A3F) to Color(0xFF1A1A1C)
    val s = Bitmap.createScaledBitmap(bmp.asAndroidBitmap(), 8, 8, true)
    var r = 0.0
    var g = 0.0
    var b = 0.0
    var n = 0.0
    for (y in 0 until 8) {
        for (x in 0 until 8) {
            val p = s.getPixel(x, y)
            val pr = android.graphics.Color.red(p)
            val pg = android.graphics.Color.green(p)
            val pb = android.graphics.Color.blue(p)
            val w = 1.0 + (maxOf(pr, pg, pb) - minOf(pr, pg, pb)) / 48.0
            r += pr * w
            g += pg * w
            b += pb * w
            n += w
        }
    }
    val ar = r / n
    val ag = g / n
    val ab = b / n
    fun up(x: Double): Int = (x + (255 - x) * 0.18).toInt().coerceIn(0, 255)
    fun dn(x: Double): Int = (x * 0.5).toInt().coerceIn(0, 255)
    return Color(up(ar), up(ag), up(ab)) to Color(dn(ar), dn(ag), dn(ab))
}

@Composable
private fun PageCover(t: Track) {
    val ctx = LocalContext.current
    val small = remember(t.id) { CoverCache.peek(t) }
    var big by remember(t.id) { mutableStateOf(CoverCache.peekBig(t)) }
    LaunchedEffect(t.id) {
        if (big == null) big = CoverCache.loadBig(ctx, t)
    }
    Box(Modifier.fillMaxSize()) {
        FadeImage(small, Modifier.fillMaxSize(), null, t.id, Alignment.TopCenter)
        FadeImage(big, Modifier.fillMaxSize(), null, t.id + "b", Alignment.TopCenter)
    }
}

@Composable
fun PlaylistPage(vm: AppViewModel, id: String, onMini: () -> Unit, onTab: (Int) -> Unit) {
    val ctx = LocalContext.current
    val list = vm.plTracks(id)
    val top = vm.topOf(list)
    val isUser = vm.isUserPl(id)
    val name = vm.plName(id)
    val listState = rememberLazyListState()
    val sw = LocalConfiguration.current.screenWidthDp
    val headH = minOf(sw, 480).dp
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var small by remember(top?.id) { mutableStateOf(top?.let { CoverCache.peek(it) }) }
    LaunchedEffect(top?.id) {
        if (top != null && small == null) small = CoverCache.load(ctx, top)
    }
    val colors = remember(small) { pageColors(small) }
    val c1 by animateColorAsState(colors.first, tween(400), label = "pc1")
    val c2 by animateColorAsState(colors.second, tween(400), label = "pc2")

    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF111111))
            .pointerInput(Unit) { detectTapGestures { } }
    ) {
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(c1, c2))))

        LazyColumn(
            Modifier.fillMaxSize(),
            state = listState,
            contentPadding = PaddingValues(bottom = navBottom + 90.dp)
        ) {
            item {
                Box(Modifier.fillMaxWidth().height(headH - 34.dp)) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .requiredHeight(headH)
                            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                            .drawWithContent {
                                drawContent()
                                drawRect(
                                    Brush.verticalGradient(
                                        0f to Color.Black,
                                        0.82f to Color.Black,
                                        1f to Color.Transparent
                                    ),
                                    blendMode = BlendMode.DstIn
                                )
                            }
                            .background(CoverBase)
                    ) {
                        if (top != null) {
                            PageCover(top)
                        } else {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("♪", color = Color(0xD9FFFFFF), fontSize = 140.sp, fontWeight = FontWeight.ExtraBold)
                            }
                        }
                    }
                }
            }
            item {
                val sh = TextStyle(shadow = Shadow(Color(0x59000000), Offset(0f, 2f), 24f))
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        name,
                        color = Color.White,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.ExtraBold,
                        textAlign = TextAlign.Center,
                        style = sh
                    )
                    Text(
                        plr(list.size),
                        color = Color(0xC7FFFFFF),
                        fontSize = 19.sp,
                        style = sh,
                        modifier = Modifier.padding(top = 3.dp)
                    )
                    Text(
                        vm.plSubtitle(id),
                        color = Color(0x99FFFFFF),
                        fontSize = 13.sp,
                        style = sh,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 14.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Color(0x33FFFFFF))
                            .noRipple {
                                if (list.isNotEmpty()) {
                                    val sh = list.shuffled()
                                    if (vm.isArtistPage(id)) vm.playArtist(sh, sh.first().id) else vm.play(sh, sh.first().id)
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        SvgIcon(Ic.SHUFFLE, 18.dp, Color.White)
                    }
                    Row(
                        Modifier
                            .width(146.dp)
                            .height(40.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color.White)
                            .noRipple {
                                if (list.isNotEmpty()) {
                                    if (vm.isArtistPage(id)) vm.playArtist(list, list.first().id) else vm.play(list, list.first().id)
                                }
                            },
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SvgIcon(Ic.PLAY, 14.dp, Color(0xFF222222), filled = true)
                        Spacer(Modifier.width(6.dp))
                        Text("Играть", color = Color(0xFF222222), fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    }
                    Box(
                        Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Color(0x33FFFFFF))
                            .noRipple {
                                if (isUser) vm.openSheet(Sheet.PickTracks(id)) else vm.saveListAsPlaylist(id)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        SvgIcon(Ic.PLUS, 18.dp, Color.White)
                    }
                }
            }
            if (list.isEmpty()) {
                item {
                    Text(
                        if (vm.plLoading(id)) "Загрузка…"
                        else if (vm.isArtistPage(id)) "Треки не найдены."
                        else if (isUser) "Здесь пока пусто.\nНажмите ＋, чтобы добавить треки." else "Здесь пока пусто.",
                        color = C.Mut,
                        fontSize = 18.sp,
                        lineHeight = 27.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 20.dp)
                    )
                }
            } else {
                itemsIndexed(list, key = { _, t -> t.id }) { i, t ->
                    TrackRow(
                        t,
                        i == 0,
                        onPlay = { if (vm.isArtistPage(id)) vm.playArtist(list, t.id) else vm.play(list, t.id) },
                        onFav = { vm.toggleFav(t.id) },
                        onMenu = { vm.openSheet(Sheet.SongMenu(t.id)) },
                        page = true,
                        last = i == list.lastIndex
                    )
                }
            }
        }

        Row(
            Modifier
                .align(Alignment.TopEnd)
                .statusBarsPadding()
                .padding(top = 8.dp, end = 8.dp)
                .height(46.dp)
                .clip(RoundedCornerShape(23.dp))
                .background(Color(0xE6FFFFFF))
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.width(48.dp).height(46.dp).noRipple { if (top != null && !top.online) shareTrack(ctx, top) },
                contentAlignment = Alignment.Center
            ) {
                SvgIcon(Ic2.SHARE, 22.dp, Color(0xFF1C1C1E), stroke = 2.2f)
            }
            Box(
                Modifier.width(48.dp).height(46.dp).noRipple { vm.openSheet(Sheet.PlaylistMenu(id)) },
                contentAlignment = Alignment.Center
            ) {
                DotsIcon(Color(0xFF1C1C1E), 22.dp)
            }
        }

        val cur = vm.tracks.firstOrNull { it.id == vm.currentId }
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, bottom = 10.dp),
            horizontalArrangement = if (cur != null) Arrangement.spacedBy(8.dp) else Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            BarCircle(Modifier.noRipple { onTab(2) }) {
                PlaylistsIcon(C.Red, Color(0xFF28262E), 22.dp)
            }
            if (cur != null) {
                val shape = RoundedCornerShape(23.dp)
                Row(
                    Modifier
                        .weight(1f)
                        .height(46.dp)
                        .clip(shape)
                        .background(PageBarBg)
                        .border(1.dp, PageBarLine, shape)
                        .noRipple(onMini)
                        .padding(start = 6.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Cover(cur, 34.dp, RoundedCornerShape(7.dp))
                    Spacer(Modifier.width(6.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            cur.title,
                            color = Color.White,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            cur.artist,
                            color = Color(0xB3FFFFFF),
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(Modifier.width(34.dp).height(38.dp).noRipple { vm.togglePlay() }, contentAlignment = Alignment.Center) {
                        SvgIcon(if (vm.isPlaying) Ic.PAUSE else Ic.PLAY, 20.dp, Color.White, filled = true)
                    }
                    Box(Modifier.width(34.dp).height(38.dp).noRipple { vm.next() }, contentAlignment = Alignment.Center) {
                        SvgIcon(Ic.FW, 20.dp, Color.White, filled = true)
                    }
                }
            }
            BarCircle(Modifier.noRipple { onTab(3) }) {
                SvgIcon(Ic.SEARCH, 22.dp, C.Red, stroke = 2.2f)
            }
        }
    }
}

@Composable
private fun BarCircle(modifier: Modifier, content: @Composable () -> Unit) {
    Box(
        modifier
            .size(46.dp)
            .clip(CircleShape)
            .background(PageBarBg)
            .border(1.dp, PageBarLine, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}
