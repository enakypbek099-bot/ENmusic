package com.enmusic.app.player

import android.media.AudioAttributes as PlatformAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max

/**
 * Снимок реально открытого AudioTrack: значения прочитаны у самого трека, а не взяты из запроса.
 * audioFormat: константа android.media.AudioFormat.ENCODING_*. routedDevice: null, пока система не назначила выход.
 */
class TrackTelemetry(
    val sampleRate: Int,
    val audioFormat: Int,
    val bufferFrames: Int,
    val routedDevice: AudioDeviceInfo?,
    val underruns: Int
)

/**
 * AudioSink, который при requestDirect = true открывает AudioTrack сам: ENCODING_PCM_32BIT (int, Q.31),
 * на Android 12L+ с SPATIALIZATION_BEHAVIOR_NEVER (системный Spatializer / Dolby Atmos для потока запрещён).
 *
 * Принимает PCM 16 / 24 / 32 бит и Float, стерео или моно, и всегда пишет в трек 32-битные целые.
 * Если трек открыть не удалось (формат, выход, ошибка инициализации) или формат не подходит, поток целиком идёт
 * через запасной sink (fallback), звук не пропадает. Решение принимается в configure().
 *
 * Не поддерживается в прямом режиме: скорость воспроизведения не 1×, пропуск тишины, туннелирование, гapless-обрезка.
 * AudioTrack при этом всё равно идёт через системный AudioFlinger: приложение не может обойти микшер Android.
 *
 * Все вызовы приходят из потока плеера. requestDirect и onOpened ставятся из других потоков (@Volatile).
 */
@OptIn(UnstableApi::class)
class Direct32AudioSink(fallback: AudioSink) : ForwardingAudioSink(fallback) {

    /** true: пробовать открыть 32-битный AudioTrack. Читается в configure(). */
    @Volatile
    var requestDirect: Boolean = false

    /** true: выбран нативный драйвер (AAudio / USB Direct), прямой AudioTrack не должен перехватывать поток. */
    @Volatile
    var nativeDriverSelected: Boolean = false

    /** Буфер вывода, мс (BUFFER_MIN_MS..BUFFER_MAX_MS, как в настройках Hi-Res). Читается при открытии трека. */
    @Volatile
    var bufferMs: Int = 200

    /** Активный выход (Bluetooth / USB): трек привязывается к нему, чтобы 32 бит шли именно туда. */
    @Volatile
    var outputDevice: AudioDeviceInfo? = null

    /** Вызывается из configure(): (частота, true = открыт прямой 32-битный трек, false = играет запасной sink). */
    @Volatile
    var onOpened: ((Int, Boolean) -> Unit)? = null

    /** Система отклонила частоту открытия AudioTrack. Параметр: безопасная частота из лестницы (меньше запрошенной). */
    @Volatile
    var onRateRejected: ((Int) -> Unit)? = null

    private val rateOk = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    private var listener: AudioSink.Listener? = null
    private var attrs: AudioAttributes? = null
    private var sessionId = C.AUDIO_SESSION_ID_UNSET
    private var volume = 1f
    private var playing = false

    private var direct = false
    private var reportedDirect = false
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var track: AudioTrack? = null
    private var fmt: Format? = null
    private var openKey = ""
    private var inEnc = C.ENCODING_INVALID
    private var rate = 0
    private var ch = 2
    private var inFrame = 4
    private var outFrame = 8

    // Неполный кадр в конце входного буфера ждёт следующего буфера (24 бит = 3 байта на канал), иначе каналы сдвигаются.
    private val carry = ByteArray(16)
    private var carryN = 0

    // Один переиспользуемый прямой буфер (native order) для конверсии в Int32.
    private var pool: ByteBuffer? = null
    private var conv: ByteBuffer? = null

    private var written = 0L
    private var wraps = 0L
    private var lastHead = 0L
    private val ts = AudioTimestamp()
    private var startState = START_NOT_SET
    private var startUs = 0L
    private var handledEnd = false
    private var advancing = false

    // ---------------------------------------------------------------- настройка

    /** Сообщает AudioFx о смене режима. releaseTrack() не сообщает: трек может сразу открыться заново. */
    private fun reportDirect(active: Boolean) {
        if (reportedDirect == active) return
        reportedDirect = active
        main.post { AudioFx.setDirect32(active) }
    }

    override fun setListener(listener: AudioSink.Listener) {
        this.listener = listener
        super.setListener(listener)
    }

    override fun setAudioAttributes(audioAttributes: AudioAttributes) {
        val changed = attrs != audioAttributes
        attrs = audioAttributes
        super.setAudioAttributes(audioAttributes)
        // Как у DefaultAudioSink: новые атрибуты применяются к новому треку (откроется при следующем буфере).
        if (changed && direct && track != null) releaseTrack()
    }

    override fun setAudioSessionId(audioSessionId: Int) {
        val changed = sessionId != audioSessionId
        sessionId = audioSessionId
        super.setAudioSessionId(audioSessionId)
        if (changed && direct && track != null) releaseTrack()
    }

    override fun setVolume(volume: Float) {
        this.volume = volume
        try {
            track?.setVolume(volume)
        } catch (e: IllegalStateException) {
        }
        super.setVolume(volume)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        super.setPlaybackParameters(playbackParameters)
    }

    override fun getPlaybackParameters(): PlaybackParameters =
        if (direct) PlaybackParameters.DEFAULT else super.getPlaybackParameters()

    override fun getSkipSilenceEnabled(): Boolean = if (direct) false else super.getSkipSilenceEnabled()

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val enc = inputFormat.pcmEncoding
        val wantDirect = requestDirect && !nativeDriverSelected &&
            outputChannels == null &&
            MimeTypes.AUDIO_RAW == inputFormat.sampleMimeType &&
            frameWidth(enc) > 0 &&
            inputFormat.sampleRate in 1..MAX_DIRECT_RATE &&
            inputFormat.channelCount in 1..2
        if (wantDirect) {
            val key = "${inputFormat.sampleRate}/${inputFormat.channelCount}/$enc/$sessionId/${attrs?.usage}/${attrs?.contentType}/${outputDevice?.id ?: 0}/${bufferMs.coerceIn(BUFFER_MIN_MS, BUFFER_MAX_MS)}"
            if (direct && track != null && key == openKey) {
                // Тот же формат: трек остаётся, начинается новый поток.
                fmt = inputFormat
                reportDirect(true)
                onOpened?.invoke(inputFormat.sampleRate, true)
                return
            }
            releaseTrack()
            // Запасной sink освобождаем, чтобы не держать второй AudioTrack.
            super.reset()
            if (open(inputFormat)) {
                direct = true
                openKey = key
                reportDirect(true)
                onOpened?.invoke(inputFormat.sampleRate, true)
                return
            }
        }
        releaseTrack()
        direct = false
        fmt = null
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        if (playing) super.play()
        reportDirect(false)
        onOpened?.invoke(inputFormat.sampleRate, false)
    }

    /** Открывает 32-битный AudioTrack. false: не получилось, нужен запасной sink. */
    private fun open(f: Format): Boolean {
        val r = f.sampleRate
        val c = f.channelCount
        val mask = if (c == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val frame = c * 4
        var created: AudioTrack? = null
        try {
            val minBuf = AudioTrack.getMinBufferSize(r, mask, AudioFormat.ENCODING_PCM_32BIT)
            if (minBuf <= 0) {
                rejected(r, mask)
                return false
            }
            // Буфер из настроек (bufferMs), кратно кадру. Если система не дала такой буфер, пробуем поменьше.
            val targetBytes = (r.toLong() * frame * bufferMs.coerceIn(BUFFER_MIN_MS, BUFFER_MAX_MS) / 1000L).toInt()
            val big = max(minBuf * 2, targetBytes) / frame * frame
            val sizes = intArrayOf(big, max(minBuf * 2, frame) / frame * frame, max(minBuf, frame) / frame * frame)
            var t: AudioTrack? = null
            for (size in sizes.distinct()) {
                val b = AudioTrack.Builder()
                    .setAudioAttributes(platformAttrs())
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(r)
                            .setEncoding(AudioFormat.ENCODING_PCM_32BIT)
                            .setChannelMask(mask)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(size)
                if (sessionId != C.AUDIO_SESSION_ID_UNSET) b.setSessionId(sessionId)
                val cand = try {
                    b.build()
                } catch (e: Throwable) {
                    null
                }
                if (cand == null) continue
                created = cand
                if (cand.state == AudioTrack.STATE_INITIALIZED) {
                    t = cand
                    break
                }
                cand.release()
                created = null
            }
            val tr = t ?: run {
                rejected(r, mask)
                return false
            }
            if (Build.VERSION.SDK_INT >= 23) {
                val pd = outputDevice
                if (pd != null) tr.preferredDevice = pd
            }
            tr.setVolume(volume)
            track = tr
        } catch (e: Throwable) {
            try {
                created?.release()
            } catch (e2: Throwable) {
            }
            return false
        }
        fmt = f
        inEnc = f.pcmEncoding
        rate = r
        ch = c
        inFrame = c * frameWidth(inEnc)
        outFrame = frame
        resetCounters()
        return true
    }

    private fun pkey(r: Int, mask: Int, enc: Int) = "$r/$mask/$enc/${outputDevice?.id ?: 0}"

    /** Принимает ли система AudioTrack с такой частотой: getMinBufferSize и пробная сборка. Результат кэшируется. */
    private fun probeOk(r: Int, mask: Int, enc: Int): Boolean {
        val key = pkey(r, mask, enc)
        rateOk[key]?.let { return it }
        var ok = false
        var probe: AudioTrack? = null
        try {
            val min = AudioTrack.getMinBufferSize(r, mask, enc)
            if (min > 0) {
                probe = AudioTrack.Builder()
                    .setAudioAttributes(platformAttrs())
                    .setAudioFormat(
                        AudioFormat.Builder().setSampleRate(r).setEncoding(enc).setChannelMask(mask).build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(min)
                    .build()
                ok = probe.state == AudioTrack.STATE_INITIALIZED
            }
        } catch (e: Throwable) {
            ok = false
        } finally {
            try {
                probe?.release()
            } catch (e: Throwable) {
            }
        }
        rateOk[key] = ok
        return ok
    }

    /**
     * Безопасная частота AudioTrack: если система отклоняет [rate], спускаемся по лестнице 384000 -> 192000 -> 96000 -> 48000
     * (семейство 44,1 кГц: 352800 -> 176400 -> 88200 -> 44100). Если принимается сама [rate], она и возвращается.
     */
    fun safeRate(rate: Int, channels: Int = 2, enc: Int = AudioFormat.ENCODING_PCM_32BIT): Int {
        if (rate <= 0) return rate
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        if (probeOk(rate, mask, enc)) return rate
        val ladder = if (rate % 44100 == 0) LADDER_44 else LADDER_48
        for (r in ladder) if (r < rate && probeOk(r, mask, enc)) return r
        return rate
    }

    /** Открытие на частоте r не удалось: запоминаем и сообщаем безопасную частоту, чтобы звук не пропал. */
    private fun rejected(r: Int, mask: Int) {
        rateOk[pkey(r, mask, AudioFormat.ENCODING_PCM_32BIT)] = false
        val fb = safeRate(r, if (mask == AudioFormat.CHANNEL_OUT_MONO) 1 else 2)
        if (fb < r) onRateRejected?.invoke(fb)
    }

    private fun platformAttrs(): PlatformAttributes {
        val a = attrs
        val b = PlatformAttributes.Builder()
            .setUsage(a?.usage ?: C.USAGE_MEDIA)
            .setContentType(a?.contentType ?: C.AUDIO_CONTENT_TYPE_MUSIC)
        if (a != null && a.flags != 0) b.setFlags(a.flags)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
            b.setSpatializationBehavior(PlatformAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
        }
        return b.build()
    }

    // ---------------------------------------------------------------- воспроизведение

    override fun play() {
        playing = true
        val t = track
        if (direct && t != null) startTrack(t)
        super.play()
    }

    override fun pause() {
        playing = false
        val t = track
        if (t != null) {
            try {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause()
            } catch (e: IllegalStateException) {
            }
        }
        super.pause()
    }

    private fun startTrack(t: AudioTrack) {
        try {
            if (t.playState != AudioTrack.PLAYSTATE_PLAYING) t.play()
        } catch (e: IllegalStateException) {
        }
    }

    override fun handleDiscontinuity() {
        if (direct) {
            if (startState == START_IN_SYNC) startState = START_NEED_SYNC
        } else {
            super.handleDiscontinuity()
        }
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!direct) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)

        if (track == null) {
            // Трек был освобождён (смена сессии / атрибутов, сбой): открываем заново или уходим на запасной sink.
            val f = fmt
            if (f == null || !open(f)) {
                direct = false
                reportDirect(false)
                if (f != null) {
                    super.configure(f, 0, null)
                    if (playing) super.play()
                    onOpened?.invoke(f.sampleRate, false)
                }
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
        }
        val t = track ?: return false

        if (handledEnd) {
            // После конца потока ждём, пока доиграет хвост, потом сбрасываем трек (как RearmAudioSink).
            if (!isEnded()) return false
            flushTrack()
        }
        // conv != null: прошлый буфер ещё не дописан в трек. Дописываем именно его,
        // входной buffer игнорируем (он мог быть уже потреблён или переиспользован процессором).
        var c = conv
        if (c == null) {
            if (!buffer.hasRemaining()) return true
            syncStart(presentationTimeUs)
            c = convert(buffer)
            conv = c
        }
        if (playing) startTrack(t)
        while (c.hasRemaining()) {
            val w = t.write(c, c.remaining(), AudioTrack.WRITE_NON_BLOCKING)
            if (w < 0) {
                val f = fmt ?: Format.Builder().build()
                throw AudioSink.WriteException(w, f, w == AudioTrack.ERROR_DEAD_OBJECT)
            }
            if (w == 0) break
            written += w / outFrame
        }
        if (!c.hasRemaining()) {
            conv = null
            return true
        }
        return false
    }

    /** Привязка времени презентации к позиции трека (та же логика, что у DefaultAudioSink). */
    private fun syncStart(pts: Long) {
        if (startState == START_NOT_SET) {
            startUs = max(0L, pts)
            startState = START_IN_SYNC
            return
        }
        val expected = startUs + framesToUs(written)
        if (startState == START_IN_SYNC && abs(expected - pts) > 200_000L) {
            startState = START_NEED_SYNC
        }
        if (startState == START_NEED_SYNC) {
            startUs += pts - expected
            startState = START_IN_SYNC
            listener?.onPositionDiscontinuity()
        }
    }

    /** Переводит входной буфер в Int32 (Q.31) в переиспользуемый буфер. Читает только целые кадры, остаток (< inFrame) ждёт следующий буфер. */
    private fun convert(src: ByteBuffer): ByteBuffer {
        src.order(ByteOrder.nativeOrder())
        // Неполный кадр с прошлого буфера достраиваем байтами из нового: выравнивание по inFrame (кратно 3 байтам на канал для 24 бит).
        var lead: ByteBuffer? = null
        if (carryN > 0) {
            while (carryN < inFrame && src.hasRemaining()) carry[carryN++] = src.get()
            if (carryN == inFrame) lead = ByteBuffer.wrap(carry, 0, inFrame).order(ByteOrder.nativeOrder())
        }
        val frames = src.remaining() / inFrame
        val n = (frames + (if (lead != null) 1 else 0)) * ch
        val need = n * 4
        var p = pool
        if (p == null || p.capacity() < need) {
            p = ByteBuffer.allocateDirect(max(need, 65536) * 2).order(ByteOrder.nativeOrder())
            pool = p
        }
        p.clear()
        p.order(ByteOrder.nativeOrder())
        if (lead != null) {
            putSamples(p, lead, ch)
            carryN = 0
        }
        putSamples(p, src, frames * ch)
        // Хвост короче кадра сохраняем, а не выбрасываем: иначе дальше каналы поедут.
        while (src.hasRemaining() && carryN < carry.size) carry[carryN++] = src.get()
        src.position(src.limit())
        p.flip()
        return p
    }

    private fun putSamples(p: ByteBuffer, s: ByteBuffer, n: Int) {
        when (inEnc) {
            // 16 бит -> Q.31: сдвиг на 16 (знак сохраняется), порядок байт входа native.
            C.ENCODING_PCM_16BIT -> for (i in 0 until n) p.putInt(s.getShort().toInt() shl 16)
            C.ENCODING_PCM_24BIT -> for (i in 0 until n) {
                val b0 = s.get().toInt() and 0xFF
                val b1 = s.get().toInt() and 0xFF
                val b2 = s.get().toInt()
                p.putInt(((b2 shl 16) or (b1 shl 8) or b0) shl 8)
            }
            C.ENCODING_PCM_32BIT -> {
                val lim = s.limit()
                s.limit(s.position() + n * 4)
                p.put(s)
                s.limit(lim)
            }
            // Float: сначала жёсткое ограничение -1..1, затем Q.31 с насыщением (NaN даёт 0).
            else -> for (i in 0 until n) p.putInt(q31(s.getFloat().coerceIn(-1f, 1f)))
        }
    }

    /** Float в Q.31 с насыщением, NaN и бесконечности дают 0 / насыщение. */
    private fun q31(f: Float): Int {
        if (f != f) return 0
        val v = f.toDouble().coerceIn(-1.0, 1.0)
        val x = Math.round(v * 2147483648.0)
        return if (x > Int.MAX_VALUE) Int.MAX_VALUE else x.toInt()
    }

    // ---------------------------------------------------------------- позиция и конец потока

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (!direct) return super.getCurrentPositionUs(sourceEnded)
        if (track == null || startState == START_NOT_SET) return AudioSink.CURRENT_POSITION_NOT_SET
        val played = playedFrames()
        val playedUs = framesToUs(played)
        if (!advancing && played > 0) {
            advancing = true
            listener?.onPositionAdvancing(SystemClock.elapsedRealtime() - playedUs / 1000L)
        }
        return startUs + playedUs
    }

    /** Беззнаковая 32-битная позиция головки с учётом переполнения. */
    private fun head(): Long {
        val t = track ?: return 0L
        val raw = try {
            t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        } catch (e: IllegalStateException) {
            lastHead
        }
        if (raw < lastHead && lastHead - raw > 0x80000000L) wraps++
        lastHead = raw
        return (wraps shl 32) + raw
    }

    /** Сыгранные кадры: по AudioTimestamp с экстраполяцией, пока трек играет, иначе по позиции головки. */
    private fun playedFrames(): Long {
        val t = track ?: return 0L
        var frames = head()
        try {
            if (t.playState == AudioTrack.PLAYSTATE_PLAYING && t.getTimestamp(ts)) {
                val elapsedNs = System.nanoTime() - ts.nanoTime
                if (elapsedNs >= 0L && ts.framePosition >= 0L) {
                    frames = ts.framePosition + elapsedNs * rate / 1_000_000_000L
                }
            }
        } catch (e: IllegalStateException) {
        }
        return frames.coerceIn(0L, written)
    }

    override fun playToEndOfStream() {
        if (!direct) {
            super.playToEndOfStream()
            return
        }
        if (handledEnd) return
        handledEnd = true
        try {
            track?.stop()
        } catch (e: IllegalStateException) {
        }
    }

    override fun isEnded(): Boolean {
        if (!direct) return super.isEnded()
        return track == null || (handledEnd && !hasPendingData())
    }

    override fun hasPendingData(): Boolean {
        if (!direct) return super.hasPendingData()
        if (track == null) return false
        return conv?.hasRemaining() == true || head() < written
    }

    // ---------------------------------------------------------------- сброс и освобождение

    override fun flush() {
        conv = null
        flushTrack()
        super.flush()
    }

    override fun reset() {
        releaseTrack()
        direct = false
        fmt = null
        reportDirect(false)
        super.reset()
    }

    override fun release() {
        releaseTrack()
        direct = false
        fmt = null
        pool = null
        reportDirect(false)
        super.release()
    }

    /**
     * Измерения активного прямого AudioTrack: sampleRate, audioFormat, bufferSizeInFrames, routedDevice, underrunCount.
     * null, если прямой трек не открыт. Любой сбой чтения даёт null.
     */
    fun telemetry(): TrackTelemetry? {
        val t = track
        if (!direct || t == null) return null
        return try {
            TrackTelemetry(
                sampleRate = t.sampleRate,
                audioFormat = t.audioFormat,
                bufferFrames = t.bufferSizeInFrames,
                routedDevice = if (Build.VERSION.SDK_INT >= 24) t.routedDevice else null,
                underruns = if (Build.VERSION.SDK_INT >= 24) t.underrunCount else 0
            )
        } catch (e: Throwable) {
            null
        }
    }

    /** Число underrun активного прямого AudioTrack (счётчик обнуляется при создании нового трека). 0, если прямой трек не открыт. */
    fun currentUnderruns(): Int = telemetry()?.underruns ?: 0

    /** Фактический размер буфера активного прямого AudioTrack в мс. 0, если прямой трек не открыт. */
    fun currentBufferMs(): Int {
        val t = telemetry() ?: return 0
        if (t.sampleRate <= 0) return 0
        return (t.bufferFrames.toLong() * 1000L / t.sampleRate).toInt()
    }

    private fun flushTrack() {
        val t = track
        if (t != null) {
            try {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.pause()
                t.flush()
            } catch (e: IllegalStateException) {
            }
        }
        resetCounters()
    }

    private fun releaseTrack() {
        val t = track
        track = null
        conv = null
        if (t != null) {
            try {
                t.release()
            } catch (e: Throwable) {
            }
        }
        resetCounters()
    }

    private fun resetCounters() {
        carryN = 0
        written = 0L
        wraps = 0L
        lastHead = 0L
        startState = START_NOT_SET
        startUs = 0L
        handledEnd = false
        advancing = false
    }

    private fun framesToUs(frames: Long): Long = if (rate > 0) frames * 1_000_000L / rate else 0L

    private fun frameWidth(e: Int): Int = when (e) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    companion object {
        /** Диапазон буфера совпадает с HiRes.bufferMs (настройка 20..500 мс). */
        const val BUFFER_MIN_MS = 20
        const val BUFFER_MAX_MS = 500

        /** Выше этой частоты прямой трек не открываем, уходим на запасной sink. */
        const val MAX_DIRECT_RATE = 768000
        private val LADDER_48 = intArrayOf(384000, 192000, 96000, 48000)
        private val LADDER_44 = intArrayOf(352800, 176400, 88200, 44100)
        const val START_NOT_SET = 0
        const val START_IN_SYNC = 1
        const val START_NEED_SYNC = 2
    }
}
