package com.enmusic.app.player

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * Прежняя версия Direct Sound поднимала системный STREAM_MUSIC до максимума. Сейчас приложение громкость системы
 * больше не трогает: DVC работает только внутри DvcProcessor.
 * Этот объект один раз при запуске сервиса возвращает уровень, который могла оставить прошлая версия (например, после убитого процесса),
 * и стирает сохранённые значения. Больше ничего он не делает.
 */
internal object DvcSystemVolume {
    private const val PREFS = "enmusic_dvc_sysvol"

    fun restoreLeftovers(ctx: Context, route: HrOut) {
        try {
            val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.all.isEmpty()) return
            val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val saved = prefs.getInt("saved_${route.key}", -1)
            if (saved >= 0) {
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, saved.coerceIn(0, max), 0)
            }
            prefs.edit().clear().apply()
        } catch (t: Throwable) {
            Log.w("DvcSystemVolume", "restoreLeftovers failed", t)
        }
    }
}
