package com.enmusic.app.ui

import android.graphics.Bitmap
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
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
import com.enmusic.app.data.OnlineApi
import com.enmusic.app.data.Track
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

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

/** Подпись статистики под названием: «12 треков • 42 мин». Длительность берётся из Track.dur (мс), только если она больше 0. */
private fun statsLine(list: List<Track>): String {
    val count = plr(list.size)
    val totalMs = list.sumOf { if (it.dur > 0L) it.dur else 0L }
    if (totalMs <= 0L) return count
    val min = ((totalMs + 30_000L) / 60_000L).toInt().coerceAtLeast(1)
    val time = if (min >= 60) {
        val h = min / 60
        val m = min % 60
        if (m == 0) "$h ч" else "$h ч $m мин"
    } else {
        "$min мин"
    }
    return "$count • $time"
}

private fun albumSub(a: OnlineApi.Album): String {
    val kind = when (a.kind) {
        "single" -> "Сингл"
        "ep" -> "EP"
        else -> "Альбом"
    }
    return if (a.year > 0) kind + " · " + a.year else kind
}

private val SKEL_BASE = Color(0x14FFFFFF)
private val SKEL_GLOW = Color(0x33FFFFFF)
private val ROW_CARD = 140.dp
private val ROW_AVATAR = 104.dp

/** Общая фаза блика (0..1): тот же ритм, что у Shimmer.kt и Главной. */
@Composable
private fun rememberPlPhase(): State<Float> {
    val tr = rememberInfiniteTransition(label = "pl_skel")
    return tr.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1150, easing = LinearEasing)),
        label = "pl_skel_p"
    )
}

/** Серая «косточка» скелетона с бегущим бликом. Фаза читается только при рисовании. */
private fun Modifier.plBone(phase: State<Float>, shape: Shape): Modifier = this
    .clip(shape)
    .background(SKEL_BASE)
    .drawBehind {
        val w = size.width
        val left = -w + 2f * w * phase.value
        drawRect(
            Brush.horizontalGradient(
                listOf(Color.Transparent, SKEL_GLOW, Color.Transparent),
                startX = left,
                endX = left + w
            )
        )
    }

/** Заглушка вместо пустого списка треков, пока страница грузится. */
@Composable
private fun TracksSkeleton(rows: Int = 6) {
    val ph = rememberPlPhase()
    val bar = RoundedCornerShape(8.dp)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        repeat(rows) {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp).plBone(ph, RoundedCornerShape(10.dp)))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Box(Modifier.fillMaxWidth(0.62f).height(16.dp).plBone(ph, bar))
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth(0.4f).height(13.dp).plBone(ph, bar))
                }
            }
        }
    }
}

/** Заглушка вместо рядов «Альбомы» и «Похожие исполнители», пока страница артиста грузится. */
@Composable
private fun CardsRowSkeleton() {
    val ph = rememberPlPhase()
    val bar = RoundedCornerShape(8.dp)
    Column {
        Box(
            Modifier
                .padding(start = 16.dp, top = 20.dp, bottom = 10.dp)
                .size(150.dp, 22.dp)
                .plBone(ph, bar)
        )
        Row(
            Modifier.padding(start = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            repeat(3) {
                Column(Modifier.width(ROW_CARD)) {
                    Box(Modifier.size(ROW_CARD).plBone(ph, RoundedCornerShape(12.dp)))
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.size(100.dp, 14.dp).plBone(ph, bar))
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.size(64.dp, 12.dp).plBone(ph, bar))
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        color = Color.White,
        fontSize = 22.sp,
        fontWeight = FontWeight.ExtraBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 10.dp)
    )
}

/** Горизонтальный ряд квадратных карточек релизов (альбомы, синглы и EP); нажатие открывает релиз. */
@Composable
private fun ReleasesRow(title: String, items: List<OnlineApi.Album>, onOpen: (OnlineApi.Album) -> Unit) {
    val uniq = items.distinctBy { it.id }
    if (uniq.isEmpty()) return
    Column {
        SectionTitle(title)
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(uniq, key = { it.id }) { a ->
                val shape = RoundedCornerShape(12.dp)
                Column(Modifier.width(ROW_CARD).noRipple { onOpen(a) }) {
                    Box(
                        Modifier
                            .size(ROW_CARD)
                            .clip(shape)
                            .border(1.dp, Color(0x1FFFFFFF), shape)
                    ) {
                        CoverImage(coverTrack("album:" + a.id, a.cover), Modifier.fillMaxSize())
                    }
                    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            a.title,
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (a.explicit) {
                            Spacer(Modifier.width(5.dp))
                            ExBadge()
                        }
                    }
                    Text(
                        albumSub(a),
                        color = Color(0xFF97939F),
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 1.dp)
                    )
                }
            }
        }
    }
}

/** Горизонтальный ряд «Похожие исполнители»: круглые аватары с именем; нажатие открывает страницу артиста по id. */
@Composable
private fun RelatedRow(title: String, items: List<OnlineApi.Artist>, onOpen: (OnlineApi.Artist) -> Unit) {
    val uniq = items.distinctBy { it.key }
    if (uniq.isEmpty()) return
    Column {
        SectionTitle(title)
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            items(uniq, key = { it.key }) { a ->
                Column(
                    Modifier.width(ROW_AVATAR).noRipple { onOpen(a) },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Box(
                        Modifier
                            .size(ROW_AVATAR)
                            .clip(CircleShape)
                            .border(1.dp, Color(0x1FFFFFFF), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        if (a.cover.isNotEmpty()) {
                            CoverImage(coverTrack("artist:" + a.key, a.cover), Modifier.fillMaxSize())
                        } else {
                            val g = gradFor(a.name)
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .background(Brush.linearGradient(listOf(g.first, g.second))),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    a.name.trim().take(1).uppercase(),
                                    color = Color.White,
                                    fontSize = 36.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    Text(
                        a.name,
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            }
        }
    }
}

// ---------- Рекомендации внутри пользовательского плейлиста ----------

private const val REC_COUNT = 5

private val REFRESH_ICON = listOf("M23 4v6h-6M20.49 15a9 9 0 1 1-2.12-9.36L23 10")

/** Состояние блока «Рекомендации»: живёт на уровне страницы, чтобы не терялось при прокрутке списка. */
private class RecState {
    /** Пятёрка, которая показана сейчас. */
    var shown by mutableStateOf<List<Track>>(emptyList())
    var busy by mutableStateOf(false)
    var failed by mutableStateOf(false)

    /** Ранжированные кандидаты от OnlineHub.similarTracks и id всего, что уже показывалось. */
    var pool: List<Track> = emptyList()
    val seen = HashSet<String>()
    var round = 0
    val spin = Animatable(0f)
}

/** Берёт из пула до want новых треков; когда пул кончается, просит у хаба следующий раунд кандидатов. */
private suspend fun RecState.fill(vm: AppViewModel, playlist: List<Track>, want: Int): List<Track> {
    val ids = playlist.map { it.id }.toHashSet()
    fun avail(): List<Track> = pool.filter { it.id !in ids && it.id !in seen }
    var tries = 0
    while (avail().size < want && tries < 2 && round < 6) {
        val res = vm.hub.similarTracks(playlist, ids + seen, round)
        round++
        tries++
        pool = (pool + res).distinctBy { it.id }
    }
    return avail().take(want)
}

/** Кнопка ↻: подгружает следующие 5 новых треков; иконка плавно вращается, пока идёт загрузка. */
private fun RecState.refresh(scope: CoroutineScope, vm: AppViewModel, playlist: () -> List<Track>) {
    if (busy) return
    busy = true
    failed = false
    scope.launch {
        val work = launch {
            try {
                val batch = fill(vm, playlist(), REC_COUNT)
                if (batch.isEmpty()) {
                    failed = true
                } else {
                    batch.forEach { seen.add(it.id) }
                    shown = batch
                }
            } finally {
                busy = false
            }
        }
        spin.animateTo(spin.value + 360f, tween(650, easing = FastOutSlowInEasing))
        while (work.isActive) spin.animateTo(spin.value + 360f, tween(900, easing = LinearEasing))
    }
}

/** Кнопка +: трек добавляется в плейлист, а на его место встаёт следующий кандидат из пула. */
private fun RecState.add(scope: CoroutineScope, vm: AppViewModel, plId: String, t: Track, playlist: () -> List<Track>) {
    vm.addSuggested(plId, t)
    val pl = playlist().let { if (it.any { x -> x.id == t.id }) it else it + t }
    val ids = pl.map { it.id }.toHashSet()
    val next = pool.firstOrNull { it.id !in ids && it.id !in seen }
    if (next != null) {
        seen.add(next.id)
        shown = shown.map { if (it.id == t.id) next else it }
        return
    }
    shown = shown.filter { it.id != t.id }
    if (busy) return
    busy = true
    scope.launch {
        try {
            val more = fill(vm, pl, 1)
            more.forEach { seen.add(it.id) }
            shown = shown + more
        } finally {
            busy = false
        }
    }
}

@Composable
private fun RecsSection(vm: AppViewModel, st: RecState, onRefresh: () -> Unit, onAdd: (Track) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 14.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "Рекомендации",
                    color = Color.White,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.ExtraBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "Похожие по жанру, ритму и исполнителям",
                    color = Color(0xA6FFFFFF),
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(Color(0x33FFFFFF))
                    .noRipple { onRefresh() },
                contentAlignment = Alignment.Center
            ) {
                Box(Modifier.graphicsLayer { rotationZ = st.spin.value }) {
                    SvgIcon(REFRESH_ICON, 20.dp, Color.White, stroke = 2.2f)
                }
            }
        }
        val shown = st.shown
        if (shown.isEmpty() && st.busy) {
            TracksSkeleton(REC_COUNT)
        } else if (shown.isEmpty()) {
            Text(
                if (st.failed) "Не удалось подобрать треки.\nНажмите ↻, чтобы повторить." else "Подбираем треки…",
                color = Color(0xA6FFFFFF),
                fontSize = 15.sp,
                lineHeight = 22.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp)
            )
        } else {
            Column(Modifier.alpha(if (st.busy) 0.55f else 1f)) {
                shown.forEachIndexed { i, t ->
                    RecRow(
                        t,
                        last = i == shown.lastIndex,
                        onPlay = { vm.play(shown, t.id) },
                        onAdd = { onAdd(t) }
                    )
                }
            }
        }
    }
}

@Composable
private fun RecRow(t: Track, last: Boolean, onPlay: () -> Unit, onAdd: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                val lh = 1.dp.toPx()
                val s = 16.dp.toPx()
                val w = size.width - 32.dp.toPx()
                drawRect(Color(0x3DFFFFFF), Offset(s, 0f), Size(w, lh))
                if (last) drawRect(Color(0x3DFFFFFF), Offset(s, size.height - lh), Size(w, lh))
            }
            .noRipple(onPlay)
            .padding(start = 16.dp, end = 16.dp, top = 9.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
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
            Text(
                t.artist,
                color = Color(0xA6FFFFFF),
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp)
            )
        }
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(Color(0x33FFFFFF))
                .noRipple(onAdd),
            contentAlignment = Alignment.Center
        ) {
            SvgIcon(Ic.PLUS, 18.dp, Color.White)
        }
    }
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
    val isArtist = vm.isArtistPage(id)
    val page = if (isArtist) vm.artistPageOf(id) else null
    val loading = vm.plLoading(id) || page?.loading == true
    val isUser = vm.isUserPl(id)
    val name = vm.plName(id)
    val isMix = vm.isMixPage(id)
    val mix = if (isMix) vm.mixOf(id) else null
    // живая обложка Apple Music: у подборки она в OnlineMix.videoUrl, у альбома в каталоге найденных видео
    val videoUrl = when {
        mix != null -> mix.videoUrl
        vm.isAlbumPage(id) -> vm.albumOf(id)?.let { vm.hub.albumVideoUrl(it.id) }.orEmpty()
        else -> ""
    }
    // карточки витрины открываются без треков: обложка берётся из самой карточки, чтобы не прыгать при догрузке
    val coverT: Track? = if (mix != null && mix.id.startsWith("am:") && mix.cover.isNotEmpty()) {
        remember(mix.id, mix.cover) { coverTrack("mix:" + mix.id, mix.cover) }
    } else {
        top
    }
    // своя прокрутка у каждой страницы: позиция одного плейлиста не переносится на другой
    val listState = remember(id) { LazyListState() }
    val sw = LocalConfiguration.current.screenWidthDp
    val headH = minOf(sw, 480).dp
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    // «Рекомендации»: только в пользовательском плейлисте и только когда в нём есть хотя бы один трек
    val scope = rememberCoroutineScope()
    val rec = remember(id) { RecState() }
    val curList by rememberUpdatedState(list)
    val showRecs = isUser && list.isNotEmpty()
    LaunchedEffect(id, showRecs) {
        if (showRecs && rec.shown.isEmpty() && !rec.busy) rec.refresh(scope, vm) { curList }
    }

    var small by remember(coverT?.id) { mutableStateOf(coverT?.let { CoverCache.peek(it) }) }
    LaunchedEffect(coverT?.id) {
        if (coverT != null && small == null) small = CoverCache.load(ctx, coverT)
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
                        if (coverT != null) {
                            PageCover(coverT)
                            // живое видео поверх обложки: пока нет первого кадра, оно прозрачное и видна обычная обложка
                            if (videoUrl.isNotEmpty()) {
                                AnimatedBannerVideo(url = videoUrl, active = true, modifier = Modifier.fillMaxSize())
                            }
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
                        if (list.isEmpty()) (if (loading) "Загрузка…" else plr(0)) else statsLine(list),
                        color = Color(0xC7FFFFFF),
                        fontSize = if (list.isEmpty()) 19.sp else 15.sp,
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
            if (list.isEmpty() && loading) {
                item { TracksSkeleton() }
            } else if (list.isEmpty()) {
                item {
                    Text(
                        if (vm.isArtistPage(id)) "Треки не найдены."
                        else if (mix != null && vm.hub.cardFailed(mix.id)) "Не удалось загрузить треки.\nВернитесь назад и откройте снова."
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
            if (showRecs) {
                item(key = "user_recs") {
                    RecsSection(
                        vm,
                        rec,
                        onRefresh = { rec.refresh(scope, vm) { curList } },
                        onAdd = { t -> rec.add(scope, vm, id, t) { curList } }
                    )
                }
            }
            if (page != null) {
                val albums = page.albums.toList()
                val singles = page.singles.toList()
                val related = page.related.toList()
                if (albums.isNotEmpty()) {
                    item(key = "artist_albums") {
                        ReleasesRow("Альбомы", albums) { vm.openAlbum(it) }
                    }
                }
                if (singles.isNotEmpty()) {
                    item(key = "artist_singles") {
                        ReleasesRow("Синглы и EP", singles) { vm.openAlbum(it) }
                    }
                }
                if (related.isNotEmpty()) {
                    item(key = "artist_related") {
                        RelatedRow("Похожие исполнители", related) { vm.openArtistResult(it) }
                    }
                }
                if (loading && albums.isEmpty() && singles.isEmpty() && related.isEmpty()) {
                    item(key = "artist_skeleton") { CardsRowSkeleton() }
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
