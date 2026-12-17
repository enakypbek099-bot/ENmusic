package com.enmusic.app.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlin.math.roundToInt

/**
 * Синхронизация ползунков 🎵 (STREAM_MUSIC) и 📺 (DVC) на Speaker / AUX / USB.
 * Громкость ведёт только STREAM_MUSIC, DvcProcessor на этих выходах работает с unity gain.
 * Подъёма системной громкости до максимума нет.
 */
internal object DvcSystemVolume {
    private const val PREFS = "enmusic_dvc_sysvol"
    private const val KEY_SAVED = "saved_level"
    private const val KEY_SET = "set_level"
    private const val TAG = "DvcSystemVolume"
    private const val IGNORE_MS = 300L

    @Volatile
    private var lastSetTimeMs = 0L

    @Volatile
    private var lastWrittenSysVol = -1

    // Выход, для которого 📺 уже выровнен по 🎵 (null: не выровнен).
    private var syncedRoute: HrOut? = null
    private var rcv: BroadcastReceiver? = null
    private var onSys: ((Int, Int) -> Unit)? = null

    fun allowed(route: HrOut): Boolean = route == HrOut.SPEAKER || route == HrOut.AUX || route == HrOut.USB

    /**
     * Старт проигрывания или смена выхода: 📺 берёт положение 🎵.
     * Системную громкость не меняет, поэтому скачка нет.
     */
    fun boost(ctx: Context, route: HrOut) {
        if (!allowed(route) || route == syncedRoute) return
        try {
            val am = audio(ctx)
            val v = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            syncedRoute = route
            onSys?.invoke(toDvc(am, v), v)
        } catch (t: Throwable) {
            Log.w(TAG, "boost failed", t)
        }
    }

    /** 📺 -> 🎵. */
    fun syncFromDvc(ctx: Context, route: HrOut, dvcStep: Int, maxDvc: Int) {
        if (!allowed(route)) return
        try {
            val am = audio(ctx)
            val maxSys = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val targetSys = ((dvcStep.toFloat() / maxDvc.coerceAtLeast(1)) * maxSys).roundToInt().coerceIn(0, maxSys)
            if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == targetSys) return
            lastWrittenSysVol = targetSys
            lastSetTimeMs = SystemClock.elapsedRealtime()
            am.setStreamVolume(AudioManager.STREAM_MUSIC, targetSys, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "syncFromDvc failed", t)
        }
    }

    fun restore(ctx: Context) {
        syncedRoute = null
    }

    /** 🎵 -> 📺. Обратной записи в STREAM_MUSIC здесь нет. */
    fun startSync(ctx: Context, active: () -> Boolean, onSysVolumeChanged: (Int, Int) -> Unit) {
        onSys = onSysVolumeChanged
        if (rcv != null) return
        val app = ctx.applicationContext
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1) != AudioManager.STREAM_MUSIC) return
                val v = i.getIntExtra("android.media.EXTRA_VOLUME_STREAM_VALUE", -1)
                if (v < 0 || !active()) return
                // Эхо нашей собственной записи.
                if (SystemClock.elapsedRealtime() - lastSetTimeMs < IGNORE_MS && v == lastWrittenSysVol) return
                try {
                    onSys?.invoke(toDvc(audio(c), v), v)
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
        onSys = null
        val r = rcv ?: return
        rcv = null
        try { ctx.applicationContext.unregisterReceiver(r) } catch (_: Throwable) {}
    }

    /** Один раз при запуске сервиса: вернуть уровень, поднятый прошлой версией, и очистить записи. */
    fun restoreLeftovers(ctx: Context, route: HrOut) {
        syncedRoute = null
        try {
            val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val saved = prefs.getInt(KEY_SAVED, -1)
            if (saved >= 0) {
                val am = audio(ctx)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                if (am.getStreamVolume(AudioManager.STREAM_MUSIC) == prefs.getInt(KEY_SET, max)) {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, saved.coerceIn(0, max), 0)
                }
            }
            prefs.edit().clear().commit()
        } catch (t: Throwable) {
            Log.w(TAG, "restore failed", t)
        }
    }

    private fun audio(ctx: Context) = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private fun toDvc(am: AudioManager, v: Int): Int {
        val maxSys = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return ((v.toFloat() / maxSys.coerceAtLeast(1)) * DvcProcessor.MAX_STEP).roundToInt().coerceIn(0, DvcProcessor.MAX_STEP)
    }
}
