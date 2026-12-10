/**
 * Скрытый режим «Spatial Punch». Включается сам, когда идёт воспроизведение, никакого интерфейса нет.
 * Работает со стерео 16 бит и 32-бит float (вход и выход в том же формате), для остальных форматов неактивен.
 * Внутри всё считается в Double, True Peak лимитер держит потолок профиля, поэтому float-выход не клиппуется.
 * При выводе в 16 бит добавляется TPDF-дизеринг.
 * Обработка идёт после декодера, поэтому одинаково работает для Opus / M4A / AAC / MP3 / FLAC.
 */
@OptIn(UnstableApi::class)
class SpatialPunchProcessor : BaseAudioProcessor() {
    @Volatile
    var route: PunchRoute = PunchRoute.PHONE

    /**
     * true: активен системный Dolby Atmos / Spatializer (ceiling -2 dBFS, side и room обнулены,
     * остаются EQ, Harmonic Bass, Auto-Leveler и True Peak лимитер).
     */
    @Volatile
    var systemSpatialActive: Boolean = false

    /** Прежнее имя флага, оставлено для совместимости с PlaybackService. */
    var dolbyActive: Boolean
        get() = systemSpatialActive
        set(value) {
            systemSpatialActive = value
        }

    private var rate = 44100.0
    private var isFloat = false
    private var chain: Chain? = null
    private var curRoute = PunchRoute.PHONE
    private var curSpatial = false

    // 0 = норма, 1 = плавное затухание перед сменой набора, 2 = плавный возврат.
    private var swap = 0
    private var fade = 0.0
    private var fadeTarget = 1.0
    private var fadeStep = 0.0
    private var seed = 12345

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        return if (ENABLED &&
            (enc == C.ENCODING_PCM_16BIT || enc == C.ENCODING_PCM_FLOAT) &&
            inputAudioFormat.channelCount == 2
        ) {
            rate = inputAudioFormat.sampleRate.toDouble()
            isFloat = enc == C.ENCODING_PCM_FLOAT
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }
    }

    /**
     * Новый поток: чистая цепочка и актуальный маршрут.
     * ramp = true: короткий выход из тишины (после перемотки), false: сразу единичное усиление (смена трека).
     */
    private fun resetStream(ramp: Boolean) {
        chain = null
        swap = 0
        curRoute = route
        curSpatial = systemSpatialActive
        if (ramp) {
            fade = 0.0
            fadeTarget = 1.0
            fadeStep = 1.0 / (rate * 0.004)
        } else {
            fade = 1.0
            fadeTarget = 1.0
            fadeStep = 0.0
        }
    }

    override fun onFlush() {
        resetStream(true)
    }

    override fun onReset() {
        chain = null
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val fl = isFloat
        val frameBytes = if (fl) 8 else 4
        val frames = inputBuffer.remaining() / frameBytes
        val out = replaceOutputBuffer(frames * frameBytes)
        val want = route
        val wantSpatial = systemSpatialActive
        // Защита от «залипшего» состояния: fade вне диапазона или NaN даёт тишину при живом потоке.
        if (!(fade in 0.0..1.0) || !(fadeTarget in 0.0..1.0)) resetStream(false)
        var c = chain ?: Chain(Profiles.of(curRoute), rate, curSpatial).also { chain = it }
        for (i in 0 until frames) {
            if (swap != 1 && (want != curRoute || wantSpatial != curSpatial)) {
                swap = 1
                fadeTarget = 0.0
                fadeStep = -1.0 / (rate * 0.015)
            }
            if (swap == 1 && fade <= 0.0) {
                curRoute = want
                curSpatial = wantSpatial
                c = Chain(Profiles.of(curRoute), rate, curSpatial)
                chain = c
                swap = 2
                fadeTarget = 1.0
                fadeStep = 1.0 / (rate * 0.060)
            }
            if (fade != fadeTarget) {
                fade += fadeStep
                if ((fadeStep > 0.0 && fade >= fadeTarget) || (fadeStep < 0.0 && fade <= fadeTarget)) {
                    fade = fadeTarget
                    if (swap == 2) swap = 0
                }
            }
            val l: Double
            val r: Double
            if (fl) {
                // NaN и бесконечности из декодера не должны попасть в рекурсивные фильтры.
                val fl0 = inputBuffer.getFloat().toDouble()
                val fr0 = inputBuffer.getFloat().toDouble()
                l = if (fl0 != fl0) 0.0 else fl0.coerceIn(-4.0, 4.0)
                r = if (fr0 != fr0) 0.0 else fr0.coerceIn(-4.0, 4.0)
            } else {
                l = inputBuffer.getShort() / 32768.0
                r = inputBuffer.getShort() / 32768.0
            }
            c.process(l, r)
            if (!(abs(c.outL) < 4.0) || !(abs(c.outR) < 4.0)) {
                c = Chain(Profiles.of(curRoute), rate, curSpatial)
                chain = c
            }
            putSample(out, c.outL * fade, c.outR * fade)
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    /** Хвост задержки лимитера в конце трека, чтобы последние 5 мс не терялись. */
    override fun onQueueEndOfStream() {
        val c = chain
        if (c == null) {
            resetStream(false)
            return
        }
        val out = replaceOutputBuffer(c.tailFrames * (if (isFloat) 8 else 4))
        for (i in 0 until c.tailFrames) {
            c.process(0.0, 0.0)
            putSample(out, c.outL * fade, c.outR * fade)
        }
        out.flip()
        // Конец потока: состояние не должно переходить в следующий трек, даже если DefaultAudioSink
        // не вызовет flush() (одинаковый формат, AudioTrack переиспользуется).
        resetStream(false)
    }

    /** Записать пару отсчётов в формате выхода: float без изменений, 16 бит с дизерингом. */
    private fun putSample(out: ByteBuffer, l: Double, r: Double) {
        if (isFloat) {
            out.putFloat(l.toFloat())
            out.putFloat(r.toFloat())
        } else {
            out.putShort(toShort(l))
            out.putShort(toShort(r))
        }
    }

    private fun rnd(): Double {
        seed = seed * 1664525 + 1013904223
        return (seed ushr 8) / 16777216.0
    }

    /** Округление до 16 бит с треугольным дизерингом, в полной тишине дизеринг выключен. */
    private fun toShort(v: Double): Short {
        val d = if (abs(v) < 3.0e-6) 0.0 else rnd() - rnd()
        val x = Math.round(v * 32768.0 + d)
        return (if (x > 32767L) 32767L else if (x < -32768L) -32768L else x).toShort()
    }

    companion object {
        /** Аварийный выключатель: false убирает скрытый режим целиком. */
        const val ENABLED = true
    }
}
