package com.enmusic.app.player

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/**
 * После playToEndOfStream() DefaultAudioSink и его AudioProcessingPipeline считают поток законченным
 * и отбрасывают новые данные до flush(). При автопереходе между треками одинакового формата flush()
 * может не прийти. Здесь он вызывается сам перед первым буфером после конца потока.
 * Безопасно: рендерер ждёт isEnded() (всё доиграно), поэтому хвост предыдущего трека не обрезается.
 */
@UnstableApi
class RearmAudioSink(inner: AudioSink) : ForwardingAudioSink(inner) {
    private var ended = false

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
        super.reset()
    }
}
