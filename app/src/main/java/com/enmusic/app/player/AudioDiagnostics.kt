package com.enmusic.app.player

import androidx.media3.common.C

const val DIAG_UNKNOWN = "Unknown"

data class DiagRow(val label: String, val value: String)

data class DiagSection(val title: String, val rows: List<DiagRow>)

/**
 * Сырые данные диагностики. Значение по умолчанию (null, 0, пусто) означает «не получено» и выводится как Unknown.
 * Запрошенное (requested*, selectedDriver), заявленное устройством (declared*) и открытое (stream*) не смешиваются.
 */
data class DiagInput(
    // Device Capabilities: только то, что сообщил Android.
    val device: String = "",
    val routeEstimated: Boolean = false,
    val declaredEncodings: List<Int> = emptyList(),
    val declaredRates: List<Int> = emptyList(),
    /** null: система не умеет ответить (ниже Android 14 или сбой запроса). */
    val mixerBitPerfectSupported: Boolean? = null,
    // Audio Stream.
    val selectedDriver: String = "",
    val activeDriver: String = "",
    val file: String = "",
    val fileRate: Int = 0,
    val requestedDepth: String = "",
    val requestedRate: String = "",
    val streamRate: Int = 0,
    val streamEncoding: Int = 0,
    val channels: Int = 0,
    val bufferFrames: Int = 0,
    val underruns: Int? = null,
    // DSP Engine.
    val precision: String = "",
    val processors: List<String>? = null,
    val resampler: String = "",
    val dither: String = "",
    // Hardware Output.
    val streamRoute: String = "",
    val halRate: Int = 0,
    val hwSource: String = "",
    val halEncoding: Int = 0,
    val usbMixerRate: Int = 0,
    val btCodec: String? = null,
    val bitPerfect: String = ""
)

private fun rateText(hz: Int): String = when {
    hz <= 0 -> DIAG_UNKNOWN
    hz % 1000 == 0 -> "${hz / 1000} kHz"
    else -> "${hz / 1000.0} kHz"
}

private fun pcmName(enc: Int): String = when (enc) {
    C.ENCODING_PCM_16BIT -> "PCM16"
    C.ENCODING_PCM_24BIT -> "PCM24"
    C.ENCODING_PCM_32BIT -> "PCM32 int"
    C.ENCODING_PCM_FLOAT -> "Float32"
    else -> DIAG_UNKNOWN
}

fun buildDiagnostics(i: DiagInput): List<DiagSection> {
    fun row(label: String, value: String) = DiagRow(label, value.ifBlank { DIAG_UNKNOWN })
    val formats = i.declaredEncodings.distinct().map { pcmName(it) }.filter { it != DIAG_UNKNOWN }
    val rates = i.declaredRates.filter { it > 0 }.distinct().sorted().joinToString(" · ") { rateText(it) }
    val open = i.streamRate > 0

    return listOf(
        DiagSection(
            "Device Capabilities",
            listOf(
                row("Device", if (i.device.isNotBlank() && i.routeEstimated) "${i.device} (estimated)" else i.device),
                row("PCM formats", formats.joinToString(" · ")),
                row("Sample rates", rates),
                row(
                    "Bit-Perfect mixer",
                    when (i.mixerBitPerfectSupported) {
                        true -> "Supported"
                        false -> "Not reported"
                        null -> DIAG_UNKNOWN
                    }
                )
            )
        ),
        DiagSection(
            "Audio Stream",
            listOf(
                row("Driver (selected)", i.selectedDriver),
                row("Driver (active)", if (open) i.activeDriver else ""),
                row("File", i.file),
                row("File rate (decoder)", rateText(i.fileRate)),
                row("Requested depth", i.requestedDepth),
                row("Requested rate", i.requestedRate),
                row("Stream rate", rateText(i.streamRate)),
                row("Stream format", if (open) pcmName(i.streamEncoding) else ""),
                row("Channels", if (open && i.channels > 0) i.channels.toString() else ""),
                row("Buffer", if (open && i.bufferFrames > 0) "${i.bufferFrames} frames" else ""),
                row("Underruns", if (open) i.underruns?.toString().orEmpty() else "")
            )
        ),
        DiagSection(
            "DSP Engine",
            listOf(
                row("Precision", i.precision),
                row("Processors", i.processors?.let { p -> p.joinToString(" · ").ifBlank { "None" } }.orEmpty()),
                row("Resampler (app)", i.resampler),
                row("Dither", i.dither)
            )
        ),
        DiagSection(
            "Hardware Output",
            listOfNotNull(
                row("Stream route", if (open) i.streamRoute else ""),
                row("HAL rate", rateText(i.halRate)),
                row(
                    "HAL source",
                    when (i.hwSource) {
                        "AAudio API34" -> "AAudio API 34+"
                        "property" -> "Android output property (системный микшер)"
                        "mixRate" -> "USB mixer"
                        else -> DIAG_UNKNOWN
                    }
                ),
                row("HAL format", pcmName(i.halEncoding)),
                if (i.usbMixerRate > 0) row("USB mixer rate", rateText(i.usbMixerRate)) else null,
                i.btCodec?.let { row("BT codec", it) },
                row("Bit-Perfect", i.bitPerfect)
            )
        )
    )
}

fun diagnosticsText(sections: List<DiagSection>): String = sections.joinToString("\n\n") { s ->
    "[${s.title}]\n" + s.rows.joinToString("\n") { "${it.label}: ${it.value}" }
}
