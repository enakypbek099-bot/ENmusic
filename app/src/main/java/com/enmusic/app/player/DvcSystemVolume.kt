package com.enmusic.app.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.media.AudioManager
import android.util.Log

/**
 * Системная громкость в DVC-режиме (как в Poweramp). При autoBoostEnabled пока ENmusic играет через DVC,
 * STREAM_MUSIC стоит на максимуме, и системный микшер Android работает на 0 дБ без ослабления.
 * По умолчанию autoBoostEnabled выключен, и подъёма нет.
 * Громкостью управляют шаги DVC внутри приложения.
 *
 * Правила:
 * - только Speaker / AUX / USB, на Bluetooth никогда;
 * - boost() при autoBoostEnabled запоминает текущий уровень STREAM_MUSIC и поднимает его до максимума;
 * - restore() возвращает сохранённый уровень, только если пользователь после подъёма сам не менял громкость;
 * - ensureAudible() подстраховывает случай, когда пользователь увёл уровень в 0.
 */
internal object DvcSystemVolume {
    private const val PREFS = "enmusic_dvc_sysvol"
    private const val KEY_SAVED = "saved_level"
    private const val KEY_SET = "set_level"
    private const val TAG = "DvcSystemVolume"

    /** Аналог «Изменения системной громкости» в Poweramp: по умолчанию выключено. */
    @Volatile
    var autoBoostEnabled: Boolean = false

    private var boosted = false

    // true, если DVC заглушён именно потому, что пользователь увёл 🎵 (STREAM_MUSIC) в 0.
    private var muteBySys = false
    private var rcv: BroadcastReceiver? = null

    fun allowed(route: HrOut): Boolean = route == HrOut.SPEAKER || route == HrOut.AUX || route == HrOut.USB

    fun boost(ctx: Context, route: HrOut) {
        if (!allowed(route)) return
        if (boosted) return
        if (!autoBoostEnabled) {
            boosted = true
            return
        }
        try {
            val app = ctx.applicationContext
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            // commit(): значение должно лежать на диске, даже если процесс убьют.
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt(KEY_SAVED, cur)
                .putInt(KEY_SET, max)
                .commit()
            muteBySys = false
            if (cur != max) am.setStreamVolume(AudioManager.STREAM_MUSIC, max, 0)
            boosted = true
        } catch (t: Throwable) {
            Log.w(TAG, "boost failed", t)
        }
    }

    /**
     * Вызывается при смене шага DVC во время проигрывания: если STREAM_MUSIC стоит на 0,
     * поднимает его до трети шкалы, чтобы звук был слышен (штатно после boost() уровень стоит на максимуме). Ненулевой уровень не трогается.
     */
    fun ensureAudible(ctx: Context, route: HrOut) {
        if (!allowed(route)) return
        try {
            boost(ctx, route)
            val app = ctx.applicationContext
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) < 1) {
                val level = (am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 3).coerceAtLeast(1)
                // commit(): значение должно лежать на диске, даже если процесс убьют.
                val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                prefs.edit()
                    .putInt(KEY_SAVED, prefs.getInt(KEY_SAVED, 0))
                    .putInt(KEY_SET, level)
                    .commit()
                muteBySys = false
                am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0)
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
        val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(KEY_SET)) applySaved(ctx)
    }

    /**
     * STREAM_MUSIC в 0 заглушает DVC, любой ненулевой уровень снимает эту заглушку.
     * Громкость пользователя не переписывается и в шаги DVC не переводится.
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
                    if (v == 0) {
                        if (!HiRes.dvcMuted) {
                            muteBySys = true
                            HiRes.applyDvcMuted(true)
                        }
                    } else if (muteBySys) {
                        muteBySys = false
                        HiRes.applyDvcMuted(false)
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
                // Без KEY_SET запись осталась от старой версии, которая ставила максимум.
                val set = prefs.getInt(KEY_SET, max)
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == set) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, saved.coerceIn(0, max), 0)
                }
            }
            prefs.edit().clear().commit()
        } catch (t: Throwable) {
            Log.w(TAG, "restore failed", t)
        }
    }
}
