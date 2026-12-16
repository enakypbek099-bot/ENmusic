package com.enmusic.app.ui

import android.content.Context
import android.graphics.Matrix
import android.util.Log
import android.view.TextureView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import com.enmusic.app.AppViewModel
import com.enmusic.app.data.AnimatedArtwork
import com.enmusic.app.data.Track
import java.io.File

/** Видео заполняет область по ширине или высоте, лишнее обрезается, верх остаётся на месте. */
private class CropTextureView(c: Context, private val centerY: Boolean = false) : TextureView(c) {
    var aspect: Float = 0f
        set(v) {
            field = v
            applyCrop()
        }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        applyCrop()
    }

    private fun applyCrop() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || aspect <= 0f) return
        val viewAspect = vw / vh
        val py = if (centerY) vh / 2f else 0f
        val m = Matrix()
        if (aspect >= viewAspect) m.setScale(aspect / viewAspect, 1f, vw / 2f, py)
        else m.setScale(1f, viewAspect / aspect, vw / 2f, py)
        setTransform(m)
    }
}

/**
 * Дисковый кэш анимированных обложек: один SimpleCache на процесс (SimpleCache нельзя открывать
 * дважды для одной папки), LRU, до 100 МБ. Повтор видео и повторное открытие экрана берут данные с диска.
 */
@androidx.annotation.OptIn(UnstableApi::class)
private object AnimCoverCache {
    private const val MAX_BYTES = 100L * 1024L * 1024L

    @Volatile
    private var cache: SimpleCache? = null

    fun get(ctx: Context): SimpleCache {
        cache?.let { return it }
        return synchronized(this) {
            cache ?: SimpleCache(
                File(ctx.applicationContext.cacheDir, "anim_cache"),
                LeastRecentlyUsedCacheEvictor(MAX_BYTES),
                StandaloneDatabaseProvider(ctx.applicationContext)
            ).also { cache = it }
        }
    }

    fun dataSourceFactory(ctx: Context): CacheDataSource.Factory {
        val app = ctx.applicationContext
        return CacheDataSource.Factory()
            .setCache(get(app))
            .setUpstreamDataSourceFactory(DefaultDataSource.Factory(app))
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }
}

/**
 * Анимированная обложка поверх обычной. Пока видео не показало первый кадр, видна обычная обложка.
 * Видео без звука, по кругу; идёт только пока играет музыка и открыта страница с обложкой.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun AnimatedCover(vm: AppViewModel, t: Track, active: Boolean, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    var url by remember(t.id) { mutableStateOf(AnimatedArtwork.cached(ctx, t.id)) }
    val hasDur = vm.duration > 0L
    LaunchedEffect(t.id, hasDur) {
        if (url == null && hasDur) url = AnimatedArtwork.resolve(ctx, t, vm.duration)
    }
    val u = url
    if (u.isNullOrEmpty()) return

    val player = remember(u) {
        ExoPlayer.Builder(ctx)
            .setMediaSourceFactory(DefaultMediaSourceFactory(AnimCoverCache.dataSourceFactory(ctx)))
            .build()
            .apply {
                volume = 0f
                repeatMode = Player.REPEAT_MODE_ALL
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .setMaxVideoSize(720, 960)
                    .setMaxVideoBitrate(1_200_000)
                    .build()
                setMediaItem(MediaItem.fromUri(u))
                prepare()
            }
    }
    var shown by remember(u) { mutableStateOf(false) }
    var aspect by remember(u) { mutableStateOf(0f) }
    var started by remember(u) { mutableStateOf(true) }

    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                shown = true
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
            }
        }
        player.addListener(l)
        onDispose {
            player.removeListener(l)
            player.release()
        }
    }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) started = false
            if (e == Lifecycle.Event.ON_START) started = true
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(player, vm.isPlaying, active, started) {
        player.playWhenReady = vm.isPlaying && active && started
    }

    val a by animateFloatAsState(if (shown) 1f else 0f, tween(250), label = "animCover")
    AndroidView(
        factory = { c -> CropTextureView(c) },
        update = { tv ->
            player.setVideoTextureView(tv)
            tv.aspect = aspect
        },
        modifier = modifier.graphicsLayer { alpha = a }
    )
}

/**
 * Фактическое качество воспроизводимого видео баннера. 0: значение неизвестно.
 * bitrateKbps: битрейт выбранного варианта HLS из плейлиста (не измеренный поток).
 */
data class BannerVideoStats(
    val width: Int = 0,
    val height: Int = 0,
    val bitrateKbps: Int = 0,
    val frameRate: Float = 0f
)

private const val BANNER_TAG = "AnimatedBanner"

// Быстрый старт: первый кадр после 0.5 с данных, после остановки буфера 1 с. Минимум 3 с, максимум 10 с: баннер короткий и зациклен.
private const val BANNER_MIN_BUFFER_MS = 3_000
private const val BANNER_MAX_BUFFER_MS = 10_000
private const val BANNER_START_BUFFER_MS = 500
private const val BANNER_REBUFFER_MS = 1_000

private fun positive(v: Int): Int = if (v > 0) v else 0

/** Собирает показатели из формата выбранной дорожки и размера, о котором сообщил плеер (размер плеера точнее). */
private fun bannerStats(f: Format?, width: Int, height: Int): BannerVideoStats {
    val br = if (f == null) 0 else if (f.bitrate > 0) f.bitrate else positive(f.peakBitrate)
    return BannerVideoStats(
        width = if (width > 0) width else positive(f?.width ?: 0),
        height = if (height > 0) height else positive(f?.height ?: 0),
        bitrateKbps = br / 1000,
        frameRate = if (f != null && f.frameRate > 0f) f.frameRate else 0f
    )
}

/** Выбранная видеодорожка из списка дорожек плеера (null, пока выбор не сделан). */
private fun selectedVideoFormat(tracks: Tracks): Format? {
    for (g in tracks.groups) {
        if (g.type != C.TRACK_TYPE_VIDEO) continue
        for (i in 0 until g.length) {
            if (g.isTrackSelected(i)) return g.getTrackFormat(i)
        }
    }
    return null
}

/**
 * Анимированное видео крупного баннера Главной по готовой ссылке (HLS .m3u8 из OnlineMix.videoUrl).
 * Не зависит от настройки анимированных обложек плеера. Видео без звука, по кругу, без аудиодорожки.
 * Пока первый кадр не показан, компонент прозрачный (под ним видна обычная обложка), затем плавно проявляется.
 * active = false или уход приложения в фон ставят видео на паузу; ExoPlayer освобождается при смене ссылки и при уходе с экрана.
 *
 * Источник: HlsMediaSource с дисковым кэшем AnimCoverCache (плейлисты и сегменты повторного показа идут с диска),
 * нагрузка с быстрым стартом. Дорожка выбирается по максимальному качеству: до 1080x1440 и без ограничения битрейта.
 * onStats получает реальное разрешение и битрейт выбранного варианта после первого кадра и при каждом изменении,
 * поэтому на запуск воспроизведения отслеживание не влияет: до первого кадра значения только запоминаются.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun AnimatedBannerVideo(
    url: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onStats: ((BannerVideoStats) -> Unit)? = null
) {
    if (url.isEmpty()) return
    val ctx = LocalContext.current
    val player = remember(url) {
        val dataSources = AnimCoverCache.dataSourceFactory(ctx)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                BANNER_MIN_BUFFER_MS,
                BANNER_MAX_BUFFER_MS,
                BANNER_START_BUFFER_MS,
                BANNER_REBUFFER_MS
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        // Баннеры приходят как HLS; ссылка другого формата всё равно играет через обычную фабрику.
        val isHls = url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
        val factory: MediaSource.Factory = if (isHls) {
            // Chunkless: плейлист дорожек не загружается до старта, если кодеки описаны в мастер-плейлисте.
            HlsMediaSource.Factory(dataSources).setAllowChunklessPreparation(true)
        } else {
            DefaultMediaSourceFactory(dataSources)
        }
        ExoPlayer.Builder(ctx)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(factory)
            .build()
            .apply {
                volume = 0f
                repeatMode = Player.REPEAT_MODE_ALL
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .setMaxVideoSize(1080, 1440)
                    .setMaxVideoBitrate(Int.MAX_VALUE)
                    .setForceHighestSupportedBitrate(true)
                    .build()
                setMediaItem(MediaItem.fromUri(url))
                playWhenReady = false
                prepare()
            }
    }
    var shown by remember(url) { mutableStateOf(false) }
    var aspect by remember(url) { mutableStateOf(0f) }
    var started by remember(url) { mutableStateOf(true) }
    val statsCallback by rememberUpdatedState(onStats)

    DisposableEffect(url) {
        // Показатели копятся без записи в состояние Compose; наружу уходят после первого кадра и только при изменении.
        var firstFrame = false
        var selected: Format? = null
        var cur = BannerVideoStats()
        var sent = BannerVideoStats()

        fun emit() {
            if (!firstFrame || cur == sent) return
            sent = cur
            Log.d(
                BANNER_TAG,
                "Видео баннера: ${cur.width}x${cur.height}, ${cur.bitrateKbps} кбит/с, ${cur.frameRate} кадр/с"
            )
            statsCallback?.invoke(cur)
        }

        val l = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                shown = true
                firstFrame = true
                emit()
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                }
                // Формат играющего варианта (при смене варианта HLS он меняется); если плеер его ещё не знает, берём выбранную дорожку.
                val fmt = player.videoFormat ?: selected
                cur = bannerStats(fmt, videoSize.width, videoSize.height)
                emit()
            }

            override fun onTracksChanged(tracks: Tracks) {
                selected = selectedVideoFormat(tracks)
                cur = bannerStats(selected, cur.width, cur.height)
                emit()
            }
        }
        player.addListener(l)
        onDispose {
            player.removeListener(l)
            player.release()
        }
    }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_STOP) started = false
            if (e == Lifecycle.Event.ON_START) started = true
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(player, active, started) {
        player.playWhenReady = active && started
    }

    val a by animateFloatAsState(if (shown) 1f else 0f, tween(400), label = "bannerVideo")
    AndroidView(
        factory = { c -> CropTextureView(c, centerY = true) },
        update = { tv ->
            player.setVideoTextureView(tv)
            tv.aspect = aspect
        },
        modifier = modifier.graphicsLayer { alpha = a }
    )
}
