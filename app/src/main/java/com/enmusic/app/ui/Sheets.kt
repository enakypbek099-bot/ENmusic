package com.enmusic.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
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
import com.enmusic.app.data.OnlineDownload
import com.enmusic.app.data.Track
import com.enmusic.app.player.OnlineStreams
import kotlinx.coroutines.delay

private val QUALITY_ROWS = listOf(
    OnlineStreams.Q_AUTO to "Авто",
    OnlineStreams.Q_LOW to "Низкое качество",
    OnlineStreams.Q_MID to "Среднее качество",
    OnlineStreams.Q_HIGH to "Высокое качество"
)

private val SheetEase = CubicBezierEasing(0.2f, 0.8f, 0.2f, 1f)
private val DangerColor = Color(0xFFFF6B78)

fun shareTrack(ctx: Context, t: Track) {
    val i = Intent(Intent.ACTION_SEND).apply {
        type = "audio/*"
        putExtra(Intent.EXTRA_STREAM, Uri.parse(t.uri))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        ctx.startActivity(Intent.createChooser(i, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
    }
}

private fun isForm(s: Sheet?): Boolean =
    s is Sheet.NewPlaylist || s is Sheet.RenamePlaylist || s is Sheet.EditSong

private val EdgeBrush = Brush.linearGradient(
    colorStops = arrayOf(
        0f to Color(0x4DFFFFFF),
        0.38f to Color.Transparent,
        0.62f to Color.Transparent,
        1f to Color(0x2EFFFFFF)
    )
)

@Composable
fun SheetFrame(scroll: Boolean = true, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(28.dp)
    val maxH = (LocalConfiguration.current.screenHeightDp * 0.58f).dp
    val base = Modifier
        .navigationBarsPadding()
        .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
        .widthIn(max = 456.dp)
        .fillMaxWidth()
        .heightIn(max = maxH)
        .clip(shape)
        .background(C.Sheet)
        .border(1.dp, EdgeBrush, shape)
        .pointerInput(Unit) { detectTapGestures { } }
    Column(
        (if (scroll) base.verticalScroll(rememberScrollState()) else base)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        content = content
    )
}

@Composable
private fun TopSheetFrame(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(28.dp)
    Column(
        Modifier
            .statusBarsPadding()
            .padding(top = 80.dp, start = 12.dp, end = 12.dp)
            .widthIn(max = 456.dp)
            .fillMaxWidth()
            .clip(shape)
            .background(C.Sheet)
            .border(1.dp, EdgeBrush, shape)
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 16.dp, vertical = 14.dp),
        content = content
    )
}

@Composable
private fun SheetTitle(text: String) {
    Text(text, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(8.dp))
}

@Composable
fun SheetRow(
    text: String,
    icon: List<String>,
    danger: Boolean = false,
    enabled: Boolean = true,
    check: Boolean = false,
    onClick: () -> Unit
) {
    val col = if (danger) DangerColor else Color.White
    Column(
        Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.55f)
            .noRipple { if (enabled) onClick() }
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(C.SheetLine))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SvgIcon(icon, 24.dp, col)
            Spacer(Modifier.width(16.dp))
            Text(text, color = col, fontSize = 17.sp, modifier = Modifier.weight(1f))
            if (check) SvgIcon(Ic2.CHECK, 24.dp, col)
        }
    }
}

/** Пункт выбора без иконки слева: только текст и галочка справа у выбранного. */
@Composable
private fun OptionRow(text: String, check: Boolean, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().noRipple(onClick)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(C.SheetLine))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(text, color = Color.White, fontSize = 17.sp, modifier = Modifier.weight(1f))
            if (check) SvgIcon(Ic2.CHECK, 24.dp, Color.White)
        }
    }
}

@Composable
fun AddSheet(onAll: () -> Unit, onFile: () -> Unit) {
    SheetFrame {
        SheetTitle("Добавить музыку")
        SheetRow("Выбрать все", Ic.LIST) { onAll() }
        SheetRow("Добавить файл", Ic.PLUS) { onFile() }
    }
}

@Composable
private fun TrackHead(t: Track) {
    Row(
        Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Cover(t, 52.dp, RoundedCornerShape(10.dp))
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
                color = C.Mut,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 3.dp)
            )
        }
    }
}

@Composable
private fun FormBtn(text: String, ok: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .height(46.dp)
            .clip(RoundedCornerShape(23.dp))
            .background(if (ok) Color.White else Color(0x24FFFFFF))
            .noRipple(onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = if (ok) Color(0xFF111111) else Color.White,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun FormButtons(onCancel: () -> Unit, onOk: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        FormBtn("Отмена", false, Modifier.weight(1f), onCancel)
        FormBtn("Готово", true, Modifier.weight(1f), onOk)
    }
}

@Composable
private fun SheetInput(value: String, onChange: (String) -> Unit, hint: String, focus: FocusRequester? = null) {
    val fm = if (focus != null) Modifier.focusRequester(focus) else Modifier
    BasicTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        textStyle = TextStyle(color = Color.White, fontSize = 17.sp),
        cursorBrush = SolidColor(Color.White),
        modifier = Modifier
            .padding(top = 6.dp, bottom = 10.dp)
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0x1FFFFFFF))
            .then(fm),
        decorationBox = { inner ->
            Box(Modifier.fillMaxSize().padding(horizontal = 14.dp), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) Text(hint, color = Color(0xFF8E8E93), fontSize = 17.sp)
                inner()
            }
        }
    )
}

@Composable
private fun CheckDot(on: Boolean) {
    Canvas(Modifier.size(24.dp)) {
        val c = Offset(size.width / 2, size.height / 2)
        if (on) {
            drawCircle(Color.White, 12.dp.toPx(), c)
            drawCircle(Color(0xE61E1E24), 10.dp.toPx(), c)
            drawCircle(Color.White, 6.dp.toPx(), c)
        } else {
            drawCircle(Color(0x80FFFFFF), 11.dp.toPx(), c, style = Stroke(2.dp.toPx()))
        }
    }
}

@Composable
private fun SongMenuSheet(vm: AppViewModel, id: String) {
    val t = vm.trackById(id) ?: return
    val ctx = LocalContext.current
    val po = vm.plOpen
    val inUser = po != null && vm.isUserPl(po)
    val pc = vm.dl[t.id]
    val downloaded = OnlineDownload.isDownloaded(ctx, t)
    if (t.online) {
        // Онлайн-трек: скачать (с прогрессом), добавить в плейлист и выбрать качество
        SheetFrame {
            TrackHead(t)
            if (pc != null) {
                SheetRow("Скачивается… $pc%", DOWNLOAD_ICON, enabled = false) { }
            } else {
                SheetRow("Скачать", DOWNLOAD_ICON) { vm.download(t) }
            }
            SheetRow("Добавить в плейлист", Ic.LIST) { vm.openSheet(Sheet.AddToPlaylist(id)) }
            // Качество действует на все онлайн-треки и скачивания
            QUALITY_ROWS.forEach { (q, label) ->
                OptionRow(label, check = vm.quality == q) { vm.setQuality(q) }
            }
        }
        return
    }
    SheetFrame {
        TrackHead(t)
        if (t.lib) {
            SheetRow("В медиатеке", Ic2.CHECK, enabled = false) { }
        } else {
            SheetRow("Добавить в медиатеку", Ic.PLUS) {
                vm.libAdd(id)
                vm.closeSheet()
            }
        }
        SheetRow("Поделиться", Ic2.SHARE) {
            vm.closeSheet()
            shareTrack(ctx, t)
        }
        SheetRow("Добавить в плейлист", Ic.LIST) { vm.openSheet(Sheet.AddToPlaylist(id)) }
        SheetRow("Изменить подробности", Ic2.EDIT) { vm.openSheet(Sheet.EditSong(id)) }
        if (inUser && po != null) {
            SheetRow("Удалить из плейлиста", Ic2.TRASH, danger = true) {
                vm.removeFromPlaylist(po, id)
                vm.closeSheet()
            }
        }
        if (downloaded) {
            SheetRow("Удалить с устройства", Ic2.TRASH, danger = true) {
                vm.closeSheet()
                vm.deleteDownload(id)
            }
        } else if (!inUser) {
            SheetRow("Удалить из медиатеки", Ic2.TRASH, danger = true) {
                vm.libRemove(id)
                vm.closeSheet()
            }
        }
    }
}

@Composable
private fun AddToPlaylistSheet(vm: AppViewModel, id: String) {
    SheetFrame {
        SheetTitle("Добавить в плейлист")
        SheetRow("Новый плейлист", Ic.PLUS) { vm.openSheet(Sheet.NewPlaylist(id)) }
        vm.playlists.forEach { p ->
            SheetRow(p.name, Ic.LIST, check = id in p.ids) { vm.togglePl(p.id, id) }
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            FormBtn("Готово", true, Modifier.weight(1f)) { vm.closeSheet() }
        }
    }
}

@Composable
private fun PlaylistMenuSheet(vm: AppViewModel, plId: String) {
    SheetFrame {
        SheetTitle(vm.plName(plId))
        if (vm.isUserPl(plId)) {
            SheetRow("Добавить музыку", Ic.PLUS) { vm.openSheet(Sheet.PickTracks(plId)) }
            SheetRow("Переименовать", Ic2.EDIT) { vm.openSheet(Sheet.RenamePlaylist(plId)) }
            SheetRow("Удалить плейлист", Ic2.TRASH, danger = true) { vm.deletePlaylist(plId) }
        } else {
            SheetRow("Сохранить как плейлист", Ic2.SAVE) {
                vm.saveListAsPlaylist(plId)
                vm.closeSheet()
            }
        }
    }
}

@Composable
private fun PickTracksSheet(vm: AppViewModel, plId: String) {
    val lib = vm.tracks.filter { it.lib }
    val sel = remember(plId) {
        mutableStateListOf<String>().apply {
            addAll(vm.playlists.firstOrNull { it.id == plId }?.ids ?: emptyList())
        }
    }
    val listMax = (LocalConfiguration.current.screenHeightDp * 0.38f).dp
    SheetFrame(scroll = false) {
        SheetTitle("Добавить музыку")
        if (lib.isEmpty()) {
            Text(
                "В медиатеке нет треков.",
                color = C.Mut,
                fontSize = 18.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp)
            )
        } else {
            LazyColumn(Modifier.heightIn(max = listMax)) {
                items(lib, key = { it.id }) { t ->
                    val on = t.id in sel
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .drawBehind {
                                drawRect(C.SheetLine, Offset(0f, 0f), Size(size.width, 1.dp.toPx()))
                            }
                            .noRipple {
                                if (on) sel.remove(t.id) else sel.add(t.id)
                            }
                            .padding(horizontal = 4.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Cover(t, 52.dp, RoundedCornerShape(10.dp))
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
                                color = C.Mut,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 3.dp)
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                        CheckDot(on)
                    }
                }
            }
        }
        FormButtons({ vm.closeSheet() }) {
            vm.applyPick(plId, sel.toSet())
            vm.closeSheet()
        }
    }
}

@Composable
private fun NameFormSheet(title: String, initial: String, onOk: (String) -> Unit, onCancel: () -> Unit) {
    var v by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        delay(400)
        try {
            focus.requestFocus()
        } catch (e: Exception) {
        }
    }
    TopSheetFrame {
        SheetTitle(title)
        SheetInput(v, { v = it }, "Название", focus)
        FormButtons(onCancel) { onOk(v) }
    }
}

@Composable
private fun EditSongSheet(vm: AppViewModel, id: String) {
    val t = vm.trackById(id) ?: return
    var a by remember { mutableStateOf(t.title) }
    var b by remember { mutableStateOf(t.artist) }
    var g by remember { mutableStateOf(t.genre) }
    TopSheetFrame {
        SheetTitle("Изменить подробности")
        SheetInput(a, { a = it }, "Название")
        SheetInput(b, { b = it }, "Исполнитель")
        SheetInput(g, { g = it }, "Жанр")
        FormButtons({ vm.closeSheet() }) {
            vm.editSong(id, a, b, g)
            vm.closeSheet()
        }
    }
}

@Composable
private fun BottomContent(vm: AppViewModel, s: Sheet) {
    key(s) {
        when (s) {
            is Sheet.SongMenu -> SongMenuSheet(vm, s.id)
            is Sheet.AddToPlaylist -> AddToPlaylistSheet(vm, s.id)
            is Sheet.PlaylistMenu -> PlaylistMenuSheet(vm, s.plId)
            is Sheet.PickTracks -> PickTracksSheet(vm, s.plId)
            else -> {}
        }
    }
}

@Composable
private fun FormContent(vm: AppViewModel, s: Sheet) {
    key(s) {
        when (s) {
            is Sheet.NewPlaylist -> NameFormSheet(
                "Новый плейлист",
                "",
                onOk = { name ->
                    val id = vm.createPlaylist(name, s.firstId)
                    vm.closeSheet()
                    if (s.firstId == null) vm.openPlaylist(id) else vm.toast("Плейлист создан")
                },
                onCancel = { vm.closeSheet() }
            )
            is Sheet.RenamePlaylist -> NameFormSheet(
                "Переименовать плейлист",
                vm.plName(s.plId),
                onOk = { name ->
                    vm.renamePlaylist(s.plId, name)
                    vm.closeSheet()
                },
                onCancel = { vm.closeSheet() }
            )
            is Sheet.EditSong -> EditSongSheet(vm, s.id)
            else -> {}
        }
    }
}

@Composable
fun BoxScope.SheetHost(vm: AppViewModel) {
    val cur = vm.sheet
    var lastBottom by remember { mutableStateOf<Sheet?>(null) }
    var lastTop by remember { mutableStateOf<Sheet?>(null) }
    if (cur != null) {
        if (isForm(cur)) {
            if (lastTop != cur) lastTop = cur
        } else {
            if (lastBottom != cur) lastBottom = cur
        }
        Box(Modifier.fillMaxSize().noRipple { vm.closeSheet() })
    }
    AnimatedVisibility(
        visible = cur != null && !isForm(cur),
        modifier = Modifier.align(Alignment.BottomCenter),
        enter = slideInVertically(tween(350, easing = SheetEase)) { (it * 1.3f).toInt() },
        exit = slideOutVertically(tween(350, easing = SheetEase)) { (it * 1.3f).toInt() }
    ) {
        val s = lastBottom
        if (s != null) BottomContent(vm, s)
    }
    AnimatedVisibility(
        visible = cur != null && isForm(cur),
        modifier = Modifier.align(Alignment.TopCenter),
        enter = slideInVertically(tween(350, easing = SheetEase)) { -(it * 2) },
        exit = slideOutVertically(tween(350, easing = SheetEase)) { -(it * 2) }
    ) {
        val s = lastTop
        if (s != null) FormContent(vm, s)
    }
}
