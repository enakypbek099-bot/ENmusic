package com.enmusic.app.player

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class FxGroup(val key: String, val title: String) {
    FX("fx", "Эффекты"),
    EQ("eq", "Эквалайзер"),
    VC("vc", "Коррекция громкости"),
    HR("hr", "Hi-Res движок")
}

data class FxState(
    val vc: Boolean = false,
    val hr: Boolean = false,
    /** «Пространственный звук»: расширяет стереодорожку. */
    val spatialAudio: Boolean = false,
    /**
     * «Dolby Atmos»: системный Dolby / Spatializer, а если его нет, то пресет Dolby-style Music.
     * Пока Hi-Res включён, значение всегда false (см. AudioFx.normalize).
     */
    val dolbyAtmos: Boolean = false,
    val tx: Float = 0f,
    val ty: Float = 0f,
    val bal: Int = 0,
    val mono: Boolean = false,
    val vol: Int = 0,
    val tl: Float = 0f,
    val th: Float = 0f,
    val rvOn: Boolean = false,
    val size: Float = 50f,
    val decay: Float = 2f,
    val pre: Float = 20f,
    val width: Float = 100f,
    val tone: Float = 0f,
    val mix: Float = 25f,
    val virt: Float = 0f,
    val gain: Float = 0f,
    val sp: Float = 0f,
    val vo: Float = 0f,
    val vocal: Float = 1f,
    /** Эквалайзер наушников: включён ли, режим (0 рекомендованный, 1 пользовательский), пресет и три зоны в дБ. */
    val hpOn: Boolean = false,
    val hpMode: Int = 0,
    val hpPreset: String = "pods3",
    val hpLo: Float = 0f,
    val hpMid: Float = 0f,
    val hpHi: Float = 0f,
    /** Сейчас подключены наушники (не сохраняется). */
    val hpHere: Boolean = false
) {
    /** Обычный эквалайзер работает только пока пользователь сам что-то изменил на его странице. */
    val eqUser: Boolean
        get() = tx != 0f || ty != 0f || bal != 0 || mono || vol != 0 || tl != 0f || th != 0f

    /** Системному Dolby / Spatializer разрешено работать только без Hi-Res. */
    val dolbyActive: Boolean
        get() = dolbyAtmos && !hr

    /** Эквалайзер наушников действует только пока наушники подключены. */
    val hpLive: Boolean
        get() = hpOn && hpHere

    val eqActive: Boolean
        get() = eqUser || hpOn

    fun persisted(): List<Any> =
        listOf(vc, hr, spatialAudio, dolbyAtmos, rvOn, size, decay, pre, width, tone, mix, virt, gain, sp, vo, hpOn, hpMode, hpPreset, hpLo, hpMid, hpHi)
}

object AudioFx {
    var state by mutableStateOf(FxState())
        private set

    private var prefs: SharedPreferences? = null
    private var engine: FxEngine? = null
    private var appCtx: Context? = null
    private val ui = Handler(Looper.getMainLooper())

    /** Запись настроек откладывается: при движении точек пальцем она не должна выполняться на каждом кадре. */
    private val saveRun = Runnable {
        val p = prefs
        if (p != null) save(p, state)
    }

    private const val SAVE_DELAY_MS = 400L
    private const val KEY_DOLBY_BEFORE_HR = "dolby_before_hr"

    /** Записать отложенные настройки сейчас. */
    fun flush() {
        if (prefs == null) return
        ui.removeCallbacks(saveRun)
        saveRun.run()
    }

    /** Значение «Dolby Atmos» до включения Hi-Res. null: Hi-Res не менял тумблер. Хранится в настройках. */
    private var dolbyBeforeHr: Boolean? = null

    /**
     * Жёсткое правило Hi-Res и Dolby Atmos:
     * Hi-Res включается: прежнее значение запоминается, dolbyAtmos становится false.
     * Hi-Res включён: dolbyAtmos остаётся false, любая попытка включить его отбрасывается.
     * Hi-Res выключается: dolbyAtmos возвращается к запомненному значению.
     */
    private fun normalize(old: FxState, n: FxState): FxState {
        val p = prefs
        return when {
            n.hr && !old.hr -> {
                dolbyBeforeHr = n.dolbyAtmos
                p?.edit()?.putBoolean(KEY_DOLBY_BEFORE_HR, n.dolbyAtmos)?.apply()
                n.copy(dolbyAtmos = false)
            }
            n.hr -> if (n.dolbyAtmos) n.copy(dolbyAtmos = false) else n
            old.hr -> {
                val back = dolbyBeforeHr ?: false
                dolbyBeforeHr = null
                p?.edit()?.remove(KEY_DOLBY_BEFORE_HR)?.apply()
                n.copy(dolbyAtmos = back)
            }
            else -> n
        }
    }

    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences("enmusic_fx", Context.MODE_PRIVATE)
        prefs = p
        p.edit().remove("eq_on").apply()
        state = load(p)
        dolbyBeforeHr = if (p.contains(KEY_DOLBY_BEFORE_HR)) p.getBoolean(KEY_DOLBY_BEFORE_HR, false) else null
        if (state.hr && state.dolbyAtmos) {
            // Старые настройки: Hi-Res и Dolby Atmos были включены вместе. Dolby запоминается и отключается.
            if (dolbyBeforeHr == null) dolbyBeforeHr = true
            p.edit().putBoolean(KEY_DOLBY_BEFORE_HR, dolbyBeforeHr == true).putBoolean("dolby_atmos", false).apply()
            state = state.copy(dolbyAtmos = false)
        }
        resolve(p)
        appCtx = ctx.applicationContext
        refreshHeadphones()
        try {
            ctx.applicationContext.getSystemService(AudioManager::class.java)?.registerAudioDeviceCallback(
                object : AudioDeviceCallback() {
                    override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                        refreshHeadphones()
                    }

                    override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                        refreshHeadphones()
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } catch (t: Throwable) {
        }
    }

    /** Наушники подключены: есть Bluetooth или проводное устройство, это не колонка и не автомобиль. */
    private fun refreshHeadphones() {
        val c = appCtx ?: return
        val d = AudioRoute.detect(c)
        val hp = d != null && !d.spkr && !d.car
        if (state.hpHere != hp) update { it.copy(hpHere = hp) }
    }

    /**
     * Приёмник состояния для внутренней Float DSP-цепочки (баланс, ширина, эквалайзер наушников).
     * Работает независимо от FxEngine: тот не запускается при Direct32 и Bit-Perfect.
     */
    private var dspHook: ((FxState) -> Unit)? = null

    fun attachDsp(h: ((FxState) -> Unit)?) {
        dspHook = h
        h?.invoke(state)
    }

    fun attach(e: FxEngine?) {
        engine = e
        if (e == null) flush()
        e?.apply(state)
    }

    fun update(f: (FxState) -> FxState) {
        val old = state
        val n = normalize(old, f(old))
        if (n == old) return
        state = n
        if (prefs != null && n.persisted() != old.persisted()) {
            ui.removeCallbacks(saveRun)
            ui.postDelayed(saveRun, SAVE_DELAY_MS)
        }
        engine?.apply(n)
        dspHook?.invoke(n)
        if (old.hr != n.hr) HiRes.onMaster(n.hr)
    }

    fun isOn(g: FxGroup, s: FxState = state): Boolean = when (g) {
        FxGroup.VC -> s.vc
        FxGroup.HR -> s.hr
        FxGroup.EQ -> s.eqActive
        FxGroup.FX -> s.rvOn || s.sp != 0f || s.vo != 0f
    }

    /** Тихо выключает эквалайзер наушников, без вопросов. */
    fun hpOff() {
        update { it.copy(hpOn = false) }
    }

    /** Сбрасывает обычный эквалайзер: вместе с эквалайзером наушников он не работает. */
    fun clearUserEq() {
        update { it.copy(tx = 0f, ty = 0f, bal = 0, mono = false, vol = 0, tl = 0f, th = 0f) }
    }

    fun turnOff(g: FxGroup) {
        update {
            when (g) {
                FxGroup.VC -> it.copy(vc = false)
                FxGroup.HR -> it.copy(hr = false)
                FxGroup.EQ -> it.copy(tx = 0f, ty = 0f, bal = 0, mono = false, vol = 0, tl = 0f, th = 0f, hpOn = false)
                FxGroup.FX -> it.copy(rvOn = false, sp = 0f, vo = 0f)
            }
        }
    }

    fun mark(g: FxGroup) {
        prefs?.edit()?.putString("exl", g.key)?.apply()
    }

    private fun resolve(p: SharedPreferences) {
        if (state.hpOn && state.eqUser) clearUserEq()
        // скорость звука с эквалайзером наушников не мешает друг другу
        val on = FxGroup.entries.filter { g ->
            if (g == FxGroup.FX) state.rvOn || state.vo != 0f || (state.sp != 0f && !state.hpOn) else isOn(g)
        }
        if (on.size > 1) {
            val last = p.getString("exl", null)
            val keep = on.firstOrNull { it.key == last } ?: on[0]
            on.forEach { if (it != keep) turnOff(it) }
        }
    }

    private fun load(p: SharedPreferences): FxState {
        val d = FxState()
        return d.copy(
            vc = p.getBoolean("vc", d.vc),
            hr = p.getBoolean("hr", d.hr),
            spatialAudio = p.getBoolean("spatial_audio", d.spatialAudio),
            dolbyAtmos = p.getBoolean("dolby_atmos", d.dolbyAtmos),
            rvOn = p.getBoolean("rv_on", d.rvOn),
            size = p.getFloat("rv_size", d.size).coerceIn(0f, 100f),
            decay = p.getFloat("rv_decay", d.decay).coerceIn(0.2f, 10f),
            pre = p.getFloat("rv_pre", d.pre).coerceIn(0f, 200f),
            width = p.getFloat("rv_width", d.width).coerceIn(0f, 100f),
            tone = p.getFloat("rv_tone", d.tone).coerceIn(-100f, 100f),
            mix = p.getFloat("rv_mix", d.mix).coerceIn(0f, 100f),
            virt = p.getFloat("rv_virt", d.virt).coerceIn(0f, 100f),
            gain = p.getFloat("rv_gain", d.gain).coerceIn(-12f, 12f),
            sp = p.getFloat("fx_sp", d.sp).coerceIn(-3f, 3f),
            vo = p.getFloat("fx_vo", d.vo).coerceIn(-10f, 10f),
            hpOn = p.getBoolean("hp_on", d.hpOn),
            hpMode = p.getInt("hp_mode", d.hpMode).coerceIn(0, 1),
            hpPreset = p.getString("hp_preset", d.hpPreset) ?: d.hpPreset,
            hpLo = p.getFloat("hp_lo", d.hpLo).coerceIn(-12f, 12f),
            hpMid = p.getFloat("hp_mid", d.hpMid).coerceIn(-12f, 12f),
            hpHi = p.getFloat("hp_hi", d.hpHi).coerceIn(-12f, 12f)
        )
    }

    private fun save(p: SharedPreferences, s: FxState) {
        p.edit()
            .putBoolean("vc", s.vc)
            .putBoolean("hr", s.hr)
            .putBoolean("spatial_audio", s.spatialAudio)
            .putBoolean("dolby_atmos", s.dolbyAtmos)
            .putBoolean("rv_on", s.rvOn)
            .putFloat("rv_size", s.size)
            .putFloat("rv_decay", s.decay)
            .putFloat("rv_pre", s.pre)
            .putFloat("rv_width", s.width)
            .putFloat("rv_tone", s.tone)
            .putFloat("rv_mix", s.mix)
            .putFloat("rv_virt", s.virt)
            .putFloat("rv_gain", s.gain)
            .putFloat("fx_sp", s.sp)
            .putFloat("fx_vo", s.vo)
            .putBoolean("hp_on", s.hpOn)
            .putInt("hp_mode", s.hpMode)
            .putString("hp_preset", s.hpPreset)
            .putFloat("hp_lo", s.hpLo)
            .putFloat("hp_mid", s.hpMid)
            .putFloat("hp_hi", s.hpHi)
            .apply()
    }
}
