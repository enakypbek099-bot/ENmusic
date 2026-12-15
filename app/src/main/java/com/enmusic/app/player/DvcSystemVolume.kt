package com.enmusic.app.player

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * Direct Sound поднимает системный STREAM_MUSIC на максимум, пока ENmusic играет, и возвращает исходный уровень.
 *
 * Правила:
 * - только Speaker / AUX / USB, на Bluetooth никогда (там громкость наушников ведут кнопки телефона);
 * - boost() вызывается, только когда player.isPlaying == true и аудиофокус у ENmusic (решает PlaybackService);
 * - исходный уровень сохраняется в SharedPreferences перед подъёмом, чтобы его вернул следующий запуск, если процесс убит;
 * - restore() возвращает сохранённый уровень немедленно (пауза, потеря фокуса, остановка, onTaskRemoved, onDestroy);
 * - никаких слушателей и циклов, которые поднимают громкость обратно, если пользователь убавил её сам: boost() срабатывает
 *   один раз за проигрывание и больше ничего не делает до restore().
 */
internal object DvcSystemVolume {
    private const val PREFS = "enmusic_dvc_sysvol"
    private const val KEY_SAVED = "saved_level"
    private const val TAG = "DvcSystemVolume"

    private var boosted = false

    fun allowed(route: HrOut): Boolean = route == HrOut.SPEAKER || route == HrOut.AUX || route == HrOut.USB

    fun boost(ctx: Context, route: HrOut) {
        if (boosted || !allowed(route)) return
        try {
            val app = ctx.applicationContext
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            // Сохраняем исходный уровень до подъёма; commit(), чтобы значение точно лежало на диске.
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_SAVED, cur).commit()
            boosted = true
            if (cur < max) am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "boost failed", t)
        }
    }

    /**
     * Вызывается при смене шага DVC (📺) во время проигрывания: если 🎵 (STREAM_MUSIC) стоит на 0, поднимает его на максимум,
     * чтобы не получилось «📺 на 100%, а звука нет». Ненулевой уровень, выставленный пользователем, не трогается.
     * На паузе не вызывается, поэтому нулевой уровень, который пользователь оставил вручную на паузе, сохраняется.
     */
    fun ensureAudible(ctx: Context, route: HrOut) {
        if (!allowed(route)) return
        try {
            boost(ctx, route)
            val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) < 1) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1), 0)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ensureAudible failed", t)
        }
    }

    /** Возвращает сохранённый уровень, если подъём был. Без подъёма ничего не делает. */
    fun restore(ctx: Context) {
        if (!boosted) return
        boosted = false
        applySaved(ctx)
    }

    /** Один раз при запуске сервиса: уровень, который мог остаться от убитого процесса. */
    fun restoreLeftovers(ctx: Context, route: HrOut) {
        boosted = false
        applySaved(ctx)
    }

    private fun applySaved(ctx: Context) {
        try {
            val app = ctx.applicationContext
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val saved = prefs.getInt(KEY_SAVED, -1)
            if (saved >= 0) {
                val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, saved.coerceIn(0, max), 0)
            }
            prefs.edit().clear().commit()
        } catch (t: Throwable) {
            Log.w(TAG, "restore failed", t)
        }
    }
}
