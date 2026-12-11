package com.enmusic.app.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Прямой 32-бит вывод: AudioTrack с ENCODING_PCM_32BIT (Q.31, little-endian), без float-промежутка DefaultAudioSink.
 *
 * Это обёртка над обычным sink (inner). Пока прямой режим не включён, все вызовы идут во внутренний sink как есть.
 * Прямой режим включается в configure(), только если одновременно:
 *  - в профиле Hi-Res выбрано «32 бит» (wanted() вернул true);
 *  - Android 12+ (AudioTrack с PCM 32 бит появился в API 31);
 *  - выход подтвердил такой формат: AudioTrack.isDirectPlaybackSupported(...) или USB ЦАП сам назвал
 *    ENCODING_PCM_32BIT и текущую частоту (AudioDeviceInfo), и getMinBufferSize > 0;
 *  - AudioTrack реально открылся.
 * Иначе (Bluetooth, динамик, ошибка открытия) поток сразу идёт через внутренний sink.
 *
 * Если выход пропал или запись в AudioTrack упала во время игры (например, отключили ЦАП),
 * sink сам переходит на внутренний sink: не доигранный кусок возвращается в исходный буфер, звук не теряется.
 *
 * Вход 16/24/32 бит и float переводится в Q.31 без аллокаций (один прямой буфер на кусок в 4096 кадров).
 * Float ограничивается диапазоном Int, переполнения Int.MAX_VALUE нет.
 * Скорость и тембр в прямом режиме не работают (как и в float-режиме Hi-Res).
 */
@OptIn(UnstableApi::class)
class Direct32AudioSink(
    ctx: Context,
    inner: AudioSink,
    /** true, если в Hi-Res выбрана разрядность «32 бит». Читается при каждой настройке sink. */
    private val wanted: () -> Boolean
) : ForwardingAudioSink(inner) {

    /** true, пока поток идёт прямым 32-бит выводом. */
    @Volatile
    var isDirect = false
        private set

    private val am: AudioManager? = ctx.applicationContext.getSystemService(AudioManager::class.java)
    private val attrs: AudioAttributes by lazy {
        val b = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        if (Build.VERSION.SDK_INT >= 32) b.setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
        b.build()
    }

    private var track: AudioTrack? = null
    private var rate = 44100
    private var ch = 2
    private var inEnc = C.ENCODING_INVALID
    private var inFrameBytes = 4
    private var outFrameBytes = 8

    // Исходные параметры configure: нужны, чтобы вернуться на внутренний sink.
    private var origFormat: Format? = null
    private var origBufSize = 0
    private var origChannels: IntArray? = null

    private var playing = false
    private var volume = 1f
    private var sessionId = 0

    private var pool: ByteBuffer? = null
    private var pending: ByteBuffer? = null
    private var curSrc: ByteBuffer? = null

    private var writtenFrames = 0L
    private var lastHead32 = 0L
    private var headWraps = 0L
    private var resync = false
    private var eos = false
    private val ts = AudioTimestamp()

    // Опорные точки позиции: (кадр в AudioTrack, время медиа в мкс).
    private val cps = ArrayDeque<LongArray>()

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val wasDirect = isDirect
        closeTrack()
        resetCounters()
        origFormat = inputFormat
        origBufSize = specifiedBufferSize
        origChannels = outputChannels
        if (tryDirect(inputFormat, specifiedBufferSize, outputChannels)) {
            if (!wasDirect) super.reset() // внутренний sink больше не нужен
            isDirect = true
            if (playing) track?.play()
            return
        }
        isDirect = false
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        if (wasDirect && playing) super.play()
    }

    private fun tryDirect(f: Format, bufSize: Int, outCh: IntArray?): Boolean {
        if (Build.VERSION.SDK_INT < 31 || !wanted()) return false
        if (MimeTypes.AUDIO_RAW != f.sampleMimeType || outCh != null) return false
        if (width(f.pcmEncoding) == 0 || f.sampleRate <= 0) return false
        val mask = maskFor(f.channelCount)
        if (mask == 0 || !supported(f.sampleRate, mask)) return false
        return try {
            open(f.sampleRate, f.channelCount, mask, f.pcmEncoding, bufSize)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "AudioTrack PCM 32 не открылся, играем через обычный sink", t)
            closeTrack()
            false
        }
    }

    /** Подтверждает ли выход PCM 32 бит на этой частоте. Без подтверждения прямой режим не включается. */
    private fun supported(r: Int, mask: Int): Boolean {
        if (AudioTrack.getMinBufferSize(r, mask, AudioFormat.ENCODING_PCM_32BIT) <= 0) return false
        val m = am ?: return false
        val af = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_32BIT)
            .setSampleRate(r)
            .setChannelMask(mask)
            .build()
        val direct = try {
            AudioTrack.isDirectPlaybackSupported(af, attrs)
        } catch (t: Throwable) {
            false
        }
        if (direct) return true
        val d = routed(m) ?: return false
        if (!isUsb(d.type)) return false
        val encOk = d.encodings.contains(AudioFormat.ENCODING_PCM_32BIT)
        val rates = d.sampleRates
        val rateOk = rates.isEmpty() || rates.contains(r)
        return encOk && rateOk
    }

    private fun routed(m: AudioManager): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                return m.getAudioDevicesForAttributes(attrs).firstOrNull()
            } catch (t: Throwable) {
            }
        }
        return m.getDevices(AudioManager.GET_DEVICES_OUTPUTS).lastOrNull { isUsb(it.type) }
    }

    private fun open(r: Int, c: Int, mask: Int, enc: Int, bufSize: Int) {
        val minBuf = AudioTrack.getMinBufferSize(r, mask, AudioFormat.ENCODING_PCM_32BIT)
        check(minBuf > 0) { "getMinBufferSize=$minBuf" }
        val frameOut = 4 * c
        var bytes = max(minBuf * 2, (r / 5) * frameOut)
        bytes = max(bytes, bufSize)
        bytes -= bytes % frameOut
        val af = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_32BIT)
            .setSampleRate(r)
            .setChannelMask(mask)
            .build()
        val b = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(af)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bytes)
        if (sessionId > 0) b.setSessionId(sessionId)
        val t = b.build()
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            t.release()
            error("AudioTrack не инициализирован")
        }
        t.setVolume(volume)
        rate = r
        ch = c
        inEnc = enc
        inFrameBytes = width(enc) * c
        outFrameBytes = frameOut
        val need = CHUNK_FRAMES * frameOut
        val p = pool
        if (p == null || p.capacity() < need) {
            pool = ByteBuffer.allocateDirect(need).order(ByteOrder.LITTLE_ENDIAN)
        }
        track = t
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!isDirect) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        val t = track ?: return failover(buffer, presentationTimeUs, encodedAccessUnitCount, "нет AudioTrack")
        if (curSrc !== buffer) {
            // Новый входной буфер. Повторные вызовы с тем же буфером продолжают запись.
            curSrc = buffer
            anchor(presentationTimeUs)
        }
        while (true) {
            val p = pending
            if (p != null && p.hasRemaining()) {
                val n = try {
                    t.write(p, p.remaining(), AudioTrack.WRITE_NON_BLOCKING)
                } catch (e: Exception) {
                    -1
                }
                if (n < 0) return failover(buffer, presentationTimeUs, encodedAccessUnitCount, "write=$n")
                writtenFrames += n / outFrameBytes
                if (p.hasRemaining()) return false // AudioTrack полон, вернёмся позже
            }
            if (!buffer.hasRemaining() || !fill(buffer)) {
                pending = null
                curSrc = null
                return true
            }
        }
    }

    /** Переводит очередной кусок источника в Q.31. false, если в буфере остался обрывок короче кадра. */
    private fun fill(src: ByteBuffer): Boolean {
        val out = pool ?: return false
        val frames = min(CHUNK_FRAMES, src.remaining() / inFrameBytes)
        if (frames <= 0) {
            src.position(src.limit())
            return false
        }
        out.clear()
        val n = frames * ch
        when (inEnc) {
            C.ENCODING_PCM_16BIT -> for (i in 0 until n) out.putInt(src.getShort().toInt() shl 16)
            C.ENCODING_PCM_24BIT -> for (i in 0 until n) {
                val b0 = src.get().toInt() and 0xFF
                val b1 = src.get().toInt() and 0xFF
                val b2 = src.get().toInt()
                out.putInt((b2 shl 24) or (b1 shl 16) or (b0 shl 8))
            }
            C.ENCODING_PCM_32BIT -> for (i in 0 until n) out.putInt(src.getInt())
            else -> for (i in 0 until n) out.putInt(q31(src.getFloat()))
        }
        out.flip()
        pending = out
        return true
    }

    /** Float в Q.31 с ограничением: NaN даёт 0, выход за диапазон упирается в Int.MIN_VALUE / Int.MAX_VALUE. */
    private fun q31(f: Float): Int {
        if (f != f) return 0
        val s = f.toDouble() * 2147483648.0
        return when {
            s >= 2147483647.0 -> Int.MAX_VALUE
            s <= -2147483648.0 -> Int.MIN_VALUE
            else -> Math.round(s).toInt()
        }
    }

    /**
     * Возврат на внутренний sink посреди трека. Непереданная часть уже сконвертированного куска
     * возвращается в исходный буфер, поэтому из звука ничего не пропадает.
     */
    private fun failover(buffer: ByteBuffer, pts: Long, count: Int, why: String): Boolean {
        Log.w(TAG, "Прямой 32-бит тракт остановлен ($why), переключаюсь на обычный sink")
        val p = pending
        if (p != null && p.hasRemaining()) {
            val back = (p.remaining() / outFrameBytes) * inFrameBytes
            buffer.position(buffer.position() - back)
        }
        val resumeUs = if (cps.isEmpty()) pts else mediaUsAt(writtenFrames)
        closeTrack()
        resetCounters()
        isDirect = false
        val f = origFormat ?: throw AudioSink.WriteException(-1, Format.Builder().build(), false)
        try {
            super.configure(f, origBufSize, origChannels)
        } catch (e: AudioSink.ConfigurationException) {
            throw AudioSink.WriteException(-1, f, false)
        }
        if (playing) super.play()
        return super.handleBuffer(buffer, resumeUs, count)
    }

    override fun play() {
        playing = true
        if (isDirect) track?.play() else super.play()
    }

    override fun pause() {
        playing = false
        if (isDirect) track?.pause() else super.pause()
    }

    override fun flush() {
        if (!isDirect) {
            super.flush()
            return
        }
        val t = track ?: return
        try {
            t.pause()
            t.flush()
        } catch (e: Exception) {
            Log.w(TAG, "flush", e)
        }
        resetCounters()
        if (playing) t.play()
    }

    override fun reset() {
        closeTrack()
        resetCounters()
        playing = false
        isDirect = false
        super.reset()
    }

    override fun release() {
        closeTrack()
        resetCounters()
        isDirect = false
        super.release()
    }

    override fun handleDiscontinuity() {
        if (isDirect) resync = true else super.handleDiscontinuity()
    }

    override fun playToEndOfStream() {
        if (isDirect) eos = true else super.playToEndOfStream()
    }

    override fun isEnded(): Boolean = if (isDirect) eos && !hasPendingData() else super.isEnded()

    override fun hasPendingData(): Boolean {
        if (!isDirect) return super.hasPendingData()
        val t = track ?: return false
        return pending?.hasRemaining() == true || headFrames(t) < writtenFrames
    }

    override fun getPlaybackParameters(): PlaybackParameters =
        if (isDirect) PlaybackParameters.DEFAULT else super.getPlaybackParameters()

    override fun setVolume(volume: Float) {
        this.volume = volume
        try {
            track?.setVolume(volume)
        } catch (e: Exception) {
        }
        super.setVolume(volume)
    }

    override fun setAudioSessionId(audioSessionId: Int) {
        sessionId = audioSessionId
        super.setAudioSessionId(audioSessionId)
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (!isDirect) return super.getCurrentPositionUs(sourceEnded)
        val t = track ?: return AudioSink.CURRENT_POSITION_NOT_SET
        if (cps.isEmpty()) return AudioSink.CURRENT_POSITION_NOT_SET
        val played = playedFrames(t)
        while (cps.size > 1 && cps[1][0] <= played) cps.removeFirst()
        val cp = cps.first()
        return cp[1] + max(0L, played - cp[0]) * 1_000_000L / rate
    }

    /** Кадры, реально сыгранные AudioTrack: по AudioTimestamp, а если он недоступен или неточен, по playbackHeadPosition. */
    private fun playedFrames(t: AudioTrack): Long {
        val head = headFrames(t)
        if (playing && t.getTimestamp(ts)) {
            val dt = System.nanoTime() - ts.nanoTime
            if (dt in 0..500_000_000L) {
                val est = ts.framePosition + dt * rate / 1_000_000_000L
                if (abs(est - head) < rate / 5) return min(est, writtenFrames)
            }
        }
        return head
    }

    /** playbackHeadPosition беззнаковый 32-бит: учитываем переполнение и не уходим дальше записанного. */
    private fun headFrames(t: AudioTrack): Long {
        val raw = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        if (lastHead32 > 0xC0000000L && raw < 0x40000000L) headWraps += 1L shl 32
        lastHead32 = raw
        return min(raw + headWraps, writtenFrames)
    }

    private fun anchor(pts: Long) {
        if (cps.isEmpty()) {
            cps.addLast(longArrayOf(writtenFrames, max(0L, pts)))
        } else if (resync || abs(mediaUsAt(writtenFrames) - pts) > DRIFT_US) {
            cps.addLast(longArrayOf(writtenFrames, pts))
        }
        resync = false
    }

    private fun mediaUsAt(frame: Long): Long {
        val cp = cps.last()
        return cp[1] + (frame - cp[0]) * 1_000_000L / rate
    }

    private fun resetCounters() {
        writtenFrames = 0L
        lastHead32 = 0L
        headWraps = 0L
        resync = false
        eos = false
        pending = null
        curSrc = null
        cps.clear()
    }

    private fun closeTrack() {
        val t = track
        track = null
        if (t != null) {
            try {
                t.release()
            } catch (e: Exception) {
            }
        }
    }

    private fun width(e: Int): Int = when (e) {
        C.ENCODING_PCM_16BIT -> 2
        C.ENCODING_PCM_24BIT -> 3
        C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
        else -> 0
    }

    private fun maskFor(c: Int): Int = when (c) {
        1 -> AudioFormat.CHANNEL_OUT_MONO
        2 -> AudioFormat.CHANNEL_OUT_STEREO
        6 -> AudioFormat.CHANNEL_OUT_5POINT1
        8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
        else -> 0
    }

    private fun isUsb(t: Int): Boolean = t == AudioDeviceInfo.TYPE_USB_DEVICE ||
        t == AudioDeviceInfo.TYPE_USB_HEADSET ||
        t == AudioDeviceInfo.TYPE_USB_ACCESSORY

    private companion object {
        const val TAG = "Direct32AudioSink"

        /** Размер куска конвертации в кадрах: 4096 кадров стерео 192 кГц это около 21 мс. */
        const val CHUNK_FRAMES = 4096

        /** Скачок времени, после которого позиция привязывается заново, мкс. */
        const val DRIFT_US = 200_000L
    }
}
