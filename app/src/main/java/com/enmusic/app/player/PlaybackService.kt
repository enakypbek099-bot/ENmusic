package com.enmusic.app.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.enmusic.app.MainActivity
import com.enmusic.app.R
import com.enmusic.app.data.AudioCache
import com.enmusic.app.data.MetaReader
import com.enmusic.app.data.OnlineApi
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Float32-цепочка обработки перед системным sink.
 *
 * Встроенные обработчики DefaultAudioSink не работают при float-выходе (24/32 бит и float идут мимо них),
 * поэтому в Hi-Res режиме обработка вынесена сюда: вход приводится к Float 32, проходит через обработчики
 * (эквалайзер наушников, баланс, ресемплер) и уходит во внутренний sink уже в Float 32 и на целевой частоте.
 *
 * bypass = true (режим perfect): цепочка не создаётся, формат и данные уходят во внутренний sink без изменений.
 * Если обработчики не приняли формат или ни один не активен, поток тоже идёт без изменений.
 * Значение bypass читается при каждой настройке sink (смена трека или формата, перезапуск плеера).
 *
 * DspPrecision.FLOAT64: перевод входа (16/24/32 бит, Float) в Float 32 считается в Double с одним округлением
 * на границе цепочки. Интерфейс AudioProcessor передаёт буферы в Float 32, поэтому между обработчиками данные
 * остаются Float 32, а расчёты внутри DVC и PEQ идут в Double.
 *
 * Качество онлайн-потока (OnlineStreams.Resolved) передаётся в HiResEngine через pushOnline().
 */
@OptIn(UnstableApi::class)
class FloatChainAudioSink(
    inner: AudioSink,
    private val processors: List<AudioProcessor>
) : ForwardingAudioSink(inner) {

    /** true: чистый тракт, обработчики полностью обходятся. */
    @Volatile
    var bypass = true

    /** Частота исходного файла (до ресемплера). Читает HiResAudioSink, чтобы движок знал частоту файла. */
    @Volatile
    var sourceRate = 0

    /**
     * Вызывается в configure() сразу после чтения частоты файла и до настройки цепочки процессоров.
     * Движок ставит по ней целевую частоту ресемплера, поэтому перезапуск плеера для смены частоты не нужен.
     */
    @Volatile
    var onSourceRate: ((Int) -> Unit)? = null

    /** Запрошенная точность обработки. Читается при каждой настройке sink. */
    @Volatile
    var precision: DspPrecision = DspPrecision.FLOAT32

    /** Точность, с которой цепочка настроена на самом деле: FLOAT64 только при активной цепочке. */
    @Volatile
    var activePrecision: DspPrecision = DspPrecision.FLOAT32
        private set

    /** Сообщает о каждой настройке цепочки: (цепочка активна, реальная точность). Вызывается из потока плеера. */
    @Volatile
    var onChainState: ((Boolean, DspPrecision) -> Unit)? = null

    /** Движок, которому уходит описание источника вместе с качеством онлайн-потока. */
    @Volatile
    private var engine: HiResEngine? = null

    /** Поток текущего онлайн-трека, который найден OnlineStreams (null: трек не онлайн или поток ещё не найден). */
    @Volatile
    var online: OnlineStreams.Resolved? = null
        private set

    /** Подключает или отключает движок. Вызывается на главном потоке вместе со сборкой и освобождением движков. */
    fun attachEngine(e: HiResEngine?) {
        engine = e
    }

    /**
     * Передаёт движку описание источника: формат файла плюс сервис и выбранное качество онлайн-потока.
     * r = null: трек не онлайн, движок получает только формат файла. Вызывать на главном потоке.
     */
    fun pushOnline(baseInfo: String, r: OnlineStreams.Resolved?) {
        online = r
        engine?.setSourceInfo(if (r == null) baseInfo else withOnline(baseInfo, r))
    }

    private var f64 = false
    private var pipe: AudioProcessingPipeline? = null
    private var inEnc = C.ENCODING_INVALID
    private var outRate = 44100
    private var outFrameBytes = 8

    // Текущий входной буфер (уже в Float 32) и исходный буфер, по которому он получен.
    private var cur: ByteBuffer? = null
    private var curSrc: ByteBuffer? = null

    // Выход обработчиков, который ещё не принят внутренним sink, и его длина в кадрах.
    private var held: ByteBuffer? = null
    private var heldFrames = 0

    // true, пока held не принят внутренним sink. hasRemaining() для этого не годится:
    // нижний sink может сразу сдвинуть position и дописывать из своего буфера.
    private var heldPending = false

    private var outTimeUs = C.TIME_UNSET
    private var eosQueued = false
    private var drained = false
    private var poolBuf: ByteBuffer? = null

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        dropChain()
        Log.i(
            TAG,
            "configure: mime=${inputFormat.sampleMimeType} rate=${inputFormat.sampleRate} ch=${inputFormat.channelCount} " +
                "pcmEnc=${inputFormat.pcmEncoding} bypass=$bypass"
        )
        sourceRate = inputFormat.sampleRate
        onSourceRate?.invoke(inputFormat.sampleRate)
        var f = inputFormat
        val src = inputFormat.pcmEncoding
        if (!bypass && processors.isNotEmpty() &&
            MimeTypes.AUDIO_RAW == inputFormat.sampleMimeType && width(src) > 0
        ) {
            try {
                val pl = AudioProcessingPipeline(ImmutableList.copyOf(processors))
                val rate = if (inputFormat.sampleRate > 0) inputFormat.sampleRate else 44100
                val ch = max(1, inputFormat.channelCount)
                val out = pl.configure(AudioProcessor.AudioFormat(rate, ch, C.ENCODING_PCM_FLOAT))
                pl.flush()
                if (pl.isOperational()) {
                    pipe = pl
                    inEnc = src
                    outRate = out.sampleRate
                    outFrameBytes = max(1, width(out.encoding) * out.channelCount)
                    f = inputFormat.buildUpon()
                        .setPcmEncoding(out.encoding)
                        .setSampleRate(out.sampleRate)
                        .setChannelCount(out.channelCount)
                        .build()
                } else {
                    pl.reset()
                }
            } catch (e: AudioProcessor.UnhandledAudioFormatException) {
                // Обработчик не принял Float 32: играем чисто, без сбоя.
                Log.w(TAG, "Цепочка не приняла формат, поток идёт без обработки", e)
                pipe = null
            }
        }
        f64 = pipe != null && precision == DspPrecision.FLOAT64
        activePrecision = if (f64) DspPrecision.FLOAT64 else DspPrecision.FLOAT32
        try {
            onChainState?.invoke(pipe != null, activePrecision)
        } catch (t: Throwable) {
            Log.w(TAG, "onChainState", t)
        }
        super.configure(f, specifiedBufferSize, outputChannels)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (pipe == null) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (curSrc !== buffer) {
            // Новый входной буфер. Повторные вызовы с тем же буфером продолжают тот же проход.
            // Процессоры читают через getFloat()/asFloatBuffer(): порядок байт только native.
            buffer.order(ByteOrder.nativeOrder())
            cur = if (inEnc == C.ENCODING_PCM_FLOAT) buffer else toFloat(buffer)
            curSrc = buffer
            outTimeUs = presentationTimeUs
        }
        return pump()
    }

    /** Гоняет данные: отдаёт выход обработчиков во внутренний sink, подаёт вход. true, когда входной буфер обработан целиком. */
    private fun pump(): Boolean {
        val pl = pipe ?: return true
        while (true) {
            if (!writeHeld()) return false
            if (take(pl)) continue
            val c = cur
            if (c != null && c.hasRemaining()) {
                val before = c.remaining()
                pl.queueInput(c)
                if (c.remaining() == before && !take(pl)) return false
                continue
            }
            cur = null
            curSrc = null
            return true
        }
    }

    /** Дописывает во внутренний sink остаток выхода. false, если sink пока полон. */
    private fun writeHeld(): Boolean {
        val h = held ?: return true
        if (heldPending) {
            if (!super.handleBuffer(h, if (outTimeUs == C.TIME_UNSET) 0L else outTimeUs, 1)) {
                return false
            }
            heldPending = false
        }
        if (outTimeUs != C.TIME_UNSET) outTimeUs += heldFrames * 1_000_000L / outRate
        held = null
        return true
    }

    /** Забирает новый выход обработчиков. true, если он есть. */
    private fun take(pl: AudioProcessingPipeline): Boolean {
        val o = pl.output
        if (!o.hasRemaining()) return false
        held = o
        heldPending = true
        heldFrames = o.remaining() / outFrameBytes
        return true
    }

    override fun playToEndOfStream() {
        val pl = pipe
        if (pl != null && !drained) {
            if (!eosQueued) {
                pl.queueEndOfStream()
                eosQueued = true
            }
            // Хвост из обработчиков: если sink полон, вернёмся при следующем вызове.
            while (true) {
                if (!writeHeld()) return
                if (!take(pl)) break
            }
            drained = true
        }
        super.playToEndOfStream()
    }

    override fun isEnded(): Boolean = (pipe == null || drained) && super.isEnded()

    override fun hasPendingData(): Boolean = heldPending || super.hasPendingData()

    override fun flush() {
        cur = null
        curSrc = null
        held = null
        heldPending = false
        eosQueued = false
        drained = false
        outTimeUs = C.TIME_UNSET
        pipe?.flush()
        super.flush()
    }

    override fun reset() {
        dropChain()
        super.reset()
    }

    override fun release() {
        dropChain()
        super.release()
    }

    private fun dropChain() {
        pipe?.reset()
        pipe = null
        f64 = false
        cur = null
        curSrc = null
        held = null
        heldPending = false
        eosQueued = false
        drained = false
        outTimeUs = C.TIME_UNSET
    }

    private fun width(e: Int): Int = when (e) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    private fun read(src: ByteBuffer): Float = when (inEnc) {
        C.ENCODING_PCM_16BIT -> src.getShort() * (1f / 32768f)
        C.ENCODING_PCM_24BIT -> {
            val b0 = src.get().toInt() and 0xFF
            val b1 = src.get().toInt() and 0xFF
            val b2 = src.get().toInt()
            (((b2 shl 16) or (b1 shl 8) or b0) * (1.0 / 8388608.0)).toFloat()
        }
        C.ENCODING_PCM_32BIT -> (src.getInt() * (1.0 / 2147483648.0)).toFloat()
        else -> src.getFloat().let { if (it.isFinite()) it else 0f }
    }

    /** Тот же перевод, но в Double (режим FLOAT64): масштаб считается без промежуточного округления. */
    private fun readD(src: ByteBuffer): Double = when (inEnc) {
        C.ENCODING_PCM_16BIT -> src.getShort() / 32768.0
        C.ENCODING_PCM_24BIT -> {
            val b0 = src.get().toInt() and 0xFF
            val b1 = src.get().toInt() and 0xFF
            val b2 = src.get().toInt()
            ((b2 shl 16) or (b1 shl 8) or b0) / 8388608.0
        }
        C.ENCODING_PCM_32BIT -> src.getInt() / 2147483648.0
        else -> src.getFloat().toDouble().let { if (it.isFinite()) it else 0.0 }
    }

    /** Переводит 16/24/32 бит в Float 32 без потерь (один переиспользуемый прямой буфер). Исходный буфер потребляется целиком. */
    private fun toFloat(src: ByteBuffer): ByteBuffer {
        // getShort()/getInt()/getFloat() читают в порядке байт буфера: у декодера он может быть BIG_ENDIAN (по умолчанию у ByteBuffer),
        // а PCM из MediaCodec лежит в native order. Без этого 16-бит поток читается задом наперёд и даёт полношкальный шум.
        src.order(ByteOrder.nativeOrder())
        val n = src.remaining() / width(inEnc)
        val need = n * 4
        var b = poolBuf
        if (b == null || b.capacity() < need) {
            b = ByteBuffer.allocateDirect(max(need, 65536) * 2).order(ByteOrder.nativeOrder())
            poolBuf = b
        }
        b.clear()
        b.order(ByteOrder.nativeOrder())
        if (f64) {
            for (i in 0 until n) b.putFloat(readD(src).toFloat())
        } else {
            for (i in 0 until n) b.putFloat(read(src))
        }
        b.flip()
        src.position(src.limit())
        return b
    }

    private companion object {
        const val TAG = "FloatChainAudioSink"

        /** «FLAC · 24 бит · 96 кГц · онлайн: YouTube · качество: высокое». Без тегов файла вместо формата идёт кодек из ответа сервиса. */
        fun withOnline(base: String, r: OnlineStreams.Resolved): String {
            val svc = when {
                r.src.contains("soundcloud", ignoreCase = true) -> "SoundCloud"
                r.src.contains("youtu", ignoreCase = true) -> "YouTube"
                else -> ""
            }
            val mime = r.mime.lowercase()
            val codec = when {
                mime.contains("opus") -> "Opus"
                mime.contains("mp4") || mime.contains("aac") -> "AAC"
                mime.contains("mpeg") -> "MP3"
                mime.contains("vorbis") -> "Vorbis"
                else -> r.ext.uppercase()
            }
            val quality = when (OnlineStreams.quality) {
                OnlineStreams.Q_LOW -> "низкое"
                OnlineStreams.Q_MID -> "среднее"
                OnlineStreams.Q_HIGH -> "высокое"
                else -> "авто"
            }
            val parts = ArrayList<String>(4)
            if (base.isNotBlank()) parts.add(base) else if (codec.isNotEmpty()) parts.add(codec)
            parts.add(if (svc.isNotEmpty()) "онлайн: $svc" else "онлайн")
            parts.add("качество: $quality")
            return parts.joinToString(" · ")
        }
    }
}

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private var player: ExoPlayer? = null
    private var guarded: Player? = null
    private val stereo = StereoProcessor()
    private val punch = SpatialPunchProcessor()
    private val hpEq = HeadphoneEqProcessor()
    private val peq = ParametricEqProcessor()
    private val dvc = DvcProcessor()
    private val crossfeed = CrossfeedProcessor()
    private var sourceInfo = ""

    // ReplayGain: теги читаются в фоне, результат применяется на главном потоке. rgToken отсекает устаревшие ответы.
    private var rgExec: ExecutorService? = null
    private val rgCache = ConcurrentHashMap<String, FloatArray>()

    @Volatile
    private var rgToken = 0
    // Создаётся после onCreate: для режима «Системные» нужен Context (AudioManager).
    private var dvcInfo: DeviceInfo? = null

    private fun buildDvcInfo(): DeviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
        .setMinVolume(0)
        .setMaxVolume(HiRes.effectiveMaxSteps(this))
        .build()

    private fun currentDvcInfo(): DeviceInfo = dvcInfo ?: buildDvcInfo().also { dvcInfo = it }

    /** Число делений системного ползунка сессии при активном DVC. */
    private fun uiMax(): Int = HiRes.effectiveMaxSteps(this)

    /** Деление ползунка -> внутренний шаг DVC 0..100. Для шага вверх/вниз гарантирует сдвиг даже при maxUi > 100. */
    private fun setUiStep(ui: Int) {
        HiRes.applyDvcStep(HiRes.uiToDvcStep(ui, uiMax()))
    }

    private fun moveUiStep(delta: Int) {
        val m = uiMax()
        val cur = HiRes.dvcToUiStep(HiRes.dvcStep, m)
        var next = HiRes.uiToDvcStep((cur + delta).coerceIn(0, m), m)
        if (next == HiRes.dvcStep) next = (HiRes.dvcStep + delta).coerceIn(0, DvcProcessor.MAX_STEP)
        HiRes.applyDvcStep(next)
    }

    private var dvcDispatch: (() -> Unit)? = null
    private var dvcLiveApplied = false

    // true после onTaskRemoved: до следующей паузы системную громкость не поднимаем.
    private var sysVolSuspended = false

    // Собственный аудиофокус («Не прерываться при потере фокуса», «Без понижения громкости»). Создаётся в onCreate.
    private var focusCtl: AudioFocusController? = null

    private val focusPlayListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            focusCtl?.onPlayWhenReadyChanged(playWhenReady)
        }
    }

    /** Режим фокуса сменился в настройках: ExoPlayer либо ведёт фокус сам, либо отдаёт его контроллеру. */
    @OptIn(UnstableApi::class)
    private fun applyFocusMode() {
        val p = player ?: return
        val custom = AudioFocusSettings.customFocus
        p.setAudioAttributes(buildAudioAttributes(spatialNeverFor(hrMode)), !custom)
        focusCtl?.setEnabled(custom)
    }

    // Удалённый ползунок DVC включается только пока ENmusic реально играет, при паузе, потере фокуса и остановке сессия возвращается к системной громкости.
    private val dvcPlayListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            // Реальная пауза, потеря фокуса, остановка: уровень возвращается. Смена трека / короткая буферизация не в счёт.
            if (!isPlaying && !isPlayingNow()) {
                sysVolSuspended = false
                DvcSystemVolume.restore(this@PlaybackService)
            }
            syncDvcSession()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_IDLE || playbackState == Player.STATE_ENDED) {
                DvcSystemVolume.restore(this@PlaybackService)
            }
            syncDvcSession()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady) DvcSystemVolume.restore(this@PlaybackService)
            syncDvcSession()
        }
    }

    // Нативный ресемплер (Oboe) для апсемплинга до 192/384 кГц. Один экземпляр на всю жизнь сервиса:
    // HiResEngine сам ставит ему целевую частоту. Если нативная часть не загрузилась, Hi-Res работает без ресемплера.
    private val resampler: NativeResamplerProcessor? = try {
        NativeResamplerProcessor()
    } catch (t: Throwable) {
        Log.w(TAG, "Ресемплер недоступен", t)
        null
    }

    private var punchRoute: SpatialPunchRoute? = null
    private var fx: FxEngine? = null
    private var hrSink: HiResAudioSink? = null
    private var chainSink: FloatChainAudioSink? = null
    private var directSink: Direct32AudioSink? = null
    private var aaSink: AAudioSink? = null
    private var hrEngine: HiResEngine? = null
    private var hrMode = false

    // Bit-Perfect (perfect) текущего выхода на момент сборки плеера: от него зависит float-выход sink.
    private var builtPerfect = false
    private var perfectRebuildQueued = false

    // Последнее применённое значение bypass (null до первой привязки) и признак сбоя цепочки.
    private var chainApplied: Boolean? = null
    private var chainFault = false

    private val handler = Handler(Looper.getMainLooper())
    private val shuffleCmd = SessionCommand(ACTION_SHUFFLE, Bundle.EMPTY)
    private val closeCmd = SessionCommand(ACTION_CLOSE, Bundle.EMPTY)

    // Следит за perfect и за выходом (USB ЦАП, Bluetooth): при смене включает или выключает цепочку.
    private val chainWatch = object : Runnable {
        override fun run() {
            if (!hrMode) return
            syncChain()
            handler.postDelayed(this, WATCH_MS)
        }
    }

    // Сколько раз подряд не открылся поток онлайн-трека (обнуляется при переходе к треку).
    private val onlineTries = ConcurrentHashMap<String, Int>()

    // Потоки онлайн-треков, которые нашёл OnlineStreams (id трека -> Resolved). Нужны, чтобы передать качество в HiResEngine.
    private val resolvedStreams = ConcurrentHashMap<String, OnlineStreams.Resolved>()

    private fun layout(player: Player): ImmutableList<CommandButton> {
        val shuffle = CommandButton.Builder()
            .setDisplayName("Перемешать")
            .setIconResId(if (player.shuffleModeEnabled) R.drawable.ic_notif_shuffle_on else R.drawable.ic_notif_shuffle_off)
            .setSessionCommand(shuffleCmd)
            .build()
        val close = CommandButton.Builder()
            .setDisplayName("Закрыть")
            .setIconResId(R.drawable.ic_notif_close)
            .setSessionCommand(closeCmd)
            .build()
        return ImmutableList.of(shuffle, close)
    }

    private inner class Callback : MediaSession.Callback {
        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(shuffleCmd)
                .add(closeCmd)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .setCustomLayout(layout(session.player))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            val p = session.player
            when (customCommand.customAction) {
                ACTION_SHUFFLE -> p.shuffleModeEnabled = !p.shuffleModeEnabled
                ACTION_CLOSE -> {
                    p.pause()
                    p.stop()
                }
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    /**
     * Ссылки enmusic-online://t?id=..&a=..&t=..&d=..&pv=.. превращаются в настоящий адрес аудиопотока.
     * Играет только полный трек, который ищет OnlineStreams; 30-секундный фрагмент (pv) больше не используется.
     * Вызывается в потоке загрузки ExoPlayer, блокировать можно.
     */
    @OptIn(UnstableApi::class)
    private val onlineResolver = object : ResolvingDataSource.Resolver {
        @Throws(IOException::class)
        override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
            val u = dataSpec.uri
            if (u.scheme != OnlineApi.SCHEME) return dataSpec
            val id = u.getQueryParameter("id").orEmpty()
            try {
                val r = OnlineStreams.resolve(
                    id,
                    u.getQueryParameter("a").orEmpty(),
                    u.getQueryParameter("t").orEmpty(),
                    u.getQueryParameter("d")?.toIntOrNull() ?: 0
                )
                // формат потока запоминается: по нему «Скачать» копирует трек из кэша с правильным расширением
                AudioCache.noteExt(this@PlaybackService, id, OnlineStreams.quality, r.ext)
                if (resolvedStreams.size > 64) resolvedStreams.clear()
                resolvedStreams[id] = r
                handler.post { publishSourceInfo() }
                return dataSpec.withUri(Uri.parse(r.url))
            } catch (e: Exception) {
                throw IOException("Нет аудиопотока", e)
            }
        }
    }

    /** Полный поток не найден: сообщаем приложению (оно покажет подсказку). */
    private fun markMissing(id: String) {
        OnlineStreams.fallbackId = id
        OnlineStreams.fallbackTick++
    }

    /** Пока играет текущий трек, заранее находим ссылки двух следующих онлайн-треков очереди (с учётом shuffle и повтора). */
    private fun prefetchNext(p: Player) {
        val tl = p.currentTimeline
        if (tl.isEmpty) return
        val cur = p.currentMediaItemIndex
        var i = p.nextMediaItemIndex
        val q = OnlineStreams.quality
        for (k in 0 until PREFETCH_AHEAD) {
            if (i == C.INDEX_UNSET || i < 0 || i >= p.mediaItemCount || i == cur) return
            val u = p.getMediaItemAt(i).localConfiguration?.uri
            if (u != null && u.scheme == OnlineApi.SCHEME) {
                val id = u.getQueryParameter("id").orEmpty()
                OnlineStreams.prefetch(
                    id,
                    u.getQueryParameter("a").orEmpty(),
                    u.getQueryParameter("t").orEmpty(),
                    u.getQueryParameter("d")?.toIntOrNull() ?: 0
                ) { AudioCache.fullExt(this@PlaybackService, id, q) != null }
            }
            i = tl.getNextWindowIndex(i, p.repeatMode, p.shuffleModeEnabled)
        }
    }

    @OptIn(UnstableApi::class)
    private fun mediaSourceFactory(): DefaultMediaSourceFactory {
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(NpDownloader.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(12_000)
        val upstream = DefaultDataSource.Factory(this, http)
        val resolving = ResolvingDataSource.Factory(upstream, onlineResolver)
        // онлайн-треки идут через общий SimpleCache (до 1.5 ГБ), локальные и скачанные файлы напрямую, мимо кэша
        return DefaultMediaSourceFactory(this).setDataSourceFactory(AudioCache.dataSourceFactory(this, resolving, upstream))
    }

    /**
     * Обычный режим: sink с обработчиками (эквалайзер, баланс, пространственный звук), 24/32-битные файлы режутся до 16 бит.
     *
     * Hi-Res режим (полноценный Audio Engine): sink с float-выходом. Порядок слоёв (снаружи внутрь, то есть от декодера к железу):
     * FloatChainAudioSink → HiResAudioSink (усиление, лимитер, квантование, дизеринг) → Direct32AudioSink → AAudioSink
     * → RearmAudioSink → DefaultAudioSink.
     * Драйвер выбирает слой вывода: AAUDIO и USB_DIRECT включают AAudioSink (нативный поток), AUDIOTRACK и OPENSL_ES
     * оставляют AAudioSink прозрачным, и звук идёт через Direct32AudioSink (PCM 32 бит) или DefaultAudioSink (AudioTrack).
     * Если AAudio не открылся, AAudioSink сам передаёт формат ниже по цепочке.
     * Пока perfect выключен, FloatChainAudioSink прогоняет звук в Float 32 через баланс, эквалайзер наушников
     * и нативный ресемплер (апсемплинг до 192/384 кГц). Ресемплер стоит последним: фильтры считаются
     * на частоте файла, а не на 192/384 кГц. Когда perfect включён, цепочка обходится полностью:
     * звук идёт во внутренний sink без обработки.
     */
    @OptIn(UnstableApi::class)
    private fun buildPlayer(hr: Boolean): ExoPlayer {
        spatialNever = spatialNeverFor(hr)
        // Bit-Perfect: sink не должен переводить целочисленный PCM в Float 32, иначе формат не совпадёт с режимом ЦАПа.
        val perfect = hr && HiRes.profile(HiRes.route).perfect
        builtPerfect = perfect
        hrSink = null
        chainSink = null
        directSink = null
        aaSink = null
        val renderers = object : DefaultRenderersFactory(this) {
            // MediaCodec-аудиорендерер с контролем PCM-кодировки декодера (16-бит lossless): см. PcmSafeAudioRenderer.
            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: Handler,
                eventListener: AudioRendererEventListener,
                out: ArrayList<Renderer>
            ) {
                super.buildAudioRenderers(
                    context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback,
                    audioSink, eventHandler, eventListener, out
                )
                val i = out.indexOfFirst { it is MediaCodecAudioRenderer }
                if (i >= 0) {
                    out[i] = PcmSafeAudioRenderer(
                        context, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink
                    )
                }
            }

            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink? {
                val b = DefaultAudioSink.Builder(context)
                    // Media3 1.5.0 без float-выхода переводит 24/32 бит в PCM 16, поэтому в Hi-Res он включён всегда.
                    // На 16-битные потоки флаг не влияет.
                    .setEnableFloatOutput(hr || enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                if (!hr) b.setAudioProcessors(arrayOf<AudioProcessor>(stereo, hpEq, punch))
                val rearm: AudioSink = RearmAudioSink(b.build())
                if (!hr) return rearm
                // AAudioSink: нативный вывод через AAudio. Слой есть всегда, включается драйвером (applyDriver).
                // Если AAudio не открылся или формат не подходит, формат уходит ниже в rearm.
                val aa = AAudioSink(rearm).also { aaSink = it }
                // Direct32AudioSink: при depth = 32 бит открывает AudioTrack в PCM_32BIT, иначе пропускает всё в AAudioSink.
                val direct32 = Direct32AudioSink(aa).also { directSink = it }
                // HiResAudioSink внутри цепочки: усиление, лимитер и квантование идут ПОСЛЕ эквалайзера, ресемплера и DVC (DVC стоит в конце DSP-цепочки и громкость не сдвигает порог лимитера).
                val hrs = HiResAudioSink(direct32).also { hrSink = it }
                val chain = FloatChainAudioSink(hrs, listOfNotNull<AudioProcessor>(stereo, hpEq, peq, crossfeed, punch, resampler, dvc))
                    .also { chainSink = it }
                chain.precision = precisionChoice
                chain.onChainState = { _, prec -> activePrecision = prec }
                hrs.sourceRate = { chain.sourceRate }
                applyDriver()
                return chain
            }
        }
        // Малый порог старта: песня начинает играть после первых 0.5 с, остальное догружается в фоне.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 50_000, 500, 1_000)
            .build()
        val p = ExoPlayer.Builder(this, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(mediaSourceFactory())
            .setAudioAttributes(buildAudioAttributes(spatialNeverFor(hr)), !AudioFocusSettings.customFocus)
            .setHandleAudioBecomingNoisy(true)
            .build()
        p.addListener(object : Player.Listener {
            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                val g = guarded ?: return
                session?.setCustomLayout(layout(g))
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                mediaItem?.mediaId?.let { onlineTries.remove(it) }
                prefetchNext(p)
                // Смена трека: сразу сверяем цепочку с perfect и текущим выходом.
                if (hrMode) {
                    syncChain()
                    loadReplayGain(mediaItem)
                    publishSourceInfo()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) prefetchNext(p)
            }

            override fun onTracksChanged(tracks: Tracks) {
                sourceInfo = sourceInfoOf(tracks)
                publishSourceInfo()
            }

            override fun onPlayerError(error: PlaybackException) {
                // Онлайн-трек: ссылка могла устареть или поток не открылся. Дважды ищем заново, затем пропускаем трек.
                val cur = p.currentMediaItem
                if (cur != null && cur.localConfiguration?.uri?.scheme == OnlineApi.SCHEME && error.errorCode / 1000 == 2) {
                    val id = cur.mediaId
                    val n = onlineTries[id] ?: 0
                    if (n < 2) {
                        onlineTries[id] = n + 1
                        OnlineStreams.invalidate(id)
                        resolvedStreams.remove(id)
                        p.prepare()
                        return
                    }
                    onlineTries.remove(id)
                    markMissing(id)
                    if (p.hasNextMediaItem()) {
                        p.seekToNextMediaItem()
                        p.prepare()
                        p.play()
                    }
                    return
                }
                val st = AudioFx.state
                if (st.sp != 0f || st.vo != 0f) {
                    AudioFx.update { it.copy(sp = 0f, vo = 0f) }
                    p.prepare()
                } else if (hrMode && error.errorCode / 1000 == 5 && chainSink?.bypass == false) {
                    // Ошибка вывода при включённой цепочке: уходим на чистый тракт, дальше разбирается Hi-Res движок.
                    chainFault = true
                    updateChain()
                    p.prepare()
                } else if (hrMode && hrEngine?.recover() == true) {
                    p.prepare()
                }
            }
        })
        return p
    }

    private fun guard(player: ExoPlayer): Player {
        val listeners = CopyOnWriteArraySet<Player.Listener>()
        val g = object : ForwardingPlayer(player) {
            override fun play() {
                if (playbackState == Player.STATE_IDLE && mediaItemCount > 0) prepare()
                super.play()
            }

            override fun setPlayWhenReady(playWhenReady: Boolean) {
                if (playWhenReady && playbackState == Player.STATE_IDLE && mediaItemCount > 0) prepare()
                super.setPlayWhenReady(playWhenReady)
            }

            override fun addListener(listener: Player.Listener) {
                listeners.add(listener)
                super.addListener(listener)
            }

            override fun removeListener(listener: Player.Listener) {
                listeners.remove(listener)
                super.removeListener(listener)
            }

            // DVC: системный ползунок становится удалённым (0..30), громкость ведёт приложение.
            override fun getDeviceInfo(): DeviceInfo =
                if (dvcLive()) currentDvcInfo() else super.getDeviceInfo()

            override fun getDeviceVolume(): Int =
                if (dvcLive()) HiRes.dvcToUiStep(HiRes.dvcStep, uiMax()) else super.getDeviceVolume()

            override fun isDeviceMuted(): Boolean =
                if (dvcLive()) HiRes.dvcMuted else super.isDeviceMuted()

            override fun getAvailableCommands(): Player.Commands {
                val base = super.getAvailableCommands()
                if (!dvcLive()) return base
                return base.buildUpon()
                    .addAll(
                        Player.COMMAND_GET_DEVICE_VOLUME,
                        Player.COMMAND_SET_DEVICE_VOLUME,
                        Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                        Player.COMMAND_ADJUST_DEVICE_VOLUME,
                        Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS
                    )
                    .build()
            }

            override fun isCommandAvailable(command: Int): Boolean = getAvailableCommands().contains(command)

            @Suppress("OVERRIDE_DEPRECATION")
            override fun setDeviceVolume(volume: Int) {
                if (dvcLive()) setUiStep(volume) else super.setDeviceVolume(volume)
            }

            override fun setDeviceVolume(volume: Int, flags: Int) {
                if (dvcLive()) setUiStep(volume) else super.setDeviceVolume(volume, flags)
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun increaseDeviceVolume() {
                if (dvcLive()) moveUiStep(1) else super.increaseDeviceVolume()
            }

            override fun increaseDeviceVolume(flags: Int) {
                if (dvcLive()) moveUiStep(1) else super.increaseDeviceVolume(flags)
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun decreaseDeviceVolume() {
                if (dvcLive()) moveUiStep(-1) else super.decreaseDeviceVolume()
            }

            override fun decreaseDeviceVolume(flags: Int) {
                if (dvcLive()) moveUiStep(-1) else super.decreaseDeviceVolume(flags)
            }

            @Suppress("OVERRIDE_DEPRECATION")
            override fun setDeviceMuted(muted: Boolean) {
                if (dvcLive()) HiRes.applyDvcMuted(muted) else super.setDeviceMuted(muted)
            }

            override fun setDeviceMuted(muted: Boolean, flags: Int) {
                if (dvcLive()) HiRes.applyDvcMuted(muted) else super.setDeviceMuted(muted, flags)
            }
        }
        // Сообщает MediaSession, что шаг DVC поменялся (индикатор системной громкости).
        dvcDispatch = {
            val v = g.getDeviceVolume()
            val m = g.isDeviceMuted()
            listeners.forEach { it.onDeviceVolumeChanged(v, m) }
        }
        return g
    }

    /**
     * Параметры внутренней Float DSP-цепочки (баланс, моно, ширина, вокал, эквалайзер наушников) из состояния AudioFx.
     * Не зависит от FxEngine: тот освобождается при Direct32 и Bit-Perfect, а процессоры в цепочке продолжают работать.
     * Только присваивания @Volatile-полей и новая кривая (выделение памяти на главном потоке, не на аудио-потоке).
     */
    private fun applyInternalDsp(s: FxState) {
        stereo.balance = s.bal / 100f
        stereo.mono = s.mono
        stereo.vocal = s.vocal
        stereo.width = when (s.vol) {
            1 -> 1.7f
            2 -> 0.35f
            else -> 1f
        }
        if (s.hpLive && !HiRes.eqBypassed()) {
            hpEq.setCurve(HeadphoneEq.curveDb(HeadphoneEqProcessor.FREQS, s), if (HiRes.headroomOff()) 0.0 else HeadphoneEq.headroomDb(s))
        } else {
            hpEq.setCurve(null, 0.0)
        }
    }

    /**
     * Сверяет цепочку с состоянием Hi-Res: bypass включён, если у текущего выхода включён perfect (или цепочка дала сбой).
     * Пока bypass выключен, работает FxEngine: он задаёт параметры эквалайзера и баланса. При perfect он остановлен.
     * Возвращает true, если bypass поменялся и плееру нужен перезапуск, чтобы sink настроился заново.
     */
    private var eqKeyApplied = -1

    private fun updateChain(): Boolean {
        val c = chainSink ?: return false
        if (!hrMode) return false
        val prof = HiRes.profile(HiRes.route)
        // bypass: Bit-Perfect или сбой цепочки. «Без DVC» (prof.dvc == false) это отдельное условие.
        val bypass = prof.perfect || chainFault
        c.bypass = bypass
        // HiResAudioSink должен знать, что DVC в профиле включён, но цепочка в сбое и DvcProcessor не работает: тогда запас -6 дБ нужен.
        HiRes.dvcFault = chainFault
        // DvcProcessor читает enabled при настройке цепочки. При «Без DVC» или bypass он выключен и звук идёт мимо него:
        // без кривой, тонкомпенсации, lookahead и релизов. Смена требует перезапуска плеера (см. возврат ниже).
        val dvcOn = !bypass && prof.dvc
        dvc.enabled = dvcOn
        val p = player
        if (p != null) {
            // В hrMode всё делает внутренняя цепочка ENmusic: системный FxEngine не запускается ни при perfect, ни при DVC,
            // ни при выключении DVC, иначе переключение в «Без DVC» даёт скачок громкости от системных эффектов.
            val blockFx = hrMode || bypass || directSink?.requestDirect == true || dvcOn
            if (!blockFx && fx == null) {
                fx = FxEngine(p, stereo, hpEq).also { it.start() }
            } else if (blockFx && fx != null) {
                fx?.release()
                fx = null
                // FxEngine.release() гасит кривую эквалайзера наушников: возвращаем текущее состояние во внутреннюю цепочку.
                applyInternalDsp(AudioFx.state)
            }
        }
        // «Без экв./тона» и «Без запаса Headroom» меняются на лету: пересчитываем эквалайзер и тон под профиль выхода.
        val ek = (if (HiRes.eqBypassed()) 1 else 0) + (if (HiRes.headroomOff()) 2 else 0)
        if (ek != eqKeyApplied) {
            eqKeyApplied = ek
            applyInternalDsp(AudioFx.state)
            fx?.reapply()
        }
        val prev = chainApplied
        chainApplied = bypass
        // «Без DVC» плеер не перезапускает: уровень делает applyDvcLevel() сразу, а dvc.enabled подхватится при ближайшей
        // настройке цепочки (следующий трек, смена формата или любой другой перезапуск). Перезапуск только при смене bypass.
        return prev != null && prev != bypass
    }

    /** Формат выбранного аудио-трека файла, например «FLAC · 24 бит · 96 кГц» или «AAC · 256 кбит/с · 44,1 кГц». */
    private fun sourceInfoOf(tracks: Tracks): String {
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSelected(i)) continue
                val f = group.getTrackFormat(i)
                val mime = f.sampleMimeType.orEmpty()
                val codec = when (mime) {
                    MimeTypes.AUDIO_FLAC -> "FLAC"
                    MimeTypes.AUDIO_ALAC -> "ALAC"
                    MimeTypes.AUDIO_RAW -> "WAV/PCM"
                    MimeTypes.AUDIO_AAC -> "AAC"
                    MimeTypes.AUDIO_MPEG -> "MP3"
                    MimeTypes.AUDIO_OPUS -> "Opus"
                    MimeTypes.AUDIO_VORBIS -> "Vorbis"
                    else -> mime.substringAfter('/').uppercase().ifBlank { "—" }
                }
                val lossless = mime == MimeTypes.AUDIO_FLAC || mime == MimeTypes.AUDIO_ALAC || mime == MimeTypes.AUDIO_RAW
                val parts = ArrayList<String>(3)
                parts.add(codec)
                val depth = when (f.pcmEncoding) {
                    C.ENCODING_PCM_8BIT -> "8 бит"
                    C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> encLabel(f.pcmEncoding)
                    else -> ""
                }
                if (depth.isNotEmpty()) {
                    parts.add(depth)
                } else if (!lossless) {
                    val br = if (f.bitrate > 0) f.bitrate else f.averageBitrate
                    if (br > 0) parts.add("${br / 1000} кбит/с")
                }
                if (f.sampleRate > 0) parts.add(hzLabel(f.sampleRate))
                return parts.joinToString(" · ")
            }
        }
        return ""
    }

    /** Читает ReplayGain-теги трека в фоне и передаёт их движку. Главный поток не блокируется. */
    private fun loadReplayGain(item: MediaItem?) {
        val token = ++rgToken
        val uri = item?.localConfiguration?.uri
        if (uri == null || uri.scheme == OnlineApi.SCHEME) {
            hrEngine?.setTrackReplayGain(Float.NaN, Float.NaN, Float.NaN, Float.NaN)
            return
        }
        val key = uri.toString()
        rgCache[key]?.let {
            hrEngine?.setTrackReplayGain(it[0], it[1], it[2], it[3])
            return
        }
        val ex = rgExec ?: Executors.newSingleThreadExecutor().also { rgExec = it }
        try {
            ex.execute {
                val v = try {
                    val m = MetaReader.read(this, uri)
                    floatArrayOf(m.rgTrackGain, m.rgTrackPeak, m.rgAlbumGain, m.rgAlbumPeak)
                } catch (t: Throwable) {
                    floatArrayOf(Float.NaN, Float.NaN, Float.NaN, Float.NaN)
                }
                if (rgCache.size > 512) rgCache.clear()
                rgCache[key] = v
                handler.post {
                    // Трек уже сменился: этот ответ устарел.
                    if (token == rgToken) hrEngine?.setTrackReplayGain(v[0], v[1], v[2], v[3])
                }
            }
        } catch (t: Throwable) {
            // Executor закрыт вместе с сервисом.
        }
    }

    private fun syncChain() {
        // Float-выход sink задаётся при сборке плеера: смена perfect (или выхода) требует новой сборки.
        if (hrMode && !perfectRebuildQueued && builtPerfect != HiRes.profile(HiRes.route).perfect) {
            perfectRebuildQueued = true
            handler.post {
                perfectRebuildQueued = false
                if (hrMode && builtPerfect != HiRes.profile(HiRes.route).perfect) rebuild(true, force = true)
            }
            return
        }
        // Драйвер вывода и цепочка меняются независимо: плеер перезапускается один раз, если изменилось хоть что-то.
        val driverFlip = applyDriver()
        val chainFlip = updateChain()
        if (chainFlip || driverFlip) player?.let { restartPlayer(it) }
        applyDvcLevel()
        syncDvcSession()
    }

    /**
     * Включает слой AAudioSink по выбранному драйверу. AAUDIO: общий поток (не занимает выход эксклюзивно).
     * USB_DIRECT: эксклюзивный поток, только пока звук идёт на USB ЦАП. AUDIOTRACK и OPENSL_ES: слой прозрачный.
     * Без нативной библиотеки AAudio слой остаётся выключенным. Возвращает true, если настройка изменилась
     * и плееру нужен перезапуск, чтобы sink настроился заново.
     */
    private fun applyDriver(): Boolean {
        val aa = aaSink ?: return false
        val want = when (driverChoice) {
            OutputDriver.AAUDIO -> true
            OutputDriver.USB_DIRECT -> HiRes.route == HrOut.USB
            else -> false
        } && NativeAAudioBridge.available
        val exclusive = driverChoice == OutputDriver.USB_DIRECT
        val changed = aa.enabled != want || aa.exclusiveRequested != exclusive
        aa.enabled = want
        aa.exclusiveRequested = exclusive
        directSink?.nativeDriverSelected = want
        activeDriver = if (want) driverChoice else OutputDriver.AUDIOTRACK
        if (changed) Log.i(TAG, "Драйвер: выбран=$driverChoice активен=$activeDriver exclusive=$exclusive")
        return changed
    }

    /**
     * Описание источника для движка: формат файла плюс сервис и качество онлайн-потока (OnlineStreams.Resolved).
     * Вызывается на главном потоке при смене трека, формата и когда OnlineStreams нашёл поток.
     */
    private fun publishSourceInfo() {
        val sink = chainSink ?: return
        sink.pushOnline(sourceInfo, currentOnline())
    }

    private fun currentOnline(): OnlineStreams.Resolved? {
        val u = player?.currentMediaItem?.localConfiguration?.uri ?: return null
        if (u.scheme != OnlineApi.SCHEME) return null
        return resolvedStreams[u.getQueryParameter("id").orEmpty()]
    }

    /** Драйвер или точность выбраны в настройках: действует сразу, плеер перезапускается с сохранением позиции. */
    private fun onEngineChoiceChanged() {
        // Hi-Res выключен: выбор запомнен и применится при следующем включении.
        if (!hrMode) return
        chainSink?.precision = precisionChoice
        applyDriver()
        player?.let { restartPlayer(it) }
    }

    /** Сброс состояния Hi-Res движка при его включении и выключении: новый engine стартует с чистого листа. */
    private fun resetEngineState(on: Boolean) {
        builtPerfect = false
        perfectRebuildQueued = false
        chainFault = false
        eqKeyApplied = -1
        activeDriver = OutputDriver.AUDIOTRACK
        activePrecision = DspPrecision.FLOAT32
        engineOn = on
    }

    /**
     * Кнопки громкости ведут шаг DVC (удалённый ползунок сессии) только пока ENmusic реально играет и у него есть аудиофокус:
     * Hi-Res включён, Bit-Perfect выключен, цепочка не отключена из-за сбоя и player.isPlaying == true.
     * При паузе, остановке, потере фокуса (LOSS и LOSS_TRANSIENT) и закрытии сессия возвращает системную громкость.
     * На Bluetooth удалённый ползунок не используется никогда (кнопки громкости ведут системный ползунок наушников).
     */
    /** Играет сейчас (аудиофокус у нас). Короткая буферизация при смене трека не считается паузой, чтобы сессия не дёргалась. */
    private fun isPlayingNow(): Boolean {
        val p = player ?: return false
        return p.isPlaying || (p.playWhenReady && p.playbackState == Player.STATE_BUFFERING)
    }

    /**
     * На Bluetooth удалённый ползунок не включается: иначе в системной панели появляются два ползунка (Bluetooth и Remote),
     * а кнопки громкости двигают Remote, и громкость самих наушников не меняется.
     */
    private fun dvcLive(): Boolean =
        hrMode && !chainFault && HiRes.route != HrOut.BT && isPlayingNow()

    /** На Speaker / AUX / USB / BT громкость ведёт STREAM_MUSIC, поэтому DVC прозрачен. На прочих выходах работают шаги DVC. */
    private fun applyDvcLevel() {
        // «Без DVC»: шаг прозрачный (максимум), без заглушки и без подстройки: сигнал идёт без затухания DVC.
        if (!HiRes.profile(HiRes.route).dvc) {
            dvc.step = DvcProcessor.MAX_STEP
            dvc.muted = false
            dvc.trimDb = 0.0
            return
        }
        val bt = HiRes.route == HrOut.BT
        dvc.step = if (bt || DvcSystemVolume.allowed(HiRes.route)) DvcProcessor.MAX_STEP else HiRes.dvcStep
        dvc.muted = if (bt) false else HiRes.dvcMuted
        dvc.trimDb = if (DvcSystemVolume.allowed(HiRes.route)) DvcSystemVolume.trimDb else 0.0
    }

    /**
     * Системный STREAM_MUSIC поднимается только на Speaker / AUX / USB, пока Direct Sound включён, ENmusic играет
     * (player.isPlaying, то есть аудиофокус у нас) и сессия не закрывается. Во всех остальных случаях уровень сразу возвращается.
     * Никаких циклов повторного подъёма: подъём делается один раз за проигрывание.
     */
    private fun syncSysVolume() {
        val p = player
        val hold = !sysVolSuspended && p != null && isPlayingNow() && hrMode && !chainFault &&
            DvcSystemVolume.allowed(HiRes.route)
        // Буферизация / переход между треками: ничего не трогаем, уровень остаётся на опоре без рывка.
        if (hold) { if (p!!.isPlaying) DvcSystemVolume.boost(this, HiRes.route) } else DvcSystemVolume.restore(this)
    }

    /** Меняет тип устройства сессии (локальный или удалённый ползунок): сессия получает новый ForwardingPlayer. */
    private fun syncDvcSession() {
        syncSysVolume()
        if (dvcLive() == dvcLiveApplied) return
        handler.post {
            val live = dvcLive()
            if (live == dvcLiveApplied) return@post
            dvcLiveApplied = live
            val p = player ?: return@post
            val s = session ?: return@post
            val g = guard(p)
            guarded = g
            s.setPlayer(g)
            s.setCustomLayout(layout(g))
        }
    }

    /**
     * Сменились «Уровни громкости»: DeviceInfo пересобирается, сессия получает новый ForwardingPlayer,
     * системная панель сразу видит новый максимум. dvcStep не трогаем, поэтому звук не прыгает.
     */
    private fun rebuildVolumeLevels() {
        dvcInfo = buildDvcInfo()
        if (!dvcLiveApplied) return
        val p = player ?: return
        val s = session ?: return
        val g = guard(p)
        guarded = g
        s.setPlayer(g)
        s.setCustomLayout(layout(g))
        dvcDispatch?.invoke()
    }

    /** Шаг 📺, с которым 🎵 уже согласован. -1: пока неизвестно. */
    private var lastSyncedDvcStep = -1

    private fun onDvcChanged(fromSysSync: Boolean = false) {
        applyDvcLevel()
        val step = HiRes.dvcStep
        if (fromSysSync) {
            // Положение пришло от 🎵: запоминаем шаг, обратной записи в STREAM_MUSIC нет.
            lastSyncedDvcStep = step
        } else {
            // 🎵 пишется только если 📺 реально сдвинули. Тумблеры «Без DVC», Bit-Perfect, «Без экв. и тона» и
            // «Без запаса Headroom» шаг не меняют, поэтому системная громкость остаётся на месте (без скачка со старого шага).
            val moved = lastSyncedDvcStep >= 0 && step != lastSyncedDvcStep
            lastSyncedDvcStep = step
            if (moved && hrMode && !chainFault && DvcSystemVolume.allowed(HiRes.route)) {
                DvcSystemVolume.syncFromDvc(this, HiRes.route, step, DvcProcessor.MAX_STEP)
                applyDvcLevel()
            }
        }
        syncChain()
        dvcDispatch?.invoke()
    }

    private val RESTART_DEBOUNCE_MS = 180L
    private val FADE_OUT_MS = 40L
    private val FADE_IN_MS = 55L

    /** Отложенная остановка и повторная подготовка: позиция и очередь сохраняются, формат sink применяется заново. */
    private fun restartPlayer(p: ExoPlayer) {
        if (p.mediaItemCount == 0 || p.playbackState == Player.STATE_IDLE) return
        // Debounce 180 мс: серия быстрых кликов по кГц / бит / SoX даёт один перезапуск, а не 3-4 подряд.
        handler.removeCallbacks(pendingRestart)
        handler.postDelayed(pendingRestart, RESTART_DEBOUNCE_MS)
    }

    private val pendingRestart = Runnable { player?.let { runRestart(it) } }

    /** Громкость плеера до начала fade: к ней возвращаемся после fade-in (обычно 1f, при приглушении фокуса меньше). */
    private var fadeBaseVolume = -1f

    /** Номер текущего fade: новый запуск отменяет шаги старого, поэтому громкость не застревает на полпути. */
    private var fadeToken = 0

    /** Линейная смена p.volume за ms миллисекунд шагами по 10 мс. done() вызывается только если fade не отменён. */
    private fun rampVolume(p: ExoPlayer, from: Float, to: Float, ms: Long, done: () -> Unit) {
        val token = ++fadeToken
        val n = (ms / 10L).toInt().coerceAtLeast(1)
        var i = 0
        val step = object : Runnable {
            override fun run() {
                if (token != fadeToken || p !== player) return
                i++
                p.volume = from + (to - from) * i / n
                if (i < n) handler.postDelayed(this, 10L) else done()
            }
        }
        handler.postDelayed(step, 10L)
    }

    private fun runRestart(p: ExoPlayer) {
        if (p !== player) return
        if (p.mediaItemCount == 0 || p.playbackState == Player.STATE_IDLE) {
            fadeToken++
            if (fadeBaseVolume > 0f) p.volume = fadeBaseVolume
            fadeBaseVolume = -1f
            return
        }
        if (fadeBaseVolume <= 0.01f) fadeBaseVolume = p.volume.let { if (it <= 0.01f) 1f else it }
        val base = fadeBaseVolume
        val playing = p.playWhenReady && p.isPlaying
        fun doRestart() {
            try {
                // Очередь и позиция сохраняются: смена кГц / бит не должна возвращать трек на 0:00.
                val idx = p.currentMediaItemIndex
                val pos = p.currentPosition.coerceAtLeast(0L)
                val play = p.playWhenReady
                p.stop()
                p.prepare()
                if (idx >= 0 && idx < p.mediaItemCount) p.seekTo(idx, pos)
                p.playWhenReady = play
            } catch (t: Throwable) {
                p.volume = base
                fadeBaseVolume = -1f
                throw t
            }
        }
        if (!playing) {
            fadeToken++
            doRestart()
            p.volume = base
            fadeBaseVolume = -1f
            return
        }
        // Fade-out 40 мс -> перезапуск -> fade-in 55 мс: без резкого обрыва и щелчка.
        rampVolume(p, p.volume, 0f, FADE_OUT_MS) {
            doRestart()
            rampVolume(p, 0f, base, FADE_IN_MS) {
                p.volume = base
                fadeBaseVolume = -1f
            }
        }
    }

    @OptIn(UnstableApi::class)
    private fun bindEngines(p: ExoPlayer, hr: Boolean) {
        p.volume = 1f
        applyDvcLevel()
        p.removeListener(dvcPlayListener)
        p.addListener(dvcPlayListener)
        p.removeListener(focusPlayListener)
        p.addListener(focusPlayListener)
        chainApplied = null
        if (!hr) {
            fx = FxEngine(p, stereo, hpEq).also { it.start() }
            hrEngine = null
            return
        }
        fx = null
        val sink = hrSink
        // Ресемплер передаётся движку: он сам ставит целевую частоту при смене трека, выхода и профиля.
        hrEngine = if (sink != null) HiResEngine(this, p, sink, resampler, directSink, crossfeed, peq, chainSink, aaSink).also {
            it.start()
            it.setSourceInfo(sourceInfo)
        } else null
        // Цепочка отдаёт движку описание источника вместе с качеством онлайн-потока.
        chainSink?.attachEngine(hrEngine)
        // Движок уже определил выход (HiRes.route), теперь выставляем bypass и при необходимости запускаем FxEngine.
        applyDriver()
        updateChain()
        publishSourceInfo()
        applyInternalDsp(AudioFx.state)
        handler.removeCallbacks(chainWatch)
        handler.postDelayed(chainWatch, WATCH_MS)
        // Трек уже играет: ReplayGain берём для него сразу.
        loadReplayGain(p.currentMediaItem)
    }

    private fun unbindEngines() {
        handler.removeCallbacks(chainWatch)
        fx?.release()
        fx = null
        chainSink?.attachEngine(null)
        hrEngine?.release()
        hrEngine = null
        dvc.enabled = false
        chainSink = null
        directSink = null
        aaSink = null
        hrSink = null
        chainApplied = null
    }

    /**
     * Запрещено ли системному Dolby Atmos / Spatializer обрабатывать звук приложения (Android 12L+).
     * Hi-Res: только при 32 бит PCM и выключенном Bit-Perfect (поток идёт напрямую в PCM 32 бит). На 16 / 24 бит, Float 32
     * и «Как в файле» Dolby разрешён (AUTO: система решает сама). Обычный режим: запрещён, пока тумблер «Dolby Atmos» выключен.
     */
    private fun spatialNeverFor(hr: Boolean): Boolean {
        if (hr) return true
        return !AudioFx.state.dolbyActive
    }

    @OptIn(UnstableApi::class)
    private fun buildAudioAttributes(never: Boolean): AudioAttributes =
        AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .apply {
                if (Build.VERSION.SDK_INT >= 32) {
                    setSpatializationBehavior(
                        if (never) C.SPATIALIZATION_BEHAVIOR_NEVER else C.SPATIALIZATION_BEHAVIOR_AUTO
                    )
                }
            }
            .build()

    // Последнее применённое значение «системная пространственная обработка запрещена».
    private var spatialNever = true

    /** Тумблер «Dolby Atmos», разрядность или Bit-Perfect изменились: атрибуты меняются у работающего плеера, AudioTrack пересоздаётся сам. */
    @OptIn(UnstableApi::class)
    private fun syncSpatialAttributes() {
        val p = player ?: return
        val never = spatialNeverFor(hrMode)
        if (never == spatialNever) return
        spatialNever = never
        p.setAudioAttributes(buildAudioAttributes(never), !AudioFocusSettings.customFocus)
    }

    // Следит за тумблером «Dolby Atmos»: AudioFx не сообщает об изменениях, сравнение двух флагов стоит дёшево.
    private val dolbyWatch = object : Runnable {
        override fun run() {
            syncSpatialAttributes()
            handler.postDelayed(this, DOLBY_WATCH_MS)
        }
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        instance = this
        loadEngineChoice()
        OnlineStreams.attach(this)
        AudioFx.init(this)
        HiRes.init(this)
        AudioFocusSettings.init(this)
        focusCtl = AudioFocusController(this) { player }
        DvcSystemVolume.restoreLeftovers(this, HiRes.route)
        DvcSystemVolume.startSync(this, { dvcLive() }) { mappedDvc, sysVol ->
            if (DvcSystemVolume.allowed(HiRes.route)) {
                HiRes.syncDvcFromSystem(mappedDvc, sysVol == 0)
                applyDvcLevel()
                dvcDispatch?.invoke()
            }
        }
        punchRoute = SpatialPunchRoute(this, punch).also { it.start() }
        val hr = AudioFx.state.hr
        hrMode = hr
        engineOn = hr
        HiResEngine.clearPreferred(this)
        val p = buildPlayer(hr)
        player = p
        val g = guard(p)
        guarded = g

        val open = Intent(this, MainActivity::class.java).apply {
            putExtra("open_np", true)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val s = MediaSession.Builder(this, g)
            .setSessionActivity(pi)
            .setCallback(Callback())
            .build()
        s.setCustomLayout(layout(g))
        session = s
        dvcLiveApplied = dvcLive()
        bindEngines(p, hr)
        syncDvcSession()
        HiRes.rebuild = { on -> handler.post { rebuild(on) } }
        lastSyncedDvcStep = HiRes.dvcStep
        HiRes.onDvc = { handler.post { onDvcChanged() } }
        HiRes.onVolumeLevelsChanged = { handler.post { rebuildVolumeLevels() } }
        AudioFocusSettings.onChanged = { handler.post { applyFocusMode() } }
        focusCtl?.setEnabled(AudioFocusSettings.customFocus)
        // Баланс, ширина и эквалайзер наушников обновляются при любом изменении AudioFx, в том числе при Direct32.
        AudioFx.attachDsp { st -> applyInternalDsp(st) }
        handler.postDelayed(dolbyWatch, DOLBY_WATCH_MS)
    }

    /**
     * Переключение Hi-Res движка (ON/OFF как полный Audio Engine): sink нельзя поменять у работающего плеера, поэтому
     * старый движок освобождается целиком (FxEngine, HiResEngine, слои sink, DVC, системная громкость), собирается новый плеер,
     * а очередь, позиция, повтор и перемешивание переносятся в него.
     * Движки привязываются до подготовки очереди: bypass и целевая частота ресемплера выставлены ещё до первой настройки sink.
     */
    private fun rebuild(on: Boolean, force: Boolean = false) {
        if (on == hrMode && !force) return
        val old = player ?: return
        val s = session ?: return
        val items = List(old.mediaItemCount) { old.getMediaItemAt(it) }
        val idx = old.currentMediaItemIndex
        val pos = old.currentPosition
        val play = old.playWhenReady
        val rep = old.repeatMode
        val shuf = old.shuffleModeEnabled

        DvcSystemVolume.restore(this)
        unbindEngines()
        HiResEngine.clearPreferred(this)
        hrMode = on
        resetEngineState(on)
        val np = buildPlayer(on)
        val ng = guard(np)
        player = np
        guarded = ng
        s.setPlayer(ng)
        dvcLiveApplied = dvcLive()
        old.release()
        bindEngines(np, on)
        syncDvcSession()
        if (items.isNotEmpty()) {
            np.setMediaItems(items, idx, pos)
            np.repeatMode = rep
            np.shuffleModeEnabled = shuf
            np.prepare()
            np.playWhenReady = play
        }
        s.setCustomLayout(layout(ng))
    }

    /** Читает выбранные драйвер и точность до сборки первого плеера. */
    private fun loadEngineChoice() {
        val sp = getSharedPreferences(ENGINE_PREFS, Context.MODE_PRIVATE)
        driverChoice = OutputDriver.entries.firstOrNull { it.name == sp.getString(KEY_DRIVER, null) }
            ?: OutputDriver.AUDIOTRACK
        precisionChoice = DspPrecision.entries.firstOrNull { it.name == sp.getString(KEY_PRECISION, null) }
            ?: DspPrecision.FLOAT32
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        val keep = session.player.mediaItemCount > 0
        super.onUpdateNotification(session, if (keep) true else startInForegroundRequired)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        sysVolSuspended = true
        DvcSystemVolume.restore(this)
        val p = session?.player
        if (p == null || p.mediaItemCount == 0 || p.playbackState == Player.STATE_IDLE) stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(pendingRestart)
        fadeToken++
        sysVolSuspended = true
        DvcSystemVolume.stopSync(this)
        DvcSystemVolume.restore(this)
        // фоновая докачка кэша не должна жить дольше сервиса
        AudioCache.cancelFill()
        HiRes.rebuild = null
        HiRes.onDvc = null
        HiRes.onVolumeLevelsChanged = null
        AudioFocusSettings.onChanged = null
        instance = null
        engineOn = false
        focusCtl?.release()
        focusCtl = null
        AudioFx.attachDsp(null)
        punchRoute?.stop()
        punchRoute = null
        handler.removeCallbacksAndMessages(null)
        rgToken++
        rgExec?.shutdownNow()
        rgExec = null
        unbindEngines()
        HiResEngine.clearPreferred(this)
        session?.run {
            player.release()
            release()
        }
        session = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_SHUFFLE = "com.enmusic.app.SHUFFLE"
        const val ACTION_CLOSE = "com.enmusic.app.CLOSE"
        private const val PREFETCH_AHEAD = 2
        private const val WATCH_MS = 500L
        private const val DOLBY_WATCH_MS = 300L
        private const val TAG = "PlaybackService"
        private const val ENGINE_PREFS = "enmusic_hr_engine"
        private const val KEY_DRIVER = "driver"
        private const val KEY_PRECISION = "precision"

        /** Выбранный драйвер вывода Hi-Res (хранится в SharedPreferences). */
        @Volatile
        var driverChoice: OutputDriver = OutputDriver.AUDIOTRACK
            private set

        /** Выбранная точность обработки Hi-Res (хранится в SharedPreferences). */
        @Volatile
        var precisionChoice: DspPrecision = DspPrecision.FLOAT32
            private set

        /** Драйвер, который реально работает: AUDIOTRACK, если выбранный недоступен (нет AAudio, не USB выход). */
        @Volatile
        var activeDriver: OutputDriver = OutputDriver.AUDIOTRACK
            private set

        /** Точность, с которой цепочка настроена на самом деле: FLOAT64 только при активной цепочке. */
        @Volatile
        var activePrecision: DspPrecision = DspPrecision.FLOAT32
            private set

        /** Hi-Res Audio Engine запущен (true) или плеер идёт обычным путём (false). */
        @Volatile
        var engineOn = false
            private set

        @Volatile
        private var instance: PlaybackService? = null

        /**
         * Выбор драйвера и точности для Hi-Res движка. Значения сохраняются; если сервис запущен и Hi-Res включён,
         * они применяются сразу (плеер перезапускается с сохранением позиции).
         */
        fun setEngine(ctx: Context, driver: OutputDriver, precision: DspPrecision) {
            if (driver == driverChoice && precision == precisionChoice) return
            driverChoice = driver
            precisionChoice = precision
            ctx.applicationContext.getSharedPreferences(ENGINE_PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY_DRIVER, driver.name)
                .putString(KEY_PRECISION, precision.name)
                .apply()
            instance?.let { svc -> svc.handler.post { svc.onEngineChoiceChanged() } }
        }
    }
}
