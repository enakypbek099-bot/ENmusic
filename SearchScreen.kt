package com.enmusic.app.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.AppViewModel
import com.enmusic.app.Sheet
import com.enmusic.app.data.OnlineApi
import com.enmusic.app.data.SearchCategory
import com.enmusic.app.data.Track

private val AVATAR = 104.dp
private val ALBUM_CARD = 140.dp

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        color = Color.White,
        fontSize = 22.sp,
        fontWeight = FontWeight.ExtraBold,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 10.dp)
    )
}

// ---------- Скелетон загрузки и плавное появление результатов ----------

private val SKEL_BASE = Color(0x14FFFFFF)
private val SKEL_GLOW = Color(0x33FFFFFF)

/**
 * Общая фаза блика (0..1). Тот же тёмный стиль и ритм (1150 мс), что у заглушек на Главной и в Shimmer.kt;
 * вспомогательные функции Shimmer.kt приватные, поэтому здесь свой блик.
 */
@Composable
private fun rememberSearchPhase(): State<Float> {
    val tr = rememberInfiniteTransition(label = "search_skel")
    return tr.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1150, easing = LinearEasing), RepeatMode.Restart),
        label = "search_skel_p"
    )
}

/** Серая «косточка» с бегущим диагональным бликом. Фаза читается только при рисовании, без перекомпоновки. */
private fun Modifier.searchBone(phase: State<Float>, shape: Shape): Modifier = this
    .clip(shape)
    .background(SKEL_BASE)
    .drawBehind {
        val w = size.width
        val h = size.height
        val left = -w + 2f * w * phase.value
        drawRect(
            Brush.linearGradient(
                colors = listOf(Color.Transparent, SKEL_GLOW, Color.Transparent),
                start = androidx.compose.ui.geometry.Offset(left, 0f),
                end = androidx.compose.ui.geometry.Offset(left + w, h * 0.35f)
            )
        )
    }

/** Плавное появление блока, когда реальные данные приходят на место скелетона. Состояние переживает прокрутку списка. */
@Composable
private fun FadeIn(content: @Composable () -> Unit) {
    var shown by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val a by animateFloatAsState(if (shown) 1f else 0f, tween(300), label = "search_fade")
    Box(Modifier.graphicsLayer { alpha = a }) { content() }
}

/** Скелетон онлайн-результатов в той же структуре: Исполнители, Альбомы, Треки. */
@Composable
private fun SearchSkeleton() {
    val ph = rememberSearchPhase()
    val bar = RoundedCornerShape(8.dp)
    Column(Modifier.fillMaxWidth()) {
        SectionTitle("Исполнители")
        Row(
            Modifier.padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            repeat(5) {
                Column(Modifier.width(AVATAR), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(AVATAR).searchBone(ph, CircleShape))
                    Spacer(Modifier.height(10.dp))
                    Box(Modifier.size(68.dp, 13.dp).searchBone(ph, bar))
                }
            }
        }
        SectionTitle("Альбомы")
        Row(
            Modifier.padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            repeat(4) {
                Column(Modifier.width(ALBUM_CARD)) {
                    Box(Modifier.size(ALBUM_CARD).searchBone(ph, RoundedCornerShape(12.dp)))
                    Spacer(Modifier.height(10.dp))
                    Box(Modifier.size(104.dp, 14.dp).searchBone(ph, bar))
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.size(66.dp, 12.dp).searchBone(ph, bar))
                }
            }
        }
        SectionTitle("Треки")
        val titleW = floatArrayOf(0.58f, 0.46f, 0.66f, 0.5f, 0.62f, 0.42f)
        val artistW = floatArrayOf(0.34f, 0.28f, 0.4f, 0.3f, 0.36f, 0.26f)
        for (i in 0 until 6) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(52.dp).searchBone(ph, RoundedCornerShape(10.dp)))
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Box(Modifier.fillMaxWidth(titleW[i]).height(16.dp).searchBone(ph, bar))
                    Spacer(Modifier.height(9.dp))
                    Box(Modifier.fillMaxWidth(artistW[i]).height(13.dp).searchBone(ph, bar))
                }
            }
        }
    }
}

/**
 * Меню «...» трека. Онлайн-трек временно кладётся в vm.tracks (так же делает vm.play),
 * иначе SongMenu не найдёт его по id.
 */
private fun openTrackMenu(vm: AppViewModel, t: Track) {
    if (t.online && vm.tracks.none { it.id == t.id }) vm.tracks.add(t)
    vm.openSheet(Sheet.SongMenu(t.id))
}

@Composable
fun SearchScreen(vm: AppViewModel, state: LazyListState) {
    val focus = remember { FocusRequester() }
    val fm = LocalFocusManager.current
    val tick = vm.searchTick
    LaunchedEffect(tick) {
        if (tick > 0) {
            kotlinx.coroutines.delay(80)
            try {
                focus.requestFocus()
            } catch (e: Exception) {
            }
        }
    }
    LaunchedEffect(vm.onlineOn) { if (vm.onlineOn) vm.hub.ensureSearchCategories() }
    val openedCat = vm.selectedCategory
    if (openedCat != null) {
        CategoryPage(vm, openedCat)
        return
    }
    val lib = vm.tracks.filter { it.lib }
    val raw = vm.searchQuery.trim()
    val recordQuery = { vm.recordSearch(raw) }
    val q = raw.lowercase()
    val local = if (q.isNotEmpty()) {
        lib.filter { (it.title + " " + it.artist).lowercase().contains(q) }
    } else {
        val seen = HashSet<String>()
        val pick = ArrayList<Track>()
        for (t in lib) {
            if (pick.size < 6 && seen.add(t.artist)) pick.add(t)
        }
        pick
    }

    // Онлайн-поиск (iTunes + Deezer): vm сам ждёт 400 мс после последнего символа и отменяет прошлый запрос
    val online = vm.onlineOn
    LaunchedEffect(raw, online) { vm.searchOnline(raw) }
    val searching = online && q.length >= 2
    // Только исполнители с реальным фото и без повторов по имени (на случай, если список пришёл не из hub.searchAll)
    val artists = if (searching) {
        vm.searchArtists
            .filter { it.cover.isNotEmpty() }
            .distinctBy { OnlineApi.normName(it.name) }
            .distinctBy { it.key }
    } else {
        emptyList()
    }
    val albums = if (searching) vm.searchAlbums.distinctBy { it.id } else emptyList()
    val busy = searching && vm.searchBusy
    // Уже скачанные треки играют из файла и не дублируются в онлайн-блоке
    val localIds = local.map { it.id }.toHashSet()
    val tracks = if (searching) {
        vm.searchTracks
            .map { r -> vm.tracks.firstOrNull { it.id == r.id && !it.online } ?: r }
            .filter { it.id !in localIds }
            .distinctBy { it.id }
    } else {
        emptyList()
    }
    val nothingOnline = artists.isEmpty() && albums.isEmpty() && tracks.isEmpty()

    // Пустая строка поиска: «Недавно искали» и «Часто слушаете». Пересчитываются при каждом возврате к пустому полю
    val recent = remember(raw) { if (raw.isEmpty()) vm.recentSearches().filter { it.isNotBlank() }.distinct().take(10) else emptyList() }
    val frequent = remember(raw, online) {
        if (raw.isEmpty()) {
            vm.frequentTracks().filter { online || !it.online }.distinctBy { it.id }.take(5)
        } else {
            emptyList()
        }
    }

    val categories = if (raw.isEmpty() && online) vm.hub.searchCategories.toList() else emptyList()

    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 170.dp
    val shape = RoundedCornerShape(22.dp)
    LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(bottom = bottom)) {
        item { Header("Поиск", false) }
        item {
            BasicTextField(
                value = vm.searchQuery,
                onValueChange = { vm.searchQuery = it },
                singleLine = true,
                textStyle = TextStyle(color = Color.White, fontSize = 16.sp),
                cursorBrush = SolidColor(Color.White),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = {
                    recordQuery()
                    fm.clearFocus()
                }),
                modifier = Modifier
                    .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp)
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(shape)
                    .background(C.Card)
                    .border(1.dp, Color(0x12FFFFFF), shape)
                    .focusRequester(focus),
                decorationBox = { inner ->
                    Box(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
                        if (vm.searchQuery.isEmpty()) {
                            Text(
                                if (online) "Исполнители, альбомы и треки" else "Название или артист",
                                color = Color(0xFF757575),
                                fontSize = 16.sp
                            )
                        }
                        inner()
                    }
                }
            )
        }

        // ---------- Пустой запрос: недавние поиски, часто слушаемое и «Обзор» ----------
        if (q.isEmpty()) {
            if (recent.isNotEmpty()) {
                item(key = "title_recent") { SectionTitle("Недавно искали") }
                item(key = "row_recent") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(recent, key = { it }) { s ->
                            RecentChip(s) {
                                vm.searchQuery = s
                                fm.clearFocus()
                            }
                        }
                    }
                }
            }
            if (frequent.isNotEmpty()) {
                item(key = "title_frequent") { SectionTitle("Часто слушаете") }
                itemsIndexed(frequent, key = { _, t -> "f:" + t.id }) { i, t ->
                    SearchTrackRow(
                        t,
                        i > 0,
                        onPlay = { vm.play(frequent, t.id) },
                        onMenu = { openTrackMenu(vm, t) }
                    )
                }
            }
            if (categories.isNotEmpty()) {
                item(key = "title_browse") { SectionTitle("Обзор") }
                itemsIndexed(categories.chunked(2), key = { i, _ -> "browse_row:$i" }) { _, pair ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        pair.forEach { cat ->
                            CategoryTile(cat, Modifier.weight(1f)) { vm.openCategory(cat) }
                        }
                        if (pair.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }

        // ---------- Онлайн: Исполнители, Альбомы, Треки ----------
        if (searching) {
            if (artists.isNotEmpty()) {
                item(key = "title_artists") { FadeIn { SectionTitle("Исполнители") } }
                item(key = "row_artists") {
                    FadeIn {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        items(artists, key = { it.key }) { a ->
                            ArtistCircle(a) {
                                recordQuery()
                                vm.openArtistById(a.dzId, a.itId, a.name)
                            }
                        }
                    }
                    }
                }
            }
            if (albums.isNotEmpty()) {
                item(key = "title_albums") { FadeIn { SectionTitle("Альбомы") } }
                item(key = "row_albums") {
                    FadeIn {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(albums, key = { it.id }) { al ->
                            AlbumCard(al) {
                                recordQuery()
                                vm.openAlbum(al)
                            }
                        }
                    }
                    }
                }
            }
            if (tracks.isNotEmpty()) {
                item(key = "title_tracks") { FadeIn { SectionTitle("Треки") } }
                itemsIndexed(tracks, key = { _, t -> "o:" + t.id }) { i, t ->
                    FadeIn {
                        SearchTrackRow(
                            t,
                            i > 0,
                            onPlay = {
                                recordQuery()
                                vm.play(tracks, t.id)
                            },
                            onMenu = { openTrackMenu(vm, t) }
                        )
                    }
                }
            }
            if (nothingOnline) {
                if (busy) {
                    item(key = "state_busy") { SearchSkeleton() }
                } else if (local.isEmpty()) {
                    item(key = "state_none") {
                        Text(
                            "Ничего не найдено",
                            color = C.Mut,
                            fontSize = 16.sp,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)
                        )
                    }
                }
            }
        }

        // ---------- Своя музыка ----------
        if (local.isNotEmpty()) {
            item(key = "title_local") { SectionTitle(if (q.isEmpty()) "Из вашей музыки" else "В вашей музыке") }
            itemsIndexed(local, key = { _, t -> "l:" + t.id }) { i, t ->
                TrackRow(
                    t,
                    i == 0,
                    onPlay = {
                        recordQuery()
                        vm.play(local, t.id)
                    },
                    onFav = { vm.toggleFav(t.id) },
                    onMenu = { vm.openSheet(Sheet.SongMenu(t.id)) }
                )
            }
        } else if (!searching && q.isNotEmpty()) {
            item(key = "state_none_local") {
                Text(
                    "Ничего не найдено",
                    color = C.Mut,
                    fontSize = 16.sp,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)
                )
            }
        }
    }
}

private val CAT_PALETTE = listOf(
    Color(0xFFE5484D), Color(0xFFF76B15), Color(0xFFD9A300), Color(0xFF2FA84F),
    Color(0xFF1AA5A0), Color(0xFF2F7DE1), Color(0xFF6E56CF), Color(0xFFC13584)
)
private val CAT_ACCENT = Color(0xFFFA2D48)

/** Плитка категории: ~16:10, скругление 10dp, градиент снизу, белое название в левом нижнем углу. */
@Composable
private fun CategoryTile(cat: SearchCategory, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    val base = remember(cat.title) { CAT_PALETTE[(cat.title.hashCode() and 0x7FFFFFFF) % CAT_PALETTE.size] }
    Box(
        modifier
            .aspectRatio(1.6f)
            .clip(shape)
            .background(base)
            .noRipple(onClick)
    ) {
        if (cat.cover.isNotEmpty()) {
            CoverImage(coverTrack("cat:" + cat.title, cat.cover), Modifier.fillMaxSize())
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(0.4f to Color.Transparent, 1f to Color(0xB3000000)))
        )
        Text(
            cat.title,
            color = Color.White,
            fontSize = 14.sp,
            fontWeight = FontWeight.Bold,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 10.dp, end = 10.dp, bottom = 9.dp)
        )
    }
}

/** Страница категории внутри поиска: «Назад», крупный заголовок, затем полки (Hero, песни, карточки). */
@Composable
private fun CategoryPage(vm: AppViewModel, cat: SearchCategory) {
    val listState = rememberLazyListState()
    val shelves = vm.categoryShelves
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 170.dp
    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = PaddingValues(bottom = bottom)) {
        item(key = "cat_back") {
            Row(
                Modifier
                    .statusBarsPadding()
                    .noRipple { vm.closeCategory() }
                    .padding(start = 10.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("‹", color = CAT_ACCENT, fontSize = 30.sp)
                Spacer(Modifier.width(4.dp))
                Text("Назад", color = CAT_ACCENT, fontSize = 17.sp, fontWeight = FontWeight.Medium)
            }
        }
        item(key = "cat_title") {
            Text(
                cat.title,
                color = Color.White,
                fontSize = 34.sp,
                fontWeight = FontWeight.ExtraBold,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 14.dp)
            )
        }
        when {
            shelves.isNotEmpty() -> appleShelfItems(vm, shelves, "cat")
            vm.categoryLoading -> item(key = "cat_loading") { HomeSkeleton() }
            else -> item(key = "cat_empty") {
                Text(
                    "Не удалось загрузить. Нажмите, чтобы повторить",
                    color = C.Mut,
                    fontSize = 16.sp,
                    modifier = Modifier
                        .noRipple { vm.openCategory(cat) }
                        .padding(start = 16.dp, end = 16.dp, top = 12.dp)
                )
            }
        }
    }
}

/** Компактная «таблетка» недавнего запроса: нажатие подставляет запрос в поиск. */
@Composable
private fun RecentChip(text: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        Modifier
            .clip(shape)
            .background(C.Card)
            .border(1.dp, Color(0x12FFFFFF), shape)
            .noRipple(onClick)
            .padding(horizontal = 14.dp, vertical = 9.dp)
    ) {
        Text(
            text,
            color = Color.White,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 220.dp)
        )
    }
}

/** Круглая аватарка исполнителя с именем; нажатие открывает страницу именно этого артиста по id. */
@Composable
private fun ArtistCircle(a: OnlineApi.Artist, onClick: () -> Unit) {
    Column(
        Modifier.width(AVATAR).noRipple(onClick),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .size(AVATAR)
                .clip(CircleShape)
                .border(1.dp, Color(0x1FFFFFFF), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            CoverImage(coverTrack("artist:" + a.key, a.cover), Modifier.fillMaxSize())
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

private fun albumKind(a: OnlineApi.Album): String = when (a.kind) {
    "single" -> "Сингл"
    "ep" -> "EP"
    else -> "Альбом"
}

/** Квадратная карточка альбома, сингла или EP; нажатие открывает релиз. */
@Composable
private fun AlbumCard(a: OnlineApi.Album, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(Modifier.width(ALBUM_CARD).noRipple(onClick)) {
        Box(
            Modifier
                .size(ALBUM_CARD)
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
            a.artist,
            color = Color(0xFF97939F),
            fontSize = 14.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 1.dp)
        )
        Text(
            if (a.year > 0) albumKind(a) + " · " + a.year else albumKind(a),
            color = Color(0xFF6F6B78),
            fontSize = 13.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 1.dp)
        )
    }
}

/** Строка трека в результатах: обложка, название, исполнитель и «...» справа (без кнопки скачивания). */
@Composable
private fun SearchTrackRow(t: Track, divider: Boolean, onPlay: () -> Unit, onMenu: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .noRipple(onPlay)
            .padding(start = 16.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            if (divider) {
                Box(Modifier.padding(start = 68.dp).fillMaxWidth().height(1.dp).background(C.Line))
            }
            Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Cover(t, 52.dp, RoundedCornerShape(10.dp))
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            t.title,
                            color = Color.White,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Medium,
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
                        color = Color(0xFF97939F),
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        }
        Box(Modifier.width(38.dp).height(38.dp).noRipple(onMenu), contentAlignment = Alignment.Center) {
            DotsIcon(Color(0xD9FFFFFF), 26.dp)
        }
    }
}
