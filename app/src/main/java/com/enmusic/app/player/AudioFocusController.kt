package com.enmusic.app.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.Player

/**
 * Собственное управление аудиофокусом, когда включено «Не прерываться при потере фокуса» или «Без понижения громкости».
 * В этом режиме ExoPlayer работает с handleAudioFocus = false, а фокус запрашивает и обрабатывает этот класс.
 *
 * Правила:
 * - CAN_DUCK: при noDucking ничего не делаем, иначе громкость плеера падает до DUCK_VOLUME и возвращается по GAIN.
 * - LOSS_TRANSIENT / LOSS во время звонка (режим аудио IN_CALL / RINGTONE / IN_COMMUNICATION): пауза, после звонка возобновление.
 * - LOSS_TRANSIENT / LOSS без звонка: при ignoreFocus продолжаем играть, иначе пауза.
 *   Кратковременная потеря возобновляется по GAIN, полная (LOSS) нет.
 * - Звонок отслеживается по режиму AudioManager (OnModeChangedListener на Android 12+, опрос на более старых),
 *   потому что без фокуса система уже не сообщает нам о звонке. Разрешение READ_PHONE_STATE не нужно.
 * Все вызовы идут на главном потоке (плеер создан на нём же).
 */
internal class AudioFocusController(
    ctx: Context,
    private val player: () -> Player?
) {
    private val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())

    private var enabled = false
    private var request: AudioFocusRequest? = null
    private var hasFocus = false

    // Паузу поставили мы: ждём GAIN (resumeOnGain) или конец звонка (resumeOnCallEnd).
    private var resumeOnGain = false
    private var resumeOnCallEnd = false
    private var ducked = false

    private val listener = AudioManager.OnAudioFocusChangeListener { change -> onFocusChange(change) }

    private val modeListener: AudioManager.OnModeChangedListener? =
        if (Build.VERSION.SDK_INT >= 31) AudioManager.OnModeChangedListener { checkCall() } else null

    private val poll = object : Runnable {
        override fun run() {
            checkCall()
            if (enabled) handler.postDelayed(this, POLL_MS)
        }
    }

    /** Включает или выключает контроллер. Выключение возвращает громкость и отдаёт фокус. */
    fun setEnabled(on: Boolean) {
        if (on == enabled) return
        enabled = on
        if (on) {
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    am.addOnModeChangedListener({ r -> handler.post(r) }, modeListener!!)
                } catch (t: Throwable) {
                    Log.w(TAG, "mode listener failed", t)
                }
            } else {
                handler.removeCallbacks(poll)
                handler.postDelayed(poll, POLL_MS)
            }
            val p = player()
            if (p != null && p.playWhenReady) requestFocus()
        } else {
            if (Build.VERSION.SDK_INT >= 31) {
                try {
                    am.removeOnModeChangedListener(modeListener!!)
                } catch (_: Throwable) {
                }
            }
            handler.removeCallbacks(poll)
            unduck()
            resumeOnGain = false
            resumeOnCallEnd = false
            abandonFocus()
        }
    }

    /** Вызывается из Player.Listener.onPlayWhenReadyChanged. */
    fun onPlayWhenReadyChanged(playWhenReady: Boolean) {
        if (!enabled) return
        if (playWhenReady) {
            // Пользователь сам нажал play: ожидание возврата фокуса и конца звонка отменяется.
            resumeOnGain = false
            resumeOnCallEnd = false
            requestFocus()
        } else if (!resumeOnGain && !resumeOnCallEnd) {
            unduck()
            abandonFocus()
        }
    }

    fun release() {
        setEnabled(false)
    }

    private fun callActive(): Boolean {
        val m = am.mode
        return m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_RINGTONE || m == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun checkCall() {
        if (!enabled) return
        val p = player() ?: return
        if (callActive()) {
            if (p.playWhenReady) {
                resumeOnCallEnd = true
                p.pause()
            }
        } else if (resumeOnCallEnd) {
            resumeOnCallEnd = false
            resumeOnGain = false
            p.play()
        }
    }

    private fun onFocusChange(change: Int) {
        if (!enabled) return
        val p = player() ?: return
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasFocus = true
                unduck()
                if (resumeOnGain && !callActive()) {
                    resumeOnGain = false
                    p.play()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (!AudioFocusSettings.noDucking && p.playWhenReady) {
                    ducked = true
                    p.volume = DUCK_VOLUME
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> onLoss(p, permanent = false)
            AudioManager.AUDIOFOCUS_LOSS -> onLoss(p, permanent = true)
        }
    }

    private fun onLoss(p: Player, permanent: Boolean) {
        if (permanent) hasFocus = false
        if (callActive()) {
            if (p.playWhenReady) {
                resumeOnCallEnd = true
                p.pause()
            }
            return
        }
        if (AudioFocusSettings.ignoreFocus) return
        if (p.playWhenReady) {
            // Обычный режим: кратковременную потерю запоминаем и возобновляем по GAIN, полную нет.
            resumeOnGain = !permanent
            p.pause()
        }
    }

    private fun unduck() {
        if (!ducked) return
        ducked = false
        player()?.volume = 1f
    }

    private fun requestFocus() {
        if (hasFocus) return
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val r = request ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(listener, handler)
                .setWillPauseWhenDucked(false)
                .build()
            request = r
            hasFocus = am.requestAudioFocus(r) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (t: Throwable) {
            Log.w(TAG, "requestFocus failed", t)
        }
    }

    private fun abandonFocus() {
        val r = request
        hasFocus = false
        if (r != null) {
            try {
                am.abandonAudioFocusRequest(r)
            } catch (t: Throwable) {
                Log.w(TAG, "abandonFocus failed", t)
            }
        }
        request = null
    }

    private companion object {
        const val TAG = "AudioFocusController"
        const val POLL_MS = 700L
        const val DUCK_VOLUME = 0.2f
    }
}
