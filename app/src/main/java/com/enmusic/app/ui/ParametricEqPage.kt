package com.enmusic.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.enmusic.app.player.HiRes
import com.enmusic.app.player.PeqBand
import com.enmusic.app.player.PeqType
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

private val IcPeqTune = listOf("M5 4v16M12 4v16M19 4v16M3 9h4M10 14h4M17 8h4")
private val IcPeqReset = listOf("M4 12a8 8 0 1 0 3-6.2M4 4v4h4")

private const val PEQ_F_MIN = 20f
private const val PEQ_F_MAX = 20000f
private const val PEQ_Q_MIN = 0.2f
private const val PEQ_Q_MAX = 10f
private const val PEQ_Q_DEFAULT = 1.41f
private const val PEQ_PRE_MIN = -12f
private const val PEQ_PRE_MAX = 6f
private const val PEQ_GAIN_MAX = 15f

private val PEQ_TYPES = listOf(
    PeqType.PEAKING to "Peak",
    PeqType.LOW_SHELF to "Low Shelf",
    PeqType.HIGH_SHELF to "High Shelf"
)

private fun peqDb(db: Float): String =
    if (abs(db) < 0.05f) "0,0 дБ" else String.format(Locale.US, "%+.1f", db).replace('.', ',') + " дБ"

private fun peqFreq(hz: Float): String {
    if (hz < 1000f) return "${hz.roundToInt()} Гц"
    val k = String.format(Locale.US, "%.2f", hz / 1000f).trimEnd('0').trimEnd('.').replace('.', ',')
    return "$k кГц"
}

private fun peqQ(q: Float): String = String.format(Locale.US, "%.2f", q).replace('.', ',')

/** Частота на ползунке: логарифмическая шкала 20…20000 Гц. */
private fun peqFreqToFrac(f: Float): Float =
    (ln(f.coerceIn(PEQ_F_MIN, PEQ_F_MAX) / PEQ_F_MIN) / ln(PEQ_F_MAX / PEQ_F_MIN)).coerceIn(0f, 1f)

private fun peqFracToFreq(x: Float): Float {
    val raw = PEQ_F_MIN * (PEQ_F_MAX / PEQ_F_MIN).pow(x.coerceIn(0f, 1f))
    // Шаг растёт вместе с частотой: удобно попадать и в 60 Гц, и в 12 кГц.
    val r = when {
        raw < 100f -> raw.roundToInt().toFloat()
        raw < 1000f -> (raw / 5f).roundToInt() * 5f
        raw < 10000f -> (raw / 50f).roundToInt() * 50f
        else -> (raw / 100f).roundToInt() * 100f
    }
    return r.coerceIn(PEQ_F_MIN, PEQ_F_MAX)
}

/** Q на ползунке: логарифмическая шкала 0,2…10, чтобы 1,41 был около середины. */
private fun peqQToFrac(q: Float): Float =
    (ln(q.coerceIn(PEQ_Q_MIN, PEQ_Q_MAX) / PEQ_Q_MIN) / ln(PEQ_Q_MAX / PEQ_Q_MIN)).coerceIn(0f, 1f)

private fun peqFracToQ(x: Float): Float {
    val raw = PEQ_Q_MIN * (PEQ_Q_MAX / PEQ_Q_MIN).pow(x.coerceIn(0f, 1f))
    return (Math.round(raw * 20f) / 20f).coerceIn(PEQ_Q_MIN, PEQ_Q_MAX)
}

/** Правит одну полосу; значения всегда берутся из текущего состояния HiRes. */
private fun peqEdit(i: Int, f: (PeqBand) -> PeqBand) {
    val l = HiRes.peqBands.toMutableList()
    if (i !in l.indices) return
    l[i] = f(l[i])
    HiRes.applyPeqBands(l)
}

@Composable
fun ParametricEqPage() {
    var sel by remember { mutableIntStateOf(0) }
    val bands = HiRes.peqBands
    val idx = sel.coerceIn(0, (bands.size - 1).coerceAtLeast(0))
    val band = bands.getOrNull(idx)

    HrSubPage("Параметрический EQ") {
        Column {
            SetGroup {
                SetRow(
                    IcPeqTune,
                    "Включить PEQ",
                    null,
                    trailing = { EnSwitch(HiRes.peqEnabled) }
                ) { HiRes.applyPeqEnabled(!HiRes.peqEnabled) }
            }

            EqHeader("Предусиление", peqDb(HiRes.peqPreampDb))
            SetGroup(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                val span = PEQ_PRE_MAX - PEQ_PRE_MIN
                LineSlider(
                    frac = ((HiRes.peqPreampDb - PEQ_PRE_MIN) / span).coerceIn(0f, 1f),
                    fillFrom = -PEQ_PRE_MIN / span,
                    onFrac = { f -> HiRes.applyPeqPreamp((((f * span + PEQ_PRE_MIN) * 2f).roundToInt()) / 2f) },
                    onDoubleTap = { HiRes.applyPeqPreamp(0f) }
                )
            }

            if (band != null) {
                EqHeader("Полосы")
                Column(
                    Modifier.padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    bands.mapIndexed { i, b ->
                        HrOpt(peqFreq(b.freqHz), i == idx) { sel = i }
                    }.chunked(4).forEach { row -> HrChipRow(row, pad = 4 - row.size) }
                }

                EqHeader("Полоса ${idx + 1}")
                SetGroup {
                    SetRow(
                        IcPeqTune,
                        "Полоса включена",
                        null,
                        trailing = { EnSwitch(band.enabled) }
                    ) { peqEdit(idx) { it.copy(enabled = !it.enabled) } }
                }

                EqHeader("Тип фильтра")
                Column(Modifier.padding(horizontal = 16.dp)) {
                    HrChipRow(
                        PEQ_TYPES.map { (t, label) ->
                            HrOpt(label, band.type == t) { peqEdit(idx) { it.copy(type = t) } }
                        }
                    )
                }

                EqHeader("Частота", peqFreq(band.freqHz))
                SetGroup(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    LineSlider(
                        frac = peqFreqToFrac(band.freqHz),
                        fillFrom = 0f,
                        onFrac = { f -> peqEdit(idx) { it.copy(freqHz = peqFracToFreq(f)) } }
                    )
                }

                EqHeader("Усиление", peqDb(band.gainDb))
                SetGroup(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    LineSlider(
                        frac = ((band.gainDb + PEQ_GAIN_MAX) / (2f * PEQ_GAIN_MAX)).coerceIn(0f, 1f),
                        fillFrom = 0.5f,
                        onFrac = { f ->
                            val v = (((f * 2f * PEQ_GAIN_MAX - PEQ_GAIN_MAX) * 2f).roundToInt()) / 2f
                            peqEdit(idx) { it.copy(gainDb = v) }
                        },
                        onDoubleTap = { peqEdit(idx) { it.copy(gainDb = 0f) } }
                    )
                }

                EqHeader("Q-фактор", peqQ(band.q))
                SetGroup(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    LineSlider(
                        frac = peqQToFrac(band.q),
                        fillFrom = 0f,
                        onFrac = { f -> peqEdit(idx) { it.copy(q = peqFracToQ(f)) } },
                        onDoubleTap = { peqEdit(idx) { it.copy(q = PEQ_Q_DEFAULT) } }
                    )
                }
            }

            SetGroup {
                SetRow(
                    IcPeqReset,
                    "Сбросить полосы",
                    null,
                    trailing = { }
                ) {
                    HiRes.applyPeqBands(HiRes.peqBands.map { it.copy(gainDb = 0f) })
                    HiRes.applyPeqPreamp(0f)
                }
            }
        }
    }
}
