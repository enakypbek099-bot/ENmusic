package com.enmusic.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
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
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.enmusic.app.AppViewModel
import com.enmusic.app.data.Track
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private fun loadLarge(ctx: android.content.Context, t: Track): Bitmap? {
    val r = MediaMetadataRetriever()
    return try {
        r.setDataSource(ctx, Uri.parse(t.uri))
        val data = r.embeddedPicture ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val side = minOf(bounds.outWidth, bounds.outHeight)
        val opts = BitmapFactory.Options().apply { inSampleSize = maxOf(1, side / 1200) }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    } catch (e: Exception) {
        null
    } finally {
        try {
            r.release()
        } catch (e: Exception) {
        }
    }
}

private fun tintFor(t: Track, bmp: Bitmap?): Color {
    if (bmp == null) {
        var h = 0
        for (ch in t.artist) h = (h * 31 + ch.code) % 360
        return Color.hsl(h.toFloat(), 0.35f, 0.17f)
    }
    val s = Bitmap.createScaledBitmap(bmp, 8, 8, true)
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
    BackHandler(onBack = onClose)

    val loadRes by produceState<Pair<String, Bitmap?>?>(null, t.id) {
        value = t.id to withContext(Dispatchers.IO) { loadLarge(ctx, t) }
    }
    val loaded = loadRes?.first == t.id
    val big: Bitmap? = if (loaded) loadRes?.second else null
    val tintTarget = remember(t.id, big) { tintFor(t, big) }
    val tint by animateColorAsState(tintTarget, tween(600), label = "tint")

    var dragP by remember { mutableStateOf<Float?>(null) }
    val dur = vm.duration
    val pos = vm.position
    val progress = dragP ?: if (dur > 0) pos.toFloat() / dur else 0f
    val shownPos = if (dragP != null) (dragP!! * dur).toLong() else pos

    val am = remember { ctx.getSystemService(AudioManager::class.java) }
    val maxVol = remember { am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var vol by remember { mutableFloatStateOf(am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVol) }

    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val enterBlur by animateDpAsState(if (entered) 0.dp else 28.dp, tween(550), label = "enterBlur")

    Box(
        Modifier
            .fillMaxSize()
            .blur(enterBlur)
            .background(tint)
            .pointerInput(Unit) { detectTapGestures(onTap = { }) }
    ) {
        val g = gradFor(t.artist)
        Box(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.58f)
                .align(Alignment.TopCenter)
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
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
            val b = big
            if (b != null) {
                val img = remember(b) { b.asImageBitmap() }
                Image(img, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, alignment = Alignment.TopCenter)
            } else if (loaded) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Brush.linearGradient(listOf(g.first, g.second))),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        t.artist.take(1).uppercase(),
                        color = Color(0xD9FFFFFF),
                        fontSize = 140.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
        }

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 18.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        t.title,
                        color = Color.White,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                        lineHeight = 23.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        t.artist,
                        color = Color(0x9EFFFFFF),
                        fontSize = 18.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(Modifier.size(44.dp).tap { vm.toggleFav(t.id) }, contentAlignment = Alignment.Center) {
                    SvgIcon(Ic.STAR, 28.dp, Color.White, filled = t.fav, stroke = 2.2f)
                }
                Box(Modifier.size(44.dp).tap { }, contentAlignment = Alignment.Center) {
                    DotsIcon(Color.White, 28.dp)
                }
            }

            Spacer(Modifier.height(18.dp))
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
                    QualityBadge(t, big = true)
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
                Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp).tap { }) {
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
                Box(Modifier.padding(horizontal = 20.dp, vertical = 8.dp).tap { }) {
                    SvgIcon(Ic.QUEUE_STROKE, 28.dp, Color.White, stroke = 2.1f, fillPaths = Ic.QUEUE_FILL)
                }
            }
        }
    }
}
