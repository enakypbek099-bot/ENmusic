package com.enmusic.app.ui

import android.os.Build
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.AppViewModel
import com.enmusic.app.Sheet
import com.enmusic.app.data.CoverCache
import com.enmusic.app.data.OnlineHub
import com.enmusic.app.data.OnlineMix
import com.enmusic.app.data.OnlineRow
import com.enmusic.app.data.Track

private val GRU: Map<String, String> = mapOf(
    "pop" to "Поп",
    "rock" to "Рок",
    "hip-hop" to "Хип-хоп",
    "hip hop" to "Хип-хоп",
    "rap" to "Рэп",
    "hip-hop/rap" to "Хип-хоп/Рэп",
    "r&b" to "R&B",
    "r&b/soul" to "R&B/Соул",
    "soul" to "Соул",
    "alternative" to "Альтернатива",
    "alternative rock" to "Альт-рок",
    "indie" to "Инди",
    "indie pop" to "Инди-поп",
    "indie rock" to "Инди-рок",
    "electronic" to "Электронная музыка",
    "electronica" to "Электронная музыка",
    "dance" to "Танцевальная музыка",
    "classical" to "Классика",
    "jazz" to "Джаз",
    "blues" to "Блюз",
    "country" to "Кантри",
    "folk" to "Фолк",
    "metal" to "Метал",
    "punk" to "Панк",
    "soundtrack" to "Саундтрек",
    "latin" to "Латиноамериканская музыка",
    "reggae" to "Регги",
    "world" to "Мировая музыка",
    "disco" to "Диско",
    "house" to "Хаус",
    "techno" to "Техно",
    "ambient" to "Эмбиент",
    "chanson" to "Шансон",
    "easy listening" to "Лёгкая музыка",
    "singer/songwriter" to "Автор-исполнитель",
    "children's music" to "Детская музыка",
    "k-pop" to "K-pop",
    "j-pop" to "J-pop",
    "kazakh pop" to "Казахский поп",
    "russian pop" to "Русский поп",
    "pop/rock" to "Поп/Рок",
    "lounge" to "Лаунж",
    "funk" to "Фанк",
    "gospel" to "Госпел",
    "trap" to "Трэп",
    "other" to "Другое",
    "unknown" to "Неизвестно"
)

fun ruG(s: String): String {
    val r = s.replace("&amp;", "&")
    val whole = GRU[r.trim().lowercase()]
    if (whole != null) return whole
    val sep = Regex("\\s*[;,/]\\s*")
    val sb = StringBuilder()
    var last = 0
    for (m in sep.findAll(r)) {
        val part = r.substring(last, m.range.first)
        sb.append(GRU[part.trim().lowercase()] ?: part)
        sb.append(m.value)
        last = m.range.last + 1
    }
    val tail = r.substring(last)
    sb.append(GRU[tail.trim().lowercase()] ?: tail)
    return sb.toString()
}

private val SATURATE = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(1.8f) })

@Composable
fun HomeScreen(vm: AppViewModel, state: LazyListState, onAdd: () -> Unit) {
    if (vm.onlineOn) OnlineHome(vm, state) else LocalHome(vm, state, onAdd)
}

/**
 * Меню «...» трека. Онлайн-трек временно кладётся в vm.tracks (так же делает vm.play),
 * иначе SongMenu не найдёт его по id.
 */
private fun songMenu(vm: AppViewModel, t: Track) {
    if (t.online && vm.tracks.none { it.id == t.id }) vm.tracks.add(t)
    vm.openSheet(Sheet.SongMenu(t.id))
}

/** Служебный «трек», нужный только чтобы загрузить картинку по URL через CoverCache (подборки, артисты). */
internal fun coverTrack(key: String, url: String): Track = Track(
    id = "cv:" + key + ":" + url.hashCode(),
    uri = "",
    fname = "",
    title = "",
    artist = "",
    genre = "",
    lib = false,
    online = true,
    cover = url
)

@Composable
private fun LocalHome(vm: AppViewModel, state: LazyListState, onAdd: () -> Unit) {
    val all = vm.tracks.filter { !it.online }
    val lib = all.filter { it.lib }
    val genres = lib.groupBy { it.genre }
    val artists = lib.groupBy { it.artist }.entries.take(10).map { it.key to it.value }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 170.dp
    LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(bottom = bottom)) {
        item { Header("Главная", true) }
        item {
            Text(
                "Исполнители",
                color = Color(0xFF97939F),
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold,
                lineHeight = 22.sp,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 12.dp)
            )
        }
        if (all.isEmpty()) {
            item { EmptyHome(onAdd) }
        } else {
            if (artists.isNotEmpty()) {
                item {
                    val heroItems = artists.map { (artist, list) ->
                        HeroItem(
                            key = list.first().id,
                            title = list.first().title,
                            subtitle = artist,
                            label = "Из вашей медиатеки",
                            count = list.size,
                            art = list,
                            onClick = { vm.play(list, list.first().id) }
                        )
                    }
                    HeroRow(heroItems)
                }
            }
            val pages = topPages(lib, vm.plays)
            if (pages.isNotEmpty()) {
                item(key = "top_new") {
                    TopNewSection(
                        title = "Лучшие новые треки",
                        pages = pages,
                        onPlay = { t -> vm.play(lib, t.id) },
                        onMenu = { t -> songMenu(vm, t) },
                        onHeader = null
                    )
                }
            }
            genres.entries.forEach { e ->
                item(key = "genre:" + e.key) {
                    GenreSection(vm, e.key, e.value) { t -> vm.play(lib, t.id) }
                }
            }
        }
    }
}

// ---------- Онлайн сервис ----------

@Composable
private fun OnlineHome(vm: AppViewModel, state: LazyListState) {
    val hub = vm.hub
    LaunchedEffect(Unit) { vm.ensureOnline() }
    val status = hub.status
    // готовые подборки-плейлисты: крупные баннеры и средние квадратные карточки
    val heroMixes = hub.heroMixes()
    val cardMixes = hub.cardMixes()
    val top = hub.boost(hub.top.toList())
    val kzList = hub.boost(hub.kz.toList())
    val worldList = hub.boost(hub.world.toList())
    // только ключевые жанры (Поп, Рэп/Хип-хоп): длинная лента из десятков жанров убрана
    val genres = hub.genres.toList().take(2)
    val pages = top.take(ROWS_PER_PAGE * MAX_PAGES).chunked(ROWS_PER_PAGE)
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 170.dp
    LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(bottom = bottom)) {
        item { Header("Главная", true) }
        if (heroMixes.isEmpty() && cardMixes.isEmpty() && top.isEmpty() && kzList.isEmpty()) {
            item(key = "online_state") {
                if (status == OnlineHub.Status.ERROR) {
                    OnlineError { hub.reload() }
                } else {
                    Text(
                        "Загрузка…",
                        color = C.Mut,
                        fontSize = 16.sp,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp)
                    )
                }
            }
        } else {
            // 1. верхний баннер: готовые плейлисты (Топ-100 Казахстан / Россия / Мир, рекомендации)
            if (heroMixes.isNotEmpty()) {
                item(key = "online_caption") {
                    Text(
                        "Хиты сейчас",
                        color = Color(0xFF97939F),
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                        lineHeight = 22.sp,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 12.dp)
                    )
                }
                item(key = "online_hero") {
                    HeroRow(heroMixes.map { m -> mixHero(vm, m) })
                }
            }
            // 2. Лучшие новые треки (отдельные песни)
            if (pages.isNotEmpty()) {
                item(key = "top_new") {
                    TopNewSection(
                        title = "Лучшие новые треки",
                        pages = pages,
                        onPlay = { t -> vm.play(top, t.id) },
                        onMenu = { t -> songMenu(vm, t) },
                        onHeader = { vm.openPlaylist("topnew") }
                    )
                }
            }
            // 3. Средние квадратные карточки: Фонк-микс и жанровые подборки, открывают плейлист
            if (cardMixes.isNotEmpty()) {
                item(key = "online_mixes") { MixCardsSection(vm, "Подборки для вас", cardMixes) }
            }
            // 4-9. Отдельные песни: компактные ряды «4 строки × 5 страниц»
            item(key = "online_rec") { OnlineRowSection(vm, hub.rec, "Рекомендации для вас") }
            item(key = "online_kz") { StaticSection(vm, "Хиты Казахстана", kzList) }
            item(key = "online_world") { StaticSection(vm, "Мировые хиты", worldList) }
            item(key = "online_phonk") { OnlineRowSection(vm, hub.phonk, "Фонк и энергия") }
            genres.forEach { row ->
                item(key = "online_genre:" + row.id) { OnlineRowSection(vm, row, ruG(row.name)) }
            }
        }
    }
}

/** Готовый список песен (хиты регионов): формат «4 строки × до 5 страниц». */
@Composable
private fun StaticSection(vm: AppViewModel, title: String, list: List<Track>) {
    val pages = list.take(ROWS_PER_PAGE * MAX_PAGES).chunked(ROWS_PER_PAGE)
    if (pages.isEmpty()) return
    TopNewSection(
        title = title,
        pages = pages,
        onPlay = { t -> vm.play(list, t.id) },
        onMenu = { t -> songMenu(vm, t) },
        onHeader = null
    )
}

/** Ряд онлайн-каталога (жанр, рекомендации, подборка по запросу): компактный список 4×5. */
@Composable
private fun OnlineRowSection(vm: AppViewModel, row: OnlineRow, title: String = row.name) {
    LaunchedEffect(row) { vm.hub.ensureRow(row) }
    val tracks = row.tracks.toList()
    val loading = row.loading
    val done = row.done
    val need = ROWS_PER_PAGE * MAX_PAGES
    // догружаем, пока не наберётся 20 треков
    LaunchedEffect(tracks.size, loading, done) {
        if (tracks.isNotEmpty() && tracks.size < need && !loading && !done) vm.hub.loadMore(row)
    }
    if (tracks.isEmpty()) {
        if (!done) {
            Text(
                "$title…",
                color = C.Mut,
                fontSize = 14.sp,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)
            )
        }
        return
    }
    val pages = tracks.take(need).chunked(ROWS_PER_PAGE)
    TopNewSection(
        title = title,
        pages = pages,
        onPlay = { t -> vm.play(tracks, t.id) },
        onMenu = { t -> songMenu(vm, t) },
        onHeader = null
    )
}

// ---------- Подборки-плейлисты ----------

/** Картинка подборки: её собственная обложка, а если пуста, то обложка первого трека. */
private fun mixArt(m: OnlineMix): Track =
    if (m.cover.isNotEmpty()) coverTrack("mix:" + m.id, m.cover)
    else m.tracks.firstOrNull { it.cover.isNotEmpty() } ?: m.tracks.first()

private fun mixLabel(m: OnlineMix): String = when (m.kind) {
    "chart" -> "Чарт"
    "rec" -> "Для вас"
    else -> "Подборка"
}

private fun mixHero(vm: AppViewModel, m: OnlineMix): HeroItem = HeroItem(
    key = "mix:" + m.id,
    title = m.title,
    subtitle = m.subtitle,
    label = mixLabel(m),
    count = m.tracks.size,
    art = listOf(mixArt(m)) + m.tracks.take(5),
    onClick = { vm.openMix(m) }
)

private val HOME_CARD: Dp = 156.dp

/** Горизонтальный ряд средних квадратных карточек-плейлистов: нажатие открывает PlaylistPage. */
@Composable
private fun MixCardsSection(vm: AppViewModel, title: String, mixes: List<OnlineMix>) {
    val uniq = mixes.distinctBy { it.id }
    if (uniq.isEmpty()) return
    Column {
        Text(
            title,
            color = Color.White,
            fontSize = 24.sp,
            fontWeight = FontWeight.ExtraBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp)
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(bottom = 14.dp)
        ) {
            items(uniq, key = { it.id }) { m ->
                HomeCard(mixArt(m), m.title, m.subtitle) { vm.openMix(m) }
            }
        }
    }
}

@Composable
private fun HomeCard(art: Track, title: String, subtitle: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(Modifier.width(HOME_CARD).noRipple(onClick)) {
        Box(
            Modifier
                .size(HOME_CARD)
                .clip(shape)
                .border(1.dp, Color(0x1FFFFFFF), shape)
        ) {
            CoverImage(art, Modifier.fillMaxSize())
        }
        Text(
            title,
            color = Color.White,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp)
        )
        Text(
            subtitle,
            color = Color(0xFF97939F),
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 1.dp)
        )
    }
}

@Composable
private fun OnlineError(onRetry: () -> Unit) {
    val shape = RoundedCornerShape(26.dp)
    Column(
        Modifier
            .padding(horizontal = 16.dp, vertical = 30.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xD91E1E22))
            .border(1.dp, Color(0x12FFFFFF), shape)
            .padding(horizontal = 18.dp, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Не удалось загрузить онлайн каталог.\nПроверьте интернет.",
            color = C.Mut,
            fontSize = 14.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        PillButton("Повторить", listOf("M20 12a8 8 0 1 1 -2.4 -5.7M20 4v5h-5"), onClick = onRetry)
    }
}

@Composable
private fun EmptyHome(onAdd: () -> Unit) {
    val shape = RoundedCornerShape(26.dp)
    Column(
        Modifier
            .padding(horizontal = 16.dp, vertical = 30.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(Color(0xD91E1E22))
            .border(1.dp, Color(0x12FFFFFF), shape)
            .padding(horizontal = 18.dp, vertical = 26.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "Здесь пока пусто.\nДобавьте свои треки с телефона.",
            color = C.Mut,
            fontSize = 14.sp,
            textAlign = TextAlign.Center
        )
        Spacer(Modifier.height(16.dp))
        PillButton("Добавить музыку", Ic.PLUS, onClick = onAdd)
    }
}

// ---------- Крупные баннеры ----------

/** Один крупный баннер: подборка-плейлист (онлайн) или исполнитель из медиатеки (офлайн). */
private class HeroItem(
    val key: String,
    val title: String,
    val subtitle: String,
    val label: String,
    val count: Int,
    val art: List<Track>,
    val onClick: () -> Unit
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HeroRow(list: List<HeroItem>) {
    val rowState = rememberLazyListState()
    val fling = rememberSnapFlingBehavior(rowState)
    val sw = LocalConfiguration.current.screenWidthDp
    val w = minOf(sw * 0.8f, 340f).dp
    val h = w * 1.2f
    val uniq = list.distinctBy { it.key }
    LazyRow(
        state = rowState,
        flingBehavior = fling,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.padding(bottom = 22.dp)
    ) {
        items(uniq, key = { it.key }) { item ->
            HeroCard(item, w, h)
        }
    }
}

private fun peekHero(list: List<Track>): ImageBitmap? {
    for (t in list) {
        val b = CoverCache.peekBig(t)
        if (b != null) return b
    }
    return null
}

@Composable
private fun HeroArt(key: String, bmp: ImageBitmap?, modifier: Modifier, saturate: Boolean = false) {
    Box(modifier.background(CoverBase)) {
        FadeImage(bmp, Modifier.fillMaxSize(), if (saturate) SATURATE else null, key)
    }
}

@Composable
private fun HeroCard(item: HeroItem, w: Dp, h: Dp) {
    val ctx = LocalContext.current
    val list = item.art
    val top = list.first()
    var bmp by remember(item.key, top.id, list.size) { mutableStateOf(peekHero(list)) }
    LaunchedEffect(item.key, top.id, list.size) {
        if (bmp == null) {
            var r = CoverCache.loadBig(ctx, top)
            if (r == null) {
                for (t in list) {
                    if (t.id == top.id) continue
                    r = CoverCache.loadBig(ctx, t)
                    if (r != null) break
                }
            }
            bmp = r
        }
    }
    val shape = RoundedCornerShape(28.dp)
    Box(
        Modifier
            .size(w, h)
            .clip(shape)
            .border(1.dp, Color(0x1FFFFFFF), shape)
            .noRipple(item.onClick)
    ) {
        HeroArt(item.key, bmp, Modifier.fillMaxSize())
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(0.55f to Color.Transparent, 1f to Color(0x61000000)))
        )
        HeroCaption(item.key, item.title, item.subtitle, item.label, item.count, bmp, w, h)
    }
}

@Composable
private fun BoxScope.HeroCaption(
    key: String,
    title: String,
    subtitle: String,
    label: String,
    count: Int,
    bmp: ImageBitmap?,
    w: Dp,
    h: Dp
) {
    val density = LocalDensity.current
    var capH by remember { mutableStateOf(92.dp) }
    val shape = RoundedCornerShape(22.dp)
    val edge = Brush.linearGradient(
        colorStops = arrayOf(
            0f to Color(0x4DFFFFFF),
            0.38f to Color.Transparent,
            0.62f to Color.Transparent,
            1f to Color(0x2EFFFFFF)
        )
    )
    Box(
        Modifier
            .align(Alignment.BottomCenter)
            .padding(10.dp)
            .fillMaxWidth()
            .clip(shape)
            .onSizeChanged { capH = with(density) { it.height.toDp() } }
    ) {
        if (Build.VERSION.SDK_INT >= 31) {
            Box(Modifier.matchParentSize()) {
                Box(
                    Modifier
                        .requiredSize(w, h)
                        .offset(x = (-10).dp, y = -(h - 10.dp - capH))
                        .blur(20.dp)
                ) {
                    HeroArt(key, bmp, Modifier.fillMaxSize(), saturate = true)
                }
            }
        } else {
            Box(Modifier.matchParentSize().background(Color(0x66000000)))
        }
        Box(
            Modifier
                .matchParentSize()
                .background(Brush.linearGradient(listOf(Color(0x1CFFFFFF), Color(0x05FFFFFF), Color(0x12FFFFFF))))
                .border(1.dp, edge, shape)
        )
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 13.dp, bottom = 14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    label,
                    color = Color(0xB8FFFFFF),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (count > 0) {
                    Spacer(Modifier.width(10.dp))
                    Text(plr(count), color = Color(0xD9FFFFFF), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
            Text(
                title,
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
            Text(
                subtitle,
                color = Color(0xD9FFFFFF),
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun GenreSection(vm: AppViewModel, name: String, list: List<Track>, onPlay: (Track) -> Unit) {
    val pages = list.take(ROWS_PER_PAGE * MAX_PAGES).chunked(ROWS_PER_PAGE)
    if (pages.isEmpty()) return
    TopNewSection(
        title = ruG(name),
        pages = pages,
        onPlay = onPlay,
        onMenu = { t -> songMenu(vm, t) },
        onHeader = null
    )
}

// ---------- Компактные ряды песен: 4 строки × 5 страниц ----------

private const val MIN_PLAYS = 5      // треки, прослушанные столько раз и больше, идут первыми
private const val ROWS_PER_PAGE = 4  // строк на одной странице
private const val MAX_PAGES = 5      // максимум 5 страниц

private fun topPages(lib: List<Track>, plays: Map<String, Int>): List<List<Track>> {
    val loved = lib
        .filter { (plays[it.id] ?: 0) >= MIN_PLAYS }
        .sortedByDescending { plays[it.id] ?: 0 }
    val lovedIds = loved.map { it.id }.toSet()
    val fresh = lib.filter { it.id !in lovedIds }.sortedByDescending { it.ord }
    return (loved + fresh)
        .take(ROWS_PER_PAGE * MAX_PAGES)
        .chunked(ROWS_PER_PAGE)
}

@Composable
private fun TopNewSection(
    title: String,
    pages: List<List<Track>>,
    onPlay: (Track) -> Unit,
    onMenu: (Track) -> Unit,
    onHeader: (() -> Unit)?
) {
    val rowState = rememberLazyListState()
    val fling = rememberSnapFlingBehavior(rowState)
    val sw = LocalConfiguration.current.screenWidthDp
    // страница чуть уже экрана, чтобы был виден край следующей
    val pageW = if (pages.size > 1) (sw - 74).dp else (sw - 32).dp
    val headMod = if (onHeader != null) Modifier.noRipple(onHeader) else Modifier
    Column {
        Row(
            headMod.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                color = Color.White,
                fontSize = 24.sp,
                fontWeight = FontWeight.ExtraBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (onHeader != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    "\u203A",
                    color = Color(0xFF97939F),
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold
                )
            }
        }
        LazyRow(
            state = rowState,
            flingBehavior = fling,
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(bottom = 14.dp)
        ) {
            items(pages.size, key = { "top_page_$it" }) { i ->
                Column(Modifier.width(pageW)) {
                    pages[i].forEachIndexed { idx, t ->
                        TopTrackRow(t, idx > 0, { onPlay(t) }, { onMenu(t) })
                    }
                }
            }
        }
    }
}

/** Строка песни на Главной: справа только «...» (SongMenu), без кнопки скачивания. */
@Composable
private fun TopTrackRow(t: Track, divider: Boolean, onPlay: () -> Unit, onMenu: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                if (divider) {
                    val x = 60.dp.toPx()
                    drawRect(C.Line, Offset(x, 0f), Size(size.width - x, 1.dp.toPx()))
                }
            }
            .noRipple(onPlay)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Cover(t, 48.dp, RoundedCornerShape(10.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    t.title,
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (t.exp) {
                    Spacer(Modifier.width(6.dp))
                    ExBadge()
                }
            }
            Text(
                t.artist,
                color = Color(0xFF97939F),
                fontSize = 16.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Box(Modifier.width(38.dp).height(38.dp).noRipple(onMenu), contentAlignment = Alignment.Center) {
            DotsIcon(Color(0xD9FFFFFF), 26.dp)
        }
    }
}
