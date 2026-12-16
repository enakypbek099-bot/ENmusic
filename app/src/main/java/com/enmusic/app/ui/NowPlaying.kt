package com.enmusic.app.ui

import android.graphics.Bitmap
import android.media.AudioManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.border
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.AppViewModel
import com.enmusic.app.Sheet
import androidx.compose.animation.scaleIn
import androidx.compose.ui.graphics.TransformOrigin
import com.enmusic.app.data.AudioInfoReader
import com.enmusic.app.data.CoverCache
import com.enmusic.app.player.AudioFx
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private fun tintFor(bmp: ImageBitmap?): Color {
    if (bmp == null) return Color(0xFF17171A)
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
            val w = 1.0 + (maxOf(pr, pg, pb) - minOf(pr, pg, pb)) / 64.0
            r += pr * w
            g += pg * w
            b += pb * w
            n += w
        }
    }
    return Color(
        (r / n * 0.42).toInt().coerceIn(0, 255),
        (g / n * 0.42).toInt().coerceIn(0, 255),
        (b / n * 0.42).toInt().coerceIn(0, 255)
    )
}

private fun fmtMs(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "${s / 60}:${"%02d".format(s % 60)}"
}

@Composable
private fun Modifier.tap(onClick: () -> Unit): Modifier =
    this.clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)

@Composable
fun ThinSlider(
    value: Float,
    trackHeight: Dp,
    height: Dp,
    onChange: (Float) -> Unit,
    onDone: (Float) -> Unit,
    modifier: Modifier = Modifier
) {
    var pressed by remember { mutableStateOf(false) }
    val th by animateDpAsState(if (pressed) trackHeight * 2 else trackHeight, tween(150), label = "th")
    Box(
        modifier
            .height(height)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    pressed = true
                    var last = (down.position.x / size.width).coerceIn(0f, 1f)
                    onChange(last)
                    down.consume()
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull() ?: break
                        if (!c.pressed) break
                        last = (c.position.x / size.width).coerceIn(0f, 1f)
                        onChange(last)
                        c.consume()
                    }
                    pressed = false
                    onDone(last)
                }
            },
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(th)
                .clip(RoundedCornerShape(50))
                .background(Color(0x42FFFFFF))
        ) {
            Box(
                Modifier
                    .fillMaxWidth(value.coerceIn(0f, 1f))
                    .fillMaxHeight()
                    .background(Color(0xEBFFFFFF))
            )
        }
    }
}

@Composable
fun NowPlaying(vm: AppViewModel, onClose: () -> Unit) {
    val t = vm.tracks.firstOrNull { it.id == vm.currentId } ?: return
    val ctx = LocalContext.current

    val small = remember(t.id) { CoverCache.peek(t) }
    var big by remember(t.id) { mutableStateOf(CoverCache.peekBig(t)) }
    LaunchedEffect(t.id) {
        if (big == null) big = CoverCache.loadBig(ctx, t)
    }
    val tintTarget = remember(t.id, big) { tintFor(big ?: small) }
    val tint by animateColorAsState(tintTarget, tween(600), label = "tint")

    // Реальные данные файла: формат, битность, частота, битрейт, каналы, альбом
    var info by remember(t.id) { mutableStateOf(AudioInfoReader.peek(t)) }
    LaunchedEffect(t.id) {
        if (info == null) info = AudioInfoReader.load(ctx, t)
    }

    var showLy by remember { mutableStateOf(false) }
    val coverA by animateFloatAsState(if (showLy) 0f else 1f, tween(400), label = "coverA")
    var ctlPx by remember { mutableIntStateOf(0) }
    val ctlDp = with(LocalDensity.current) { ctlPx.toDp() }
    var micMode by remember { mutableIntStateOf(0) }
    var vocalP by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(micMode) {
        if (micMode == 1) {
            delay(2600)
            micMode = 2
            vocalP = 1f
            AudioFx.update { it.copy(vocal = 1f) }
        }
    }
    LaunchedEffect(showLy) {
        if (!showLy) {
            micMode = 0
            vocalP = 1f
            AudioFx.update { it.copy(vocal = 1f) }
        }
    }

    // --- Автоскрытие элементов на странице текста ---
    var showTr by remember { mutableStateOf(false) }
    var showMic by remember { mutableStateOf(false) }
    var showAll by remember { mutableStateOf(false) }
    var revealTick by remember { mutableIntStateOf(0) }
    var revealMs by remember { mutableLongStateOf(4500L) }
    var toolRect by remember { mutableStateOf(Rect.Zero) }
    var headerPx by remember { mutableIntStateOf(0) }
    fun reveal(tr: Boolean, mic: Boolean, ms: Long) {
        if (tr) showTr = true
        if (mic) showMic = true
        if (tr && mic) showAll = true
        revealMs = ms
        revealTick++
    }
    LaunchedEffect(revealTick) {
        if (revealTick > 0) {
            delay(revealMs)
            showTr = false
            showMic = false
            showAll = false
        }
    }
    // при входе в текст и при смене трека всё видно 4.5 сек
    LaunchedEffect(showLy) {
        if (showLy) reveal(true, true, 4500L) else { showTr = false; showMic = false; showAll = false }
    }
    LaunchedEffect(t.id) {
        if (showLy) reveal(true, true, 4500L)
    }

    var dragP by remember { mutableStateOf<Float?>(null) }
    val dur = vm.duration
    val pos = vm.position
    val progress = dragP ?: if (dur > 0) pos.toFloat() / dur else 0f
    val shownPos = if (dragP != null) (dragP!! * dur).toLong() else pos
    // на странице текста скрывается весь интерфейс (прогресс, кнопки, громкость, нижний ряд)
    val uiShown = !showLy || showAll || dragP != null
    val uiA by animateFloatAsState(if (uiShown) 1f else 0f, tween(400), label = "uiA")

    val am = remember { ctx.getSystemService(AudioManager::class.java) }
    val maxVol = remember { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var vol by remember { mutableFloatStateOf(am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVol) }

    Box(
        Modifier
            .fillMaxSize()
            .background(tint)
            .pointerInput(Unit) { detectTapGestures(onTap = { }) }
            .pointerInput(showLy) {
                if (!showLy) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val up = waitForUpOrCancellation(PointerEventPass.Initial)
                    if (up != null && (up.position - down.position).getDistance() < viewConfiguration.touchSlop * 2f) {
                        val p = down.position
                        // шапка (обложка, название, звезда, три точки) всегда видна: нажатия по ней ничего не показывают
                        if (p.y < headerPx) return@awaitEachGesture
                        val m = 20.dp.toPx()
                        val inRow = p.y in (toolRect.top - m)..(toolRect.bottom + m)
                        val leftZone = inRow && p.x < toolRect.left + 72.dp.toPx()
                        val rightZone = inRow && p.x > toolRect.right - 84.dp.toPx()
                        when {
                            leftZone -> reveal(true, false, 4500L)
                            rightZone -> reveal(false, true, 4500L)
                            else -> reveal(true, true, 4500L)
                        }
                    }
                }
            }
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.58f)
                .align(Alignment.TopCenter)
                .graphicsLayer {
                    compositingStrategy = CompositingStrategy.Offscreen
                    alpha = coverA
                }
                .drawWithContent {
                    drawContent()
                    drawRect(
                        Brush.verticalGradient(
                            0f to Color.Black,
                            0.88f to Color.Black,
                            0.95f to Color(0x80000000),
                            1f to Color.Transparent
                        ),
                        blendMode = BlendMode.DstIn
                    )
                }
                .pointerInput(Unit) {
                    var acc = 0f
                    detectVerticalDragGestures(
                        onDragStart = { acc = 0f },
                        onDragEnd = { if (acc > 110.dp.toPx()) onClose() },
                        onVerticalDrag = { _, d -> acc += d }
                    )
                }
        ) {
            FadeImage(small, Modifier.fillMaxSize(), null, t.id, Alignment.TopCenter)
            FadeImage(big, Modifier.fillMaxSize(), null, t.id + "b", Alignment.TopCenter)
            if (vm.animOn) AnimatedCover(vm, t, !showLy, Modifier.fillMaxSize())
        }

        AnimatedVisibility(
            visible = showLy,
            enter = fadeIn(tween(400)),
            exit = fadeOut(tween(300)),
            modifier = Modifier.fillMaxSize()
        ) {
            // пока интерфейс скрыт, текст занимает весь экран до низа; при показе возвращается над кнопками
            LyricsPane(vm, t.id, ctlDp * uiA + 28.dp * (1f - uiA), uiA)
        }

        // шапка на странице текста: маленькая обложка, название, исполнитель, звезда и три точки
        AnimatedVisibility(
            visible = showLy,
            enter = fadeIn(tween(400)),
            exit = fadeOut(tween(300)),
            modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth()
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .onSizeChanged { headerPx = it.height }
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF17171A))) {
                    FadeImage(big ?: small, Modifier.fillMaxSize(), null, t.id + "h", Alignment.Center)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        t.title,
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.ExtraBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        t.artist,
                        color = Color(0x9EFFFFFF),
                        fontSize = 16.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.tap { vm.openArtist(t.artist) }
                    )
                }
                Box(Modifier.size(44.dp).tap { vm.toggleFav(t.id) }, contentAlignment = Alignment.Center) {
                    SvgIcon(Ic.STAR, 28.dp, Color.White, filled = vm.isFav(t.id), stroke = 2.2f)
                }
                Box(Modifier.size(44.dp).tap { vm.openSheet(Sheet.SongMenu(t.id)) }, contentAlignment = Alignment.Center) {
                    DotsIcon(Color.White, 28.dp)
                }
            }
        }

        AnimatedVisibility(
            visible = showLy && micMode == 2,
            enter = fadeIn(tween(400)) + scaleIn(tween(500), initialScale = 0.45f, transformOrigin = TransformOrigin(0.5f, 1f)),
            exit = fadeOut(tween(200)),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 24.dp, bottom = (ctlDp - 40.dp).coerceAtLeast(0.dp))
        ) {
            VocalSlider(vocalP, { vocalP = it; AudioFx.update { s -> s.copy(vocal = it) } })
        }

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .onSizeChanged { ctlPx = it.height }
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 18.dp)
        ) {
            AnimatedVisibility(visible = !showLy) {
                Column {
                    TechInfoLine(info)
                    Spacer(Modifier.height(if (info?.techLine().isNullOrEmpty()) 0.dp else 12.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                t.title,
                                color = Color.White,
                                fontSize = 22.sp,
                                fontWeight = FontWeight.ExtraBold,
                                lineHeight = 26.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                t.artist,
                                color = Color(0xB8FFFFFF),
                                fontSize = 19.sp,
                                lineHeight = 23.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.tap { vm.openArtist(t.artist) }
                            )
                            val album = info?.album.orEmpty()
                            if (album.isNotEmpty()) {
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    album,
                                    color = Color(0x80FFFFFF),
                                    fontSize = 14.sp,
                                    lineHeight = 18.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        Box(Modifier.size(44.dp).tap { vm.toggleFav(t.id) }, contentAlignment = Alignment.Center) {
                            SvgIcon(Ic.STAR, 28.dp, Color.White, filled = vm.isFav(t.id), stroke = 2.2f)
                        }
                        Box(Modifier.size(44.dp).tap { vm.openSheet(Sheet.SongMenu(t.id)) }, contentAlignment = Alignment.Center) {
                            DotsIcon(Color.White, 28.dp)
                        }
                    }

                    Spacer(Modifier.height(18.dp))
                }
            }
            AnimatedVisibility(visible = showLy, enter = fadeIn(tween(300)), exit = fadeOut(tween(200))) {
                Column(Modifier.onGloballyPositioned { toolRect = it.boundsInRoot() }) {
                    LyricsToolRow(
                        trOn = vm.trOn,
                        micMode = micMode,
                        trShown = showTr,
                        micShown = showMic || micMode != 0,
                        onTr = { vm.toggleTr(t.id) },
                        onMic = { if (micMode == 0) micMode = 1 },
                        onVocalOff = {
                            micMode = 0
                            vocalP = 1f
                            AudioFx.update { it.copy(vocal = 1f) }
                        }
                    )
                    Spacer(Modifier.height(10.dp))
                }
            }
            Column(Modifier.graphicsLayer { alpha = uiA }) {
            ThinSlider(
                value = progress,
                trackHeight = 5.dp,
                height = 30.dp,
                onChange = { dragP = it },
                onDone = {
                    vm.seekTo((it * dur).toLong())
                    dragP = null
                },
                modifier = Modifier.fillMaxWidth()
            )
            Box(Modifier.fillMaxWidth()) {
                Text(fmtMs(shownPos), color = Color(0x99FFFFFF), fontSize = 12.sp, modifier = Modifier.align(Alignment.CenterStart))
                Box(Modifier.align(Alignment.Center)) {
                    val lossless = info?.lossless ?: (!t.online && (t.q == "HI-RES" || t.q == "CD"))
                    val hiRes = info?.hiRes ?: (t.q == "HI-RES")
                    if (!t.atmos && lossless) {
                        HiResLosslessIndicator(hiRes)
                    } else {
                        QualityBadge(t, big = true)
                    }
                }
                Text(
                    "-" + fmtMs(dur - shownPos),
                    color = Color(0x99FFFFFF),
                    fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.CenterEnd)
                )
            }

            Spacer(Modifier.height(14.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(48.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(64.dp).tap { vm.prev() }, contentAlignment = Alignment.Center) {
                    SvgIcon(Ic.RW, 38.dp, Color.White, filled = true)
                }
                Box(Modifier.size(76.dp).tap { vm.togglePlay() }, contentAlignment = Alignment.Center) {
                    SvgIcon(if (vm.isPlaying) Ic.PAUSE else Ic.PLAY, 54.dp, Color.White, filled = true)
                }
                Box(Modifier.size(64.dp).tap { vm.next() }, contentAlignment = Alignment.Center) {
                    SvgIcon(Ic.FW, 38.dp, Color.White, filled = true)
                }
            }

            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SvgIcon(Ic.VOL_LOW, 18.dp, Color(0xB3FFFFFF), filled = true)
                Spacer(Modifier.width(10.dp))
                ThinSlider(
                    value = vol,
                    trackHeight = 5.dp,
                    height = 24.dp,
                    onChange = {
                        vol = it
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, (it * maxVol).roundToInt(), 0)
                    },
                    onDone = { },
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(10.dp))
                SvgIcon(
                    Ic.VOL_HIGH_STROKE,
                    18.dp,
                    Color(0xB3FFFFFF),
                    stroke = 2f,
                    fillPaths = Ic.VOL_HIGH_FILL
                )
            }

            Spacer(Modifier.height(20.dp))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val lyShape = RoundedCornerShape(14.dp)
                Box(
                    Modifier
                        .clip(lyShape)
                        .background(if (showLy) Color(0x33FFFFFF) else Color.Transparent)
                        .border(1.dp, if (showLy) Color(0x40FFFFFF) else Color.Transparent, lyShape)
                        .tap { showLy = !showLy }
                        .padding(horizontal = 20.dp, vertical = 8.dp)
                ) {
                    SvgIcon(Ic.LYRICS_STROKE, 28.dp, Color.White, stroke = 2.1f, fillPaths = Ic.LYRICS_FILL)
                }
                val dv = devView(null, vm.route)
                Column(
                    Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    DeviceIcon(dv.icon, dv.bt, 30.dp)
                    Text(
                        dv.label,
                        color = Color(0xB8FFFFFF),
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 200.dp)
                    )
                }
                Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp).tap { vm.openPlaylist("q") }) {
                    SvgIcon(Ic.QUEUE_STROKE, 28.dp, Color.White, stroke = 2.1f, fillPaths = Ic.QUEUE_FILL)
                }
            }
            }
        }
        if (showLy && !uiShown) {
            // пока интерфейс скрыт, первое нажатие только показывает его и не вызывает кнопки
            val blockH = with(LocalDensity.current) { (ctlPx - toolRect.height).coerceAtLeast(0f).toDp() }
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(blockH)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val d = awaitFirstDown(requireUnconsumed = false)
                            d.consume()
                            while (true) {
                                val ev = awaitPointerEvent()
                                ev.changes.forEach { c -> c.consume() }
                                if (ev.changes.none { c -> c.pressed }) break
                            }
                        }
                    }
            )
        }
    }
}
