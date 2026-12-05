package com.enmusic.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.AppViewModel
import com.enmusic.app.Sheet
import com.enmusic.app.data.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private const val SEARCH_DEBOUNCE_MS = 400L

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        color = Color.White,
        fontSize = 18.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 12.dp)
    )
}

@Composable
fun SearchScreen(vm: AppViewModel, state: LazyListState) {
    val focus = remember { FocusRequester() }
    val fm = LocalFocusManager.current
    val tick = vm.searchTick
    LaunchedEffect(tick) {
        if (tick > 0) {
            delay(80)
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

    // Онлайн-поиск (Deezer + YouTube Music) с задержкой 400 мс после последнего символа
    val online = vm.onlineOn
    var remote by remember { mutableStateOf<List<Track>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(q, online) {
        if (!online || q.length < 2) {
            remote = emptyList()
            busy = false
            return@LaunchedEffect
        }
        busy = true
        delay(SEARCH_DEBOUNCE_MS)
        try {
            remote = vm.hub.search(raw)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            remote = emptyList()
        }
        busy = false
    }
    // Уже скачанные треки играют из файла и не дублируются в онлайн-блоке
    val localIds = local.map { it.id }.toHashSet()
    val remoteList = remote
        .map { r -> vm.tracks.firstOrNull { it.id == r.id && !it.online } ?: r }
        .filter { it.id !in localIds }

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
                                if (online) "Название или артист, онлайн и в медиатеке" else "Название или артист",
                                color = Color(0xFF757575),
                                fontSize = 16.sp
                            )
                        }
                        inner()
                    }
                }
            )
        }
        if (local.isNotEmpty() && (q.isEmpty() || remoteList.isNotEmpty() || busy)) {
            item(key = "title_local") { SectionTitle(if (q.isEmpty()) "Из вашей музыки" else "В вашей музыке") }
        }
        itemsIndexed(local, key = { _, t -> "l:" + t.id }) { i, t ->
            TrackRow(
                t,
                i == 0,
                onPlay = { vm.play(local, t.id) },
                onFav = { vm.toggleFav(t.id) },
                onMenu = { vm.openSheet(Sheet.SongMenu(t.id)) }
            )
        }
        if (online && q.length >= 2) {
            if (remoteList.isNotEmpty() || busy) {
                item(key = "title_online") { SectionTitle(if (busy && remoteList.isEmpty()) "Ищем онлайн…" else "Онлайн") }
            } else if (local.isEmpty()) {
                item(key = "title_none") {
                    Text(
                        "Ничего не найдено",
                        color = C.Mut,
                        fontSize = 16.sp,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp)
                    )
                }
            }
            itemsIndexed(remoteList, key = { _, t -> "o:" + t.id }) { i, t ->
                TrackRow(
                    t,
                    i == 0,
                    onPlay = { vm.play(remoteList, t.id) },
                    onFav = { vm.toggleFav(t.id) },
                    onMenu = { vm.openSheet(Sheet.SongMenu(t.id)) }
                )
            }
        }
    }
}
