package com.enmusic.app.player

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * Прямая громкость (DVC): пока Direct Sound включён, системный STREAM_MUSIC стоит на максимуме,
 * чтобы микшер Android не давил сигнал, а уровень вёл DvcProcessor в 64-бит Double.
 * Прежний уровень STREAM_MUSIC сохраняется отдельно для каждого выхода (у Android свой уровень на каждое устройство)
 * и возвращается при выключении Direct Sound, смене режима и закрытии плеера.
 * Сохранённый уровень лежит в SharedPreferences: если приложение было убито, он вернётся при следующем запуске сервиса.
 */
internal class DvcSystemVolume(ctx: Context) {
    private val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val prefs = ctx.applicationContext.getSharedPreferences("enmusic_dvc_sysvol", Context.MODE_PRIVATE)

    private fun key(route: HrOut) = "saved_${route.key}"

    /** Поднимает STREAM_MUSIC до максимума, запомнив прежний уровень текущего выхода (только если он ещё не запомнен). */
    fun engage(route: HrOut) {
        try {
            val k = key(route)
            if (!prefs.contains(k)) {
                prefs.edit().putInt(k, am.getStreamVolume(AudioManager.STREAM_MUSIC)).apply()
            }
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) != max) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
            }
        } catch (t: Throwable) {
            Log.w("DvcSystemVolume", "engage failed", t)
        }
    }

    /** Возвращает запомненный уровень STREAM_MUSIC для выхода. Если ничего не запомнено, ничего не делает. */
    fun restore(route: HrOut) {
        try {
            val k = key(route)
            if (!prefs.contains(k)) return
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val v = prefs.getInt(k, -1).coerceIn(0, max)
            if (prefs.getInt(k, -1) >= 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
            prefs.edit().remove(k).apply()
        } catch (t: Throwable) {
            Log.w("DvcSystemVolume", "restore failed", t)
        }
    }

    /** Есть ли у выхода невозвращённый уровень. */
    fun hasSaved(route: HrOut): Boolean = prefs.contains(key(route))
}
