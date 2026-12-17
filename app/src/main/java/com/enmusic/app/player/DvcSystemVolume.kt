package com.enmusic.app.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Синхронизация ползунков 🎵 (STREAM_MUSIC) и 📺 (DVC) на Speaker / AUX / USB.
 * STREAM_MUSIC даёт грубый уровень (деление не ниже нужного), DvcProcessor убирает лишнее цифровым ослаблением trimDb,
 * поэтому все 100 шагов 📺 слышны и на крупной системной шкале.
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

    /** Цифровое ослабление (<= 0 дБ) между соседними делениями 🎵. */
    @Volatile
    var trimDb = 0.0
        private set

    private fun position(step: Int, maxDvc: Int, maxSys: Int): Double =
        step.toDouble() * maxSys / maxDvc.coerceAtLeast(1)

    /** Ближайшее деление не ниже позиции: trim только ослабляет. */
    private fun sysFor(pos: Double, maxSys: Int): Int = ceil(pos - 1e-6).toInt().coerceIn(0, maxSys)

    private fun trimFor(am: AudioManager, route: HrOut, pos: Double, sys: Int): Double {
        val frac = sys - pos
        if (Build.VERSION.SDK_INT < 28 || sys <= 0 || frac <= 1e-6) return 0.0
        return try {
            val type = when (route) {
                HrOut.AUX -> AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                HrOut.USB -> AudioDeviceInfo.TYPE_USB_HEADSET
                else -> AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            // Ширина деления в дБ. У деления 1 нижнего соседа со звуком нет, берём соседнее сверху.
            val hi = sys.coerceAtLeast(2)
            val width = am.getStreamVolumeDb(AudioManager.STREAM_MUSIC, hi, type) -
                am.getStreamVolumeDb(AudioManager.STREAM_MUSIC, hi - 1, type)
            if (width.isFinite()) -frac * width.toDouble().coerceIn(0.0, 12.0) else 0.0
        } catch (t: Throwable) {
            0.0
        }
    }

    /** true: 🎵 уже соответствует текущему шагу 📺, точное положение сохраняется. */
    private fun keepsStep(am: AudioManager, route: HrOut, v: Int): Boolean {
        val maxSys = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val pos = position(HiRes.dvcStep, DvcProcessor.MAX_STEP, maxSys)
        if (sysFor(pos, maxSys) != v) return false
        trimDb = trimFor(am, route, pos, v)
        return true
    }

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
            // При совпадении шаг остаётся прежним, иначе 📺 берёт положение 🎵.
            val keep = keepsStep(am, route, v)
            if (!keep) trimDb = 0.0
            val step = if (keep) HiRes.dvcStep else toDvc(am, v)
            onSys?.invoke(step, v)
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
            val pos = position(dvcStep, maxDvc, maxSys)
            val targetSys = sysFor(pos, maxSys)
            trimDb = trimFor(am, route, pos, targetSys)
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
                    // Положение 🎵 выбрал пользователь: trim больше не нужен.
                    trimDb = 0.0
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
