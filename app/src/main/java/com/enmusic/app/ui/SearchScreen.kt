package com.enmusic.app.ui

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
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
    val lib = vm.tracks.filter { it.lib }
    val raw = vm.searchQuery.trim()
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
    val artists = if (searching) vm.searchArtists.distinctBy { it.key } else emptyList()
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
                keyboardActions = KeyboardActions(onSearch = { fm.clearFocus() }),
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

        // ---------- Онлайн: Исполнители, Альбомы, Треки ----------
        if (searching) {
            if (artists.isNotEmpty()) {
                item(key = "title_artists") { SectionTitle("Исполнители") }
                item(key = "row_artists") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        items(artists, key = { it.key }) { a ->
                            ArtistCircle(a) { vm.openArtistById(a.dzId, a.itId, a.name) }
                        }
                    }
                }
            }
            if (albums.isNotEmpty()) {
                item(key = "title_albums") { SectionTitle("Альбомы") }
                item(key = "row_albums") {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(albums, key = { it.id }) { al ->
                            AlbumCard(al) { vm.openAlbum(al) }
                        }
                    }
                }
            }
            if (tracks.isNotEmpty()) {
                item(key = "title_tracks") { SectionTitle("Треки") }
                itemsIndexed(tracks, key = { _, t -> "o:" + t.id }) { i, t ->
                    SearchTrackRow(
                        t,
                        i > 0,
                        onPlay = { vm.play(tracks, t.id) },
                        onMenu = { openTrackMenu(vm, t) }
                    )
                }
            }
            if (nothingOnline) {
                if (busy) {
                    item(key = "state_busy") {
                        Text(
                            "Ищем…",
                            color = C.Mut,
                            fontSize = 16.sp,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)
                        )
                    }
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
                    onPlay = { vm.play(local, t.id) },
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
