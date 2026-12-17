package com.enmusic.app.player

import android.media.audiofx.AudioEffect
import android.util.Log
import java.util.UUID

/**
 * Системный эффект Volume (NXP) на audioSessionId плеера.
 * Эффект только ослабляет: уровень в миллибелах, допустимо -9600..0. 0 мБ = без изменения громкости.
 * Все методы вызываются с главного потока. Любая ошибка OEM оставляет плеер без эффекта.
 */
class DvcVolumeEffect {

    private var effect: AudioEffect? = null
    private var session = 0
    private var levelMb: Short = 0

    /** Сессия, на которой эффект создать не удалось: повторно не пробуем. */
    private var failedSession = 0

    val attached: Boolean
        get() = effect != null

    fun attach(sessionId: Int) {
        if (sessionId <= 0) return
        if (effect != null && session == sessionId) return
        release()
        if (failedSession == sessionId) return
        var created: AudioEffect? = null
        try {
            val present = AudioEffect.queryEffects()?.any { it.type == TYPE && it.uuid == UUID_NXP } == true
            if (!present) {
                failedSession = sessionId
                Log.i(TAG, "Volume-эффект NXP на устройстве не найден")
                return
            }
            val ctor = AudioEffect::class.java.getDeclaredConstructor(
                UUID::class.java,
                UUID::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            ctor.isAccessible = true
            created = ctor.newInstance(TYPE, UUID_NXP, PRIORITY, sessionId) as AudioEffect
            effect = created
            session = sessionId
            applyLevel()
            Log.i(TAG, "attach: session=$sessionId")
        } catch (t: Throwable) {
            failedSession = sessionId
            try { created?.release() } catch (_: Throwable) {}
            effect = null
            session = 0
            Log.w(TAG, "attach не удался: $t")
        }
    }

    fun setActive(enabled: Boolean) {
        val e = effect ?: return
        try {
            if (e.enabled == enabled) return
            if (enabled) applyLevel()
            val rc = e.setEnabled(enabled)
            Log.i(TAG, "setActive($enabled): rc=$rc, hasControl=${e.hasControl()}")
        } catch (t: Throwable) {
            Log.w(TAG, "setActive($enabled): $t")
        }
    }

    /** Положительные значения обрезаются до 0: усиления у этого эффекта нет. */
    fun setGainMb(mb: Short) {
        levelMb = mb.toInt().coerceIn(MIN_MB, 0).toShort()
        applyLevel()
    }

    fun release() {
        val e = effect ?: return
        effect = null
        session = 0
        try { e.setEnabled(false) } catch (_: Throwable) {}
        try { e.release() } catch (_: Throwable) {}
        Log.i(TAG, "release")
    }

    private fun applyLevel() {
        val e = effect ?: return
        try {
            val set = AudioEffect::class.java.getMethod(
                "setParameter",
                Int::class.javaPrimitiveType,
                Short::class.javaPrimitiveType
            )
            val rc = set.invoke(e, PARAM_LEVEL, levelMb)
            if (rc != AudioEffect.SUCCESS) Log.w(TAG, "setParameter(level=$levelMb): rc=$rc")
        } catch (t: Throwable) {
            Log.w(TAG, "setParameter: $t")
        }
    }

    private companion object {
        const val TAG = "DvcVolumeEffect"
        val TYPE: UUID = UUID.fromString("09e8ede0-ddde-11db-b4f6-0002a5d5c51b")
        val UUID_NXP: UUID = UUID.fromString("119341a0-8469-11df-81f9-0002a5d5c51b")
        const val PRIORITY = 1337
        const val PARAM_LEVEL = 0
        const val MIN_MB = -9600
    }
}
