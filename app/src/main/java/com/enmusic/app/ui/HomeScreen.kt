package com.enmusic.app.ui

import android.os.Build
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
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
import com.enmusic.app.data.AppleCard
import com.enmusic.app.data.AppleShelf
import com.enmusic.app.data.CoverCache
import com.enmusic.app.data.OnlineApi
import com.enmusic.app.data.OnlineHub
import com.enmusic.app.data.OnlineMix
import com.enmusic.app.data.OnlineRow
import com.enmusic.app.data.Track
import kotlinx.coroutines.launch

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
    val myLists = userPlaylistCards(vm)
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
            if (myLists.isNotEmpty()) {
                item(key = "cards_my_playlists") { CardsRow("Ваши плейлисты", myLists) }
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
    // витрина Apple Music kz: полки в порядке страницы music.apple.com/kz/new?l=ru (до «Новых выпусков радиошоу»)
    val shelves = hub.shelves.toList()
    val open: (AppleCard) -> Unit = { c -> vm.openCard(c) }
    val heroCards = shelves.filter { it.kind == "hero" }.flatMap { it.cards }
    // большие баннеры: только баннеры витрины Apple Music в её порядке (свои плейлисты живут на вкладке «Плейлисты»)
    val heroItems = heroCards.map { c -> cardHero(c, open) }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 170.dp
    // запасная Главная: витрины нет, попытка её загрузки закончилась, но данные loadHome() (чарты, подборки) уже есть
    val showFallback = shelves.isEmpty() && hub.appleDone &&
        (hub.top.isNotEmpty() || hub.kz.isNotEmpty() || hub.world.isNotEmpty() || hub.heroMixes().isNotEmpty())
    LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(bottom = bottom)) {
        item { Header("Главная", true) }
        if (shelves.isEmpty()) {
            if (showFallback) {
                // витрина Apple Music не пришла, но чарты и подборки уже загружены: показываем их, а не ошибку
                fallbackItems(vm, hub)
            } else {
                item(key = "online_state") {
                    // пока попытка идёт: скелетон; ошибка только если ничего не загрузилось совсем
                    if (status == OnlineHub.Status.ERROR || (hub.appleDone && status == OnlineHub.Status.OK)) {
                        OnlineError { hub.reload() }
                    } else {
                        HomeSkeleton()
                    }
                }
            }
        } else {
            // 1. верхние большие баннеры витрины (и свои плейлисты в начале)
            if (heroItems.isNotEmpty()) {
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
                    HeroRow(heroItems)
                }
            }
            // 2. персональные полки сразу после баннеров
            val personalTracks = hub.personalTracks
            if (personalTracks.isNotEmpty()) {
                item(key = "personal_tracks") {
                    TopNewSection(
                        title = "Специально для вас",
                        pages = personalTracks.take(SONG_SHELF_MAX).chunked(ROWS_PER_PAGE),
                        onPlay = { t -> vm.play(personalTracks, t.id) },
                        onMenu = { t -> songMenu(vm, t) },
                        onHeader = null
                    )
                }
            }
            val personalCards = hub.personalCards
            if (personalCards.isNotEmpty()) {
                item(key = "personal_cards") {
                    CardsRow("По вашим прослушиваниям", personalCards.map { c -> appleCard(c, open) })
                }
            }
            // 3. остальные полки по порядку: песни «Лучшие новые треки» по 4 строки, карточки квадратами
            shelves.forEachIndexed { idx, sh ->
                when (sh.kind) {
                    "songs" -> item(key = "apple_shelf:$idx") {
                        val list = sh.tracks
                        TopNewSection(
                            title = sh.title,
                            pages = list.take(SONG_SHELF_MAX).chunked(ROWS_PER_PAGE),
                            onPlay = { t -> vm.play(list, t.id) },
                            onMenu = { t -> songMenu(vm, t) },
                            onHeader = null
                        )
                    }
                    "cards" -> item(key = "apple_shelf:$idx") {
                        CardsRow(sh.title, sh.cards.map { c -> appleCard(c, open) })
                    }
                }
            }
        }
    }
}

/**
 * Запасная лента Главной без витрины Apple Music: баннеры из чартов и подборок, «Лучшие новые треки»,
 * карточки подборок и альбомов, хиты Казахстана и мира. Показывается только когда shelves пусты, а данные loadHome() есть.
 */
private fun LazyListScope.fallbackItems(vm: AppViewModel, hub: OnlineHub) {
    val heroItems = hub.heroMixes().filter { it.tracks.isNotEmpty() }.map { m -> mixHero(vm, m) }
    if (heroItems.isNotEmpty()) {
        item(key = "fb_caption") {
            Text(
                "Хиты сейчас",
                color = Color(0xFF97939F),
                fontSize = 20.sp,
                fontWeight = FontWeight.ExtraBold,
                lineHeight = 22.sp,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 12.dp)
            )
        }
        item(key = "fb_hero") { HeroRow(heroItems) }
    }
    val top = hub.top.toList()
    if (top.isNotEmpty()) item(key = "fb_top") { StaticSection(vm, "Лучшие новые треки", top) }
    val forYou = hub.forYouMixes().filter { it.tracks.isNotEmpty() }.map { m -> mixCard(vm, m) }
    if (forYou.isNotEmpty()) item(key = "fb_foryou") { CardsRow("Подборки для вас", forYou) }
    val popular = hub.popularMixes().filter { it.tracks.isNotEmpty() }.map { m -> mixCard(vm, m) } +
        hub.newAlbums.toList().map { a -> albumCard(vm, a) }
    if (popular.isNotEmpty()) item(key = "fb_popular") { CardsRow("Популярные альбомы и миксы", popular) }
    val mood = hub.moodMixes().filter { it.tracks.isNotEmpty() }.map { m -> mixCard(vm, m) }
    if (mood.isNotEmpty()) item(key = "fb_mood") { CardsRow("По настроению и жанрам", mood) }
    val kz = hub.kz.toList()
    if (kz.isNotEmpty()) item(key = "fb_kz") { StaticSection(vm, "Хиты Казахстана", kz) }
    val world = hub.world.toList()
    if (world.isNotEmpty()) item(key = "fb_world") { StaticSection(vm, "Хиты мира", world) }
}

/** Баннер из карточки витрины: обложка и подписи Apple, видео из editorialVideo; нажатие открывает плейлист или альбом. */
private fun cardHero(c: AppleCard, open: (AppleCard) -> Unit): HeroItem = HeroItem(
    key = "ap:" + c.key,
    title = c.title,
    subtitle = c.subtitle,
    label = c.label,
    count = 0,
    art = listOf(coverTrack("ap:" + c.key, c.cover)),
    onClick = { open(c) },
    caption = c.caption,
    apple = true,
    videoUrl = c.videoUrl
)

/** Средняя квадратная карточка полки витрины. */
private fun appleCard(c: AppleCard, open: (AppleCard) -> Unit): CardItem =
    CardItem("ap:" + c.key, coverTrack("ap:" + c.key, c.cover), c.title, c.subtitle) { open(c) }

/**
 * Полки витрины одним блоком: верхний Hero-баннер, затем ряды песен (по 4 строки) и карточек.
 * Те же компоненты и стили, что на Главной; используется страницей категории в поиске.
 */
internal fun LazyListScope.appleShelfItems(vm: AppViewModel, shelves: List<AppleShelf>, keyPrefix: String) {
    val open: (AppleCard) -> Unit = { c -> vm.openCard(c) }
    val heroItems = shelves.filter { it.kind == "hero" }.flatMap { it.cards }.map { c -> cardHero(c, open) }
    if (heroItems.isNotEmpty()) {
        item(key = "$keyPrefix:hero") { HeroRow(heroItems) }
    }
    shelves.forEachIndexed { idx, sh ->
        when (sh.kind) {
            "songs" -> item(key = "$keyPrefix:shelf:$idx") {
                val list = sh.tracks
                TopNewSection(
                    title = sh.title,
                    pages = list.take(SONG_SHELF_MAX).chunked(ROWS_PER_PAGE),
                    onPlay = { t -> vm.play(list, t.id) },
                    onMenu = { t -> songMenu(vm, t) },
                    onHeader = null
                )
            }
            "cards" -> item(key = "$keyPrefix:shelf:$idx") {
                CardsRow(sh.title, sh.cards.map { c -> appleCard(c, open) })
            }
        }
    }
}

/** Сколько песен берётся из полки песен (по 4 строки на странице). */
private const val SONG_SHELF_MAX = 60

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
        // пока ряд грузится, на его месте скелетон из 4 строк
        if (!done) ListSkeleton()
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
    subtitle = if (m.curator.isNotEmpty()) m.curator else m.subtitle,
    label = if (m.label.isNotEmpty()) m.label else mixLabel(m),
    count = m.tracks.size,
    art = listOf(mixArt(m)) + m.tracks.take(5),
    onClick = { vm.openMix(m) },
    caption = m.caption,
    apple = m.curator.isNotEmpty(),
    videoUrl = m.videoUrl
)

private val HOME_CARD: Dp = 152.dp

/** Одна средняя квадратная карточка: плейлист-подборка или альбом. */
private class CardItem(
    val key: String,
    val art: Track,
    val title: String,
    val subtitle: String,
    val onClick: () -> Unit
)

/** Подборка открывается как PlaylistPage (vm.openMix). */
private fun mixCard(vm: AppViewModel, m: OnlineMix): CardItem =
    CardItem("mix:" + m.id, mixArt(m), m.title, m.subtitle) { vm.openMix(m) }

/** Альбом, сингл или EP открывается как PlaylistPage альбома (vm.openAlbum). */
private fun albumCard(vm: AppViewModel, a: OnlineApi.Album): CardItem {
    val kind = when (a.kind) {
        "single" -> "Сингл"
        "ep" -> "EP"
        else -> "Альбом"
    }
    val sub = a.artist + if (a.year > 0) " · " + kind + " " + a.year else " · " + kind
    return CardItem("album:" + a.id, coverTrack("album:" + a.id, a.cover), a.title, sub) { vm.openAlbum(a) }
}

/**
 * Свои плейлисты пользователя для Главной: только те, где есть хотя бы один трек.
 * Обложка берётся у первого трека, подпись «N треков», нажатие открывает сам плейлист (vm.openPlaylist).
 */
private fun userPlaylistCards(vm: AppViewModel): List<CardItem> =
    vm.playlists.mapNotNull { p ->
        val list = vm.plTracks(p.id)
        val first = list.firstOrNull() ?: return@mapNotNull null
        CardItem("pl:" + p.id, first, p.name, plr(list.size)) { vm.openPlaylist(p.id) }
    }

/** Горизонтальный ряд средних квадратных карточек с названием блока: нажатие открывает плейлист или альбом. */
@Composable
private fun CardsRow(title: String, cards: List<CardItem>) {
    val uniq = cards.distinctBy { it.key }
    if (uniq.isEmpty()) return
    FadeIn {
        Column {
            Row(
                Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    title,
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "\u203A",
                    color = Color(0xFF97939F),
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.padding(bottom = 14.dp)
            ) {
                items(uniq, key = { it.key }) { c ->
                    HomeCard(c.art, c.title, c.subtitle, c.onClick)
                }
            }
        }
    }
}

@Composable
private fun HomeCard(art: Track, title: String, subtitle: String, onClick: () -> Unit) {
    val sw = LocalConfiguration.current.screenWidthDp
    // две полные карточки и край третьей
    val cardW = ((sw - 48) * 0.44f).dp
    val shape = RoundedCornerShape(10.dp)
    Column(Modifier.width(cardW).noRipple(onClick)) {
        Box(
            Modifier
                .size(cardW)
                .clip(shape)
                .border(1.dp, Color(0x1FFFFFFF), shape)
        ) {
            CoverImage(art, Modifier.fillMaxSize())
        }
        Text(
            title,
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp)
        )
        Text(
            subtitle,
            color = Color(0xFF97939F),
            fontSize = 13.sp,
            lineHeight = 16.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.heightIn(min = 32.dp).padding(top = 1.dp)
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
    val onClick: () -> Unit,
    /** Редакционная карточка Apple Music: красная метка, название, куратор, квадратная обложка и подпись под ней. */
    val caption: String = "",
    val apple: Boolean = false,
    /** HLS (.m3u8) анимированной обложки Apple Music; пусто: баннер остаётся статичным. */
    val videoUrl: String = ""
)

@Composable
private fun HeroRow(list: List<HeroItem>) {
    FadeIn { HeroRowContent(list) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HeroRowContent(list: List<HeroItem>) {
    val rowState = rememberLazyListState()
    val fling = rememberSnapFlingBehavior(rowState)
    val sw = LocalConfiguration.current.screenWidthDp
    // справа выглядывает край следующей карточки
    val w = (sw - 48).dp
    val imgH = (w.value * 0.74f).dp
    val uniq = list.distinctBy { it.key }
    // высота ряда постоянна: все карточки одной высоты, поэтому при прокрутке экран под ним не двигается
    val density = LocalDensity.current
    val rowH = if (uniq.any { it.apple }) appleCardHeight(w, density) else imgH
    val h = rowH
    // видео играет только у баннера, который виден больше всего: так одновременно работает один плеер
    val activeIdx by remember(rowState) {
        derivedStateOf {
            val info = rowState.layoutInfo
            val vs = info.viewportStartOffset
            val ve = info.viewportEndOffset
            info.visibleItemsInfo
                .maxByOrNull { minOf(it.offset + it.size, ve) - maxOf(it.offset, vs) }
                ?.index ?: 0
        }
    }
    LazyRow(
        state = rowState,
        flingBehavior = fling,
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.padding(bottom = 22.dp).height(rowH)
    ) {
        items(uniq.size, key = { uniq[it].key }) { i ->
            val item = uniq[i]
            if (item.apple) AppleHeroCard(item, w, rowH, i == activeIdx) else HeroCard(item, w, h, i == activeIdx)
        }
    }
}

// фиксированные строки карточки витрины (sp): метка, название, куратор, одна строка подписи; подпись всегда ровно 2 строки
private const val HERO_LABEL_LH = 16f
private const val HERO_TITLE_LH = 32f
private const val HERO_SUB_LH = 22f
private const val HERO_CAP_LH = 21f
private const val HERO_CAP_LINES = 2

/** Полная высота карточки витрины: метка 14 + название 24 + подзаголовок 22 (sp) + отступы + обложка 4:3 (0.74). */
private fun appleCardHeight(w: Dp, density: androidx.compose.ui.unit.Density): Dp =
    with(density) { (14f + 24f + 22f).sp.toDp() } +
        2.dp + 1.dp + 10.dp + (w.value * 0.74f).dp

@Composable
private fun AppleHeroCard(item: HeroItem, w: Dp, h: Dp, playing: Boolean) {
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
    val shape = RoundedCornerShape(12.dp)
    val density = LocalDensity.current
    val imgH = (w.value * 0.74f).dp
    Column(Modifier.width(w).height(h).noRipple(item.onClick)) {
        // слот метки резервируется всегда, чтобы карточки в ряду были одной высоты
        Text(
            item.label.ifEmpty { " " },
            color = Color(0xFF97939F),
            fontSize = 11.sp,
            lineHeight = 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.height(with(density) { 14.sp.toDp() })
        )
        Text(
            item.title.ifEmpty { " " },
            color = Color.White,
            fontSize = 19.sp,
            lineHeight = 24.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp).height(with(density) { 24.sp.toDp() })
        )
        Text(
            item.subtitle.ifEmpty { " " },
            color = Color(0xFF97939F),
            fontSize = 18.sp,
            lineHeight = 22.sp,
            fontWeight = FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 1.dp).height(with(density) { 22.sp.toDp() })
        )
        Box(
            Modifier
                .padding(top = 10.dp)
                .size(w, imgH)
                .clip(shape)
                .border(1.dp, Color(0x1FFFFFFF), shape)
        ) {
            HeroArt(item.key, bmp, Modifier.fillMaxSize())
            if (playing && item.videoUrl.isNotEmpty()) {
                AnimatedBannerVideo(url = item.videoUrl, active = playing, modifier = Modifier.fillMaxSize())
            }
            if (item.caption.isNotEmpty()) {
                // мягкий тёмный градиент снизу и подпись поверх него, слева внизу
                Box(
                    Modifier
                        .matchParentSize()
                        .background(
                            Brush.verticalGradient(
                                0.5f to Color.Transparent,
                                1f to Color(0x99000000)
                            )
                        )
                )
                Text(
                    item.caption,
                    color = Color(0xF2FFFFFF),
                    fontSize = 13.sp,
                    lineHeight = 17.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(14.dp)
                )
            }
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
private fun HeroCard(item: HeroItem, w: Dp, h: Dp, playing: Boolean) {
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
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier
            .size(w, h)
            .clip(shape)
            .border(1.dp, Color(0x1FFFFFFF), shape)
            .noRipple(item.onClick)
    ) {
        HeroArt(item.key, bmp, Modifier.fillMaxSize())
        if (playing && item.videoUrl.isNotEmpty()) {
            AnimatedBannerVideo(url = item.videoUrl, active = playing, modifier = Modifier.fillMaxSize())
        }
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
    FadeIn { TopNewContent(title, pages, onPlay, onMenu, onHeader) }
}

@Composable
private fun TopNewContent(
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
    val pageW = if (pages.size > 1) (sw - 56).dp else (sw - 32).dp
    val headMod = if (onHeader != null) Modifier.noRipple(onHeader) else Modifier
    Column {
        Row(
            headMod.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "\u203A",
                color = Color(0xFF97939F),
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold
            )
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
                    // обложка 46 + отступ 12
                    val x = 58.dp.toPx()
                    drawRect(C.Line, Offset(x, 0f), Size(size.width - x, 1.dp.toPx()))
                }
            }
            .noRipple(onPlay)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Cover(t, 46.dp, RoundedCornerShape(8.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    t.title,
                    color = Color.White,
                    fontSize = 15.sp,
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
                fontSize = 13.sp,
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

// ---------- Появление данных и скелетон загрузки ----------

/** Плавное появление блока, когда данные приходят на место скелетона. Состояние переживает прокрутку списка. */
@Composable
private fun FadeIn(content: @Composable () -> Unit) {
    var shown by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val a by animateFloatAsState(if (shown) 1f else 0f, tween(350), label = "home_fade")
    Box(Modifier.graphicsLayer { alpha = a }) { content() }
}

private val SKEL_BASE = Color(0x14FFFFFF)
private val SKEL_GLOW = Color(0x33FFFFFF)

/**
 * Общая фаза блика (0..1), тот же ритм, что у Shimmer.kt: 1150 мс, линейно.
 * Вспомогательные функции Shimmer.kt приватные, поэтому здесь свой блик в таком же стиле.
 */
@Composable
private fun rememberSkeletonPhase(): State<Float> {
    val tr = rememberInfiniteTransition(label = "home_skel")
    return tr.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1150, easing = LinearEasing)),
        label = "home_skel_p"
    )
}

/** Серая «косточка» скелетона с бегущим бликом. Фаза читается только при рисовании, без перекомпоновки. */
private fun Modifier.bone(phase: State<Float>, shape: Shape): Modifier = this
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

/** Вся Главная в загрузке: баннер, список 4 строки и ряд карточек. */
@Composable
internal fun HomeSkeleton() {
    val ph = rememberSkeletonPhase()
    Column {
        HeroSkeletonBlock(ph)
        ListSkeletonBlock(ph)
        CardsSkeletonBlock(ph)
        ListSkeletonBlock(ph)
    }
}

@Composable
private fun ListSkeleton() {
    ListSkeletonBlock(rememberSkeletonPhase())
}

@Composable
private fun CardsSkeleton() {
    CardsSkeletonBlock(rememberSkeletonPhase())
}

@Composable
private fun HeroSkeletonBlock(ph: State<Float>) {
    val sw = LocalConfiguration.current.screenWidthDp
    val w = minOf(sw * 0.8f, 340f).dp
    val h = w * 1.2f
    val bar = RoundedCornerShape(8.dp)
    Column {
        Box(
            Modifier
                .padding(start = 16.dp, top = 2.dp, bottom = 12.dp)
                .size(120.dp, 20.dp)
                .bone(ph, bar)
        )
        Row(
            Modifier.padding(start = 16.dp, bottom = 22.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(Modifier.size(w, h).bone(ph, RoundedCornerShape(28.dp))) {
                // контуры подписи внизу баннера
                Column(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 24.dp, bottom = 26.dp)
                ) {
                    Box(Modifier.size(70.dp, 12.dp).bone(ph, bar))
                    Spacer(Modifier.height(10.dp))
                    Box(Modifier.size(180.dp, 20.dp).bone(ph, bar))
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.size(130.dp, 16.dp).bone(ph, bar))
                }
            }
            // край следующего баннера
            Box(Modifier.size(w, h).bone(ph, RoundedCornerShape(28.dp)))
        }
    }
}

@Composable
private fun ListSkeletonBlock(ph: State<Float>) {
    val sw = LocalConfiguration.current.screenWidthDp
    val pageW = (sw - 74).dp
    val bar = RoundedCornerShape(8.dp)
    Column {
        Box(
            Modifier
                .padding(start = 16.dp, top = 8.dp, bottom = 10.dp)
                .size(200.dp, 24.dp)
                .bone(ph, bar)
        )
        Row(
            Modifier.padding(start = 16.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            repeat(2) {
                Column(Modifier.width(pageW)) {
                    repeat(ROWS_PER_PAGE) { SkeletonTrackRow(ph) }
                }
            }
        }
    }
}

@Composable
private fun SkeletonTrackRow(ph: State<Float>) {
    val bar = RoundedCornerShape(8.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(48.dp).bone(ph, RoundedCornerShape(10.dp)))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Box(Modifier.fillMaxWidth(0.62f).height(16.dp).bone(ph, bar))
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth(0.4f).height(13.dp).bone(ph, bar))
        }
        Spacer(Modifier.width(12.dp))
        Box(Modifier.size(22.dp, 6.dp).bone(ph, CircleShape))
        Spacer(Modifier.width(8.dp))
    }
}

@Composable
private fun CardsSkeletonBlock(ph: State<Float>) {
    val bar = RoundedCornerShape(8.dp)
    Column {
        Box(
            Modifier
                .padding(start = 16.dp, top = 8.dp, bottom = 10.dp)
                .size(210.dp, 24.dp)
                .bone(ph, bar)
        )
        Row(
            Modifier.padding(start = 16.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            repeat(3) {
                Column(Modifier.width(HOME_CARD)) {
                    Box(Modifier.size(HOME_CARD).bone(ph, RoundedCornerShape(14.dp)))
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.size(110.dp, 14.dp).bone(ph, bar))
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.size(72.dp, 12.dp).bone(ph, bar))
                }
            }
        }
    }
}
