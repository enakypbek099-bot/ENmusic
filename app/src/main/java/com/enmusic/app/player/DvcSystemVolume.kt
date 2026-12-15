package com.enmusic.app.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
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

    // true, если DVC заглушён именно потому, что пользователь увёл 🎵 (STREAM_MUSIC) в 0.
    private var muteBySys = false
    private var rcv: BroadcastReceiver? = null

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
                muteBySys = false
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
        if (muteBySys) {
            muteBySys = false
            HiRes.applyDvcMuted(false)
        }
        applySaved(ctx)
    }

    /**
     * Двусторонняя синхронизация шторки и DVC. STREAM_MUSIC удерживается на опоре (max), громкость ведёт только DVC,
     * поэтому «низкий STREAM_MUSIC + низкий DVC» не складываются. Если пользователь двинул 🎵 в шторке:
     * 0 → DVC mute; 1..max-1 → шаг DVC пропорционально, 🎵 возвращается на опору; max после mute → снятие mute.
     * [active] решает сервис (DVC живой, Speaker/AUX/USB, ENmusic играет).
     */
    fun startSync(ctx: Context, active: () -> Boolean) {
        if (rcv != null) return
        val app = ctx.applicationContext
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != AudioManager.STREAM_MUSIC) return
                val v = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                if (v < 0 || !boosted || !active()) return
                try {
                    val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    when {
                        v == 0 -> if (!HiRes.dvcMuted) {
                            muteBySys = true
                            HiRes.applyDvcMuted(true)
                        }
                        v >= max -> if (muteBySys) {
                            muteBySys = false
                            HiRes.applyDvcMuted(false)
                        }
                        else -> {
                            muteBySys = false
                            val st = Math.round(v * DvcProcessor.MAX_STEP / max.toFloat()).coerceAtLeast(1)
                            HiRes.applyDvcStep(st)
                            am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "sync failed", t)
                }
            }
        }
        val f = IntentFilter("android.media.VOLUME_CHANGED_ACTION")
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED) else app.registerReceiver(r, f)
        rcv = r
    }

    fun stopSync(ctx: Context) {
        val r = rcv ?: return
        rcv = null
        try { ctx.applicationContext.unregisterReceiver(r) } catch (_: Throwable) {}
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
