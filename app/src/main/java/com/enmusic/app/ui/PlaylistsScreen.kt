package com.enmusic.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.AppViewModel
import com.enmusic.app.Sheet
import com.enmusic.app.data.Playlist

private val OFFLINE_ICON = listOf("M12 4v11M7 11l5 5 5-5M5 20h14")

private sealed class PlItem {
    object New : PlItem()
    object Fav : PlItem()
    object Offline : PlItem()
    data class User(val p: Playlist) : PlItem()
}

@Composable
fun PlaylistsScreen(vm: AppViewModel, state: LazyListState) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 170.dp
    val items: List<PlItem> = listOf(PlItem.New, PlItem.Fav) +
        (if (vm.onlineOn) listOf(PlItem.Offline) else emptyList()) +
        vm.playlists.map { PlItem.User(it) }
    val rows = items.chunked(2)
    LazyColumn(Modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(bottom = bottom)) {
        item { Header("Плейлисты", false) }
        rows.forEachIndexed { idx, pair ->
            item(key = "row:" + idx) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = if (idx == 0) 14.dp else 20.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    PlTile(vm, pair[0], Modifier.weight(1f))
                    if (pair.size > 1) {
                        PlTile(vm, pair[1], Modifier.weight(1f))
                    } else {
                        Box(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun PlTile(vm: AppViewModel, item: PlItem, modifier: Modifier) {
    val shape = RoundedCornerShape(22.dp)
    when (item) {
        is PlItem.New -> {
            Column(modifier.noRipple { vm.openSheet(Sheet.NewPlaylist(null)) }) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(shape)
                        .background(Color(0x14FFFFFF))
                        .drawBehind {
                            val sw = 1.5.dp.toPx()
                            drawRoundRect(
                                Color(0x4DFFFFFF),
                                topLeft = androidx.compose.ui.geometry.Offset(sw / 2, sw / 2),
                                size = androidx.compose.ui.geometry.Size(size.width - sw, size.height - sw),
                                cornerRadius = CornerRadius(22.dp.toPx() - sw / 2),
                                style = Stroke(width = sw, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx())))
                            )
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text("＋", color = Color(0xB3FFFFFF), fontSize = 60.sp)
                }
                PlLabels("Новый плейлист", "Создать")
            }
        }
        is PlItem.Fav -> {
            val list = vm.plTracks("fav")
            val top = vm.topOf(list)
            Column(modifier.noRipple { vm.openPlaylist("fav") }) {
                Box(
                    Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(CoverBase),
                    contentAlignment = Alignment.Center
                ) {
                    if (top != null) {
                        CoverImage(top, Modifier.fillMaxSize())
                    } else {
                        SvgIcon(Ic.STAR, 64.dp, Color.White, filled = true)
                    }
                }
                PlLabels("Избранное", plr(list.size))
            }
        }
        is PlItem.Offline -> {
            val list = vm.plTracks("offline")
            val top = vm.topOf(list)
            Column(modifier.noRipple { vm.openPlaylist("offline") }) {
                Box(
                    Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(CoverBase),
                    contentAlignment = Alignment.Center
                ) {
                    if (top != null) {
                        CoverImage(top, Modifier.fillMaxSize())
                    } else {
                        SvgIcon(OFFLINE_ICON, 64.dp, Color.White)
                    }
                }
                PlLabels("Оффлайн музыка", plr(list.size))
            }
        }
        is PlItem.User -> {
            val list = vm.plTracks(item.p.id)
            val top = vm.topOf(list)
            Column(modifier.noRipple { vm.openPlaylist(item.p.id) }) {
                Box(
                    Modifier.fillMaxWidth().aspectRatio(1f).clip(shape).background(CoverBase),
                    contentAlignment = Alignment.Center
                ) {
                    if (top != null) {
                        CoverImage(top, Modifier.fillMaxSize())
                    } else {
                        Text("♪", color = Color(0xD9FFFFFF), fontSize = 54.sp)
                    }
                }
                PlLabels(item.p.name, plr(list.size))
            }
        }
    }
}

@Composable
private fun PlLabels(title: String, sub: String) {
    Text(
        title,
        color = Color.White,
        fontSize = 17.sp,
        fontWeight = FontWeight.Bold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(top = 8.dp)
    )
    Text(
        sub,
        color = C.Mut,
        fontSize = 15.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis
    )
}
