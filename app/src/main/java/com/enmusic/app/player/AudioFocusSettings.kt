package com.enmusic.app.player

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Настройки аудиофокуса (по образцу Poweramp).
 *
 * ignoreFocus: не прерываться при потере фокуса (другие приложения, игры, TikTok). Звонок всё равно ставит на паузу.
 * noDucking: игнорировать AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK, уведомления и игры не приглушают музыку.
 */
object AudioFocusSettings {
    private const val KEY_IGNORE = "af_ignore_focus"
    private const val KEY_NODUCK = "af_no_ducking"

    var ignoreFocus by mutableStateOf(false)
        private set
    var noDucking by mutableStateOf(false)
        private set

    /** Сервис подписывается, чтобы применить изменение к работающему плееру. */
    @Volatile
    internal var onChanged: (() -> Unit)? = null

    private var prefs: SharedPreferences? = null

    /** true: фокусом занимается собственный контроллер, ExoPlayer получает handleAudioFocus = false. */
    val customFocus: Boolean
        get() = ignoreFocus || noDucking

    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("enmusic_fx", Context.MODE_PRIVATE)
        prefs = p
        ignoreFocus = p.getBoolean(KEY_IGNORE, false)
        noDucking = p.getBoolean(KEY_NODUCK, false)
    }

    fun applyIgnoreFocus(on: Boolean) {
        if (on == ignoreFocus) return
        ignoreFocus = on
        prefs?.edit()?.putBoolean(KEY_IGNORE, on)?.apply()
        onChanged?.invoke()
    }

    fun applyNoDucking(on: Boolean) {
        if (on == noDucking) return
        noDucking = on
        prefs?.edit()?.putBoolean(KEY_NODUCK, on)?.apply()
        onChanged?.invoke()
    }
}
