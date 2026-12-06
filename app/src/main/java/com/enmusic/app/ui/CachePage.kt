package com.enmusic.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.data.AudioCache
import com.enmusic.app.data.Track
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private val CacheRed = Color(0xFFFF453A)
private const val PAGE_STEP = 50

/** Объём в МБ или ГБ: 0 МБ, 4,2 МБ, 142 МБ, 1,5 ГБ. */
fun fmtCacheSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return when {
        mb >= 1024.0 -> String.format(Locale("ru"), "%.1f ГБ", mb / 1024.0)
        mb >= 10.0 -> String.format(Locale("ru"), "%d МБ", Math.round(mb))
        mb > 0.0 -> String.format(Locale("ru"), "%.1f МБ", mb)
        else -> "0 МБ"
    }
}

/** Страница «Кэш аудио»: переключатель «Не кэшировать», объём и лимит, «Очистить всё», список треков с выбором и удалением. */
@Composable
fun CachePage() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val entries = remember { mutableStateListOf<AudioCache.Entry>() }
    val selected = remember { mutableStateListOf<String>() }
    var total by remember { mutableLongStateOf(0L) }
    var limit by remember { mutableLongStateOf(AudioCache.DEFAULT_LIMIT) }
    var off by remember { mutableStateOf(AudioCache.isCacheDisabled(ctx)) }
    var ready by remember { mutableStateOf(false) }
    var shown by remember { mutableIntStateOf(PAGE_STEP) }
    var confirmClear by remember { mutableStateOf(false) }

    suspend fun reload() {
        val list = withContext(Dispatchers.IO) { AudioCache.list(ctx) }
        val size = withContext(Dispatchers.IO) { AudioCache.totalBytes(ctx) }
        val lim = withContext(Dispatchers.IO) { AudioCache.limitOf(ctx) }
        entries.clear()
        entries.addAll(list)
        selected.retainAll(list.map { it.key }.toSet())
        total = size
        limit = lim
        ready = true
    }

    LaunchedEffect(Unit) { reload() }
    // подтверждение «Очистить всё» само сбрасывается через 3 секунды
    LaunchedEffect(confirmClear) {
        if (confirmClear) {
            delay(3000)
            confirmClear = false
        }
    }

    SettingsPage("Кэш аудио", onBack = { SettingsNav.back() }) {
        SetGroup {
            SetRow(
                Ic2.NO_CACHE,
                "Не кэшировать",
                "Новые треки не записываются в кэш. Сохранённые играют как обычно",
                trailing = { EnSwitch(off) }
            ) {
                off = !off
                AudioCache.setCacheDisabled(ctx, off)
            }
        }
        SetGroup {
            SetRow(
                Ic2.CACHE,
                "Занято в кэше",
                "Лимит: ${fmtCacheSize(limit)}",
                trailing = {
                    Text(fmtCacheSize(total), color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                }
            ) { }
            Dim(off = entries.isEmpty()) {
                SetRow(
                    Ic2.CLEAR,
                    "Очистить всё",
                    if (confirmClear) "Нажмите ещё раз: удалится ${fmtCacheSize(total)}" else "Скачанные и локальные файлы не затрагиваются",
                    divider = true,
                    trailing = { }
                ) {
                    if (!confirmClear) {
                        confirmClear = true
                    } else {
                        confirmClear = false
                        scope.launch {
                            withContext(Dispatchers.IO) { AudioCache.clear(ctx) }
                            selected.clear()
                            reload()
                        }
                    }
                }
            }
        }

        EqHeader("Закэшированные треки", if (entries.isNotEmpty()) entries.size.toString() else null)
        if (ready && entries.isEmpty()) {
            SetGroup {
                Box(Modifier.fillMaxWidth().padding(vertical = 30.dp), contentAlignment = Alignment.Center) {
                    Text("Кэш пуст", color = SetGray, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                }
            }
        } else if (entries.isNotEmpty()) {
            val all = selected.size == entries.size
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                CachePill(Ic2.CHECK, if (all) "Снять выбор" else "Выбрать все", true, false, Modifier.weight(1f)) {
                    selected.clear()
                    if (!all) selected.addAll(entries.map { it.key })
                }
                CachePill(
                    Ic2.DELETE_SEL,
                    if (selected.isEmpty()) "Удалить" else "Удалить (${selected.size})",
                    selected.isNotEmpty(),
                    true,
                    Modifier.weight(1f)
                ) {
                    val keys = selected.toList()
                    scope.launch {
                        withContext(Dispatchers.IO) { keys.forEach { AudioCache.remove(ctx, it) } }
                        selected.clear()
                        reload()
                    }
                }
            }
            SetGroup {
                val n = minOf(shown, entries.size)
                for (i in 0 until n) {
                    val e = entries[i]
                    key(e.key) {
                        CacheRow(e, e.key in selected, i > 0) {
                            if (e.key in selected) selected.remove(e.key) else selected.add(e.key)
                        }
                    }
                }
                if (entries.size > n) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .drawBehind { drawRect(SetLine, Offset.Zero, Size(size.width, 1.dp.toPx())) }
                            .pressFade { shown += PAGE_STEP }
                            .padding(16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("Показать ещё", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

/** Кнопка-таблетка над списком: выбрать все / удалить выбранные. */
@Composable
private fun CachePill(
    icon: List<String>,
    text: String,
    enabled: Boolean,
    danger: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val tint = if (danger && enabled) CacheRed else Color.White
    Row(
        modifier
            .height(46.dp)
            .alpha(if (enabled) 1f else 0.4f)
            .clip(shape)
            .background(SetBg)
            .border(1.dp, SetLine, shape)
            .pressFade { if (enabled) onClick() },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        SvgIcon(icon, 20.dp, tint, stroke = 2f)
        Spacer(Modifier.size(8.dp))
        Text(text, color = tint, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Строка трека: флажок, круглая обложка, название и исполнитель, размер на диске. */
@Composable
private fun CacheRow(e: AudioCache.Entry, on: Boolean, divider: Boolean, onClick: () -> Unit) {
    val tr = remember(e.id, e.cover) {
        Track(id = e.id, uri = "", fname = "", title = e.title, artist = e.artist, genre = "", online = true, cover = e.cover)
    }
    val sub = if (e.full) e.artist else (e.artist + if (e.artist.isEmpty()) "Не целиком" else " · не целиком")
    Row(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                if (divider) drawRect(SetLine, Offset.Zero, Size(size.width, 1.dp.toPx()))
            }
            .pressFade(onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CacheCheck(on)
        Spacer(Modifier.size(12.dp))
        Cover(tr, 46.dp, CircleShape)
        Spacer(Modifier.size(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                e.title,
                color = Color.White,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (sub.isNotEmpty()) {
                Text(
                    sub,
                    color = SetGray,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Spacer(Modifier.size(10.dp))
        Text(fmtCacheSize(e.bytes), color = SetGray, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** Круглый флажок выбора: пустой круг или белый круг с галочкой. */
@Composable
private fun CacheCheck(on: Boolean) {
    val base = Modifier.size(24.dp).clip(CircleShape)
    Box(
        if (on) base.background(Color(0xEBFFFFFF)) else base.border(1.5.dp, Color(0x66FFFFFF), CircleShape),
        contentAlignment = Alignment.Center
    ) {
        if (on) SvgIcon(Ic2.CHECK, 15.dp, Color(0xFF16161A), stroke = 2.8f)
    }
}
