package com.enmusic.app.player

import androidx.media3.common.util.UnstableApi
import android.util.Log
import androidx.media3.common.Format
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/**
 * После playToEndOfStream() DefaultAudioSink и его AudioProcessingPipeline считают поток законченным
 * и отбрасывают новые данные до flush(). При автопереходе между треками одинакового формата flush()
 * может не прийти, поэтому он вызывается здесь, перед первым буфером нового потока.
 *
 * Важно: flush() выбрасывает AudioTrack и всё, что в нём ещё не доиграно, и обнуляет аудио-часы.
 * Поэтому он делается только когда sink реально доиграл хвост (isEnded() == true). Пока хвост играет,
 * handleBuffer() возвращает false: рендерер повторит попытку позже, ничего не теряется, позиция не откатывается.
 */
@UnstableApi
class RearmAudioSink(inner: AudioSink) : ForwardingAudioSink(inner) {
    private var ended = false
    private var lastKey: String? = null

    /**
     * Смена формата (частота, каналы, кодировка, mime), например 24 бит -> 16 бит: старый AudioTrack и буферы
     * DefaultAudioSink не должны пережить смену. reset() освобождает трек и обработчики, configure() строит их заново.
     */
    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val key = "${inputFormat.sampleMimeType}/${inputFormat.sampleRate}/${inputFormat.channelCount}/${inputFormat.pcmEncoding}"
        Log.i(TAG, "configure: $key")
        if (lastKey != null && lastKey != key) {
            ended = false
            super.reset()
        }
        lastKey = key
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
    }

    override fun playToEndOfStream() {
        super.playToEndOfStream()
        ended = true
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        if (ended) {
            if (!super.isEnded()) return false
            ended = false
            super.flush()
        }
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun flush() {
        ended = false
        super.flush()
    }

    override fun reset() {
        ended = false
        lastKey = null
        super.reset()
    }

    private companion object {
        const val TAG = "RearmAudioSink"
    }
}
