package com.enmusic.app.player

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.util.Log

/** Один alt setting воспроизведения. Пустой rates: частоты прочитать не удалось. */
data class UsbDacFormat(
    val interfaceNumber: Int,
    val altSetting: Int,
    val channels: Int,
    val subslotBytes: Int,
    val bitDepth: Int,
    val sampleRates: List<Int>
)

data class UsbDacInfo(
    val deviceName: String,
    val productName: String?,
    val uacVersion: Int,
    val formats: List<UsbDacFormat>
) {
    val sampleRates: List<Int> get() = formats.flatMap { it.sampleRates }.distinct().sorted()
    val bitDepths: List<Int> get() = formats.map { it.bitDepth }.distinct().sorted()
    val ratesComplete: Boolean get() = formats.all { it.sampleRates.isNotEmpty() }
}

/**
 * UAC 1.0: частоты берутся из дескриптора (bSamFreqType, tSamFreq).
 * UAC 2.0: частот в дескрипторе нет, они читаются у источника тактов запросом GET RANGE.
 * Разрешение на USB вызывающий получает заранее. detect() вызывается в фоновом потоке.
 */
class UsbDacDetector(context: Context) {

    private val manager = context.applicationContext.getSystemService(Context.USB_SERVICE) as UsbManager
    private val cache = HashMap<String, UsbDacInfo>()

    fun audioDevices(): List<UsbDevice> = manager.deviceList.values.filter { d ->
        (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
    }

    /**
     * allowClaim: если драйвер ядра блокирует запрос, временно захватывается интерфейс AudioControl.
     * Это прерывает звук, поэтому вызывать при остановленном воспроизведении.
     */
    @Synchronized
    fun detect(device: UsbDevice, allowClaim: Boolean = true): UsbDacInfo? {
        cache[device.deviceName]?.let { return it }
        if (!manager.hasPermission(device)) return null
        val connection = manager.openDevice(device) ?: return null
        return try {
            val raw = connection.rawDescriptors ?: return null
            val info = parse(device, connection, raw, allowClaim)
            if (info != null && info.ratesComplete) cache[device.deviceName] = info
            info
        } catch (e: Exception) {
            Log.w(TAG, "Ошибка чтения USB-дескрипторов", e)
            null
        } finally {
            connection.close()
        }
    }

    @Synchronized
    fun clear() = cache.clear()

    private class Alt(val number: Int, val setting: Int, val protocol: Int, val acNumber: Int) {
        var terminal = 0
        var pcm = false
        var channels = 0
        var subslot = 0
        var bits = 0
        var output = false
        var rates: List<Int> = emptyList()
    }

    private fun parse(
        device: UsbDevice,
        connection: UsbDeviceConnection,
        raw: ByteArray,
        allowClaim: Boolean
    ): UsbDacInfo? {
        val active = activeConfiguration(connection)
        val alts = ArrayList<Alt>()
        val terminalClock = HashMap<Pair<Int, Int>, Int>()
        val clockSources = HashSet<Pair<Int, Int>>()
        val selectors = HashMap<Pair<Int, Int>, List<Int>>()

        var inConfig = false
        var configSeen = false
        var subclass = 0
        var protocol = 0
        var acNumber = 0
        var alt: Alt? = null
        var i = 0

        while (i + 2 <= raw.size) {
            val length = u8(raw, i)
            if (length < 2 || i + length > raw.size) break
            val d = raw.copyOfRange(i, i + length)
            i += length
            val type = u8(d, 1)

            if (type == DT_CONFIG && length >= 6) {
                inConfig = if (active > 0) u8(d, 5) == active else !configSeen
                configSeen = true
                subclass = 0
                alt = null
                continue
            }
            if (!inConfig) continue

            if (type == DT_INTERFACE && length >= 9) {
                alt = null
                subclass = 0
                if (u8(d, 5) != UsbConstants.USB_CLASS_AUDIO) continue
                subclass = u8(d, 6)
                protocol = u8(d, 7)
                if (subclass == SUB_CONTROL) acNumber = u8(d, 2)
                if (subclass == SUB_STREAMING && u8(d, 3) > 0 && (protocol == UAC1 || protocol == UAC2)) {
                    alt = Alt(u8(d, 2), u8(d, 3), protocol, acNumber).also { alts.add(it) }
                }
            } else if (type == DT_ENDPOINT && length >= 7) {
                // Только изохронный OUT endpoint: alt-ы микрофона не учитываются.
                if (u8(d, 2) and 0x80 == 0 && u8(d, 3) and 0x03 == 1) alt?.output = true
            } else if (type == DT_CS_INTERFACE && length >= 4) {
                val sub = u8(d, 2)
                if (subclass == SUB_CONTROL && protocol == UAC2) {
                    val id = acNumber to u8(d, 3)
                    when {
                        sub == 0x02 && length >= 8 -> terminalClock[id] = u8(d, 7)
                        sub == 0x03 && length >= 9 -> terminalClock[id] = u8(d, 8)
                        sub == 0x0A -> clockSources.add(id)
                        sub == 0x0B && length >= 5 && length >= 5 + u8(d, 4) ->
                            selectors[id] = (0 until u8(d, 4)).map { u8(d, 5 + it) }
                    }
                }
                val a = alt ?: continue
                if (sub == AS_GENERAL) {
                    if (a.protocol == UAC1 && length >= 7) {
                        a.pcm = u8(d, 5) or (u8(d, 6) shl 8) == 1
                    } else if (a.protocol == UAC2 && length >= 11) {
                        a.terminal = u8(d, 3)
                        a.pcm = u8(d, 5) == 1 && u8(d, 6) and 0x01 != 0
                        a.channels = u8(d, 10)
                    }
                } else if (sub == AS_FORMAT_TYPE && u8(d, 3) == 1) {
                    if (a.protocol == UAC2 && length >= 6) {
                        a.subslot = u8(d, 4)
                        a.bits = u8(d, 5)
                    } else if (a.protocol == UAC1 && length >= 8) {
                        a.channels = u8(d, 4)
                        a.subslot = u8(d, 5)
                        a.bits = u8(d, 6)
                        a.rates = uac1Rates(d)
                    }
                }
            }
        }

        val playback = alts.filter { it.output && it.pcm && it.bits > 0 }
        if (playback.isEmpty()) return null

        val uac2 = playback.filter { it.protocol == UAC2 }
        if (uac2.isNotEmpty()) {
            val byClock = HashMap<Pair<Int, Int>, List<Int>>()
            for (a in uac2) {
                val start = terminalClock[a.acNumber to a.terminal] ?: continue
                val ids = selectors[a.acNumber to start] ?: listOf(start)
                a.rates = ids.map { a.acNumber to it }
                    .filter { it in clockSources }
                    .flatMap { clock ->
                        byClock.getOrPut(clock) {
                            uac2Rates(device, connection, clock.first, clock.second, allowClaim)
                        }
                    }
                    .distinct()
                    .sorted()
            }
        }

        return UsbDacInfo(
            deviceName = device.deviceName,
            productName = device.productName,
            uacVersion = if (uac2.isNotEmpty()) 2 else 1,
            formats = playback.map {
                UsbDacFormat(it.number, it.setting, it.channels, it.subslot, it.bits, it.rates)
            }
        )
    }

    private fun activeConfiguration(c: UsbDeviceConnection): Int {
        val b = ByteArray(1)
        return if (c.controlTransfer(0x80, 0x08, 0, 0, b, 1, TIMEOUT_MS) == 1) u8(b, 0) else 0
    }

    private fun uac1Rates(d: ByteArray): List<Int> {
        val count = u8(d, 7)
        if (count == 0) {
            if (d.size < 14) return emptyList()
            val min = le(d, 8, 3)
            val max = le(d, 11, 3)
            return STANDARD_RATES.filter { it.toLong() in min..max }
        }
        if (d.size < 8 + count * 3) return emptyList()
        val listed = (0 until count).map { le(d, 8 + it * 3, 3) }
        return STANDARD_RATES.filter { it.toLong() in listed }
    }

    private fun uac2Rates(
        device: UsbDevice,
        c: UsbDeviceConnection,
        acNumber: Int,
        clockId: Int,
        allowClaim: Boolean
    ): List<Int> {
        val buffer = ByteArray(1024)
        val index = (clockId shl 8) or acNumber
        fun request() = c.controlTransfer(0xA1, 0x02, 0x0100, index, buffer, buffer.size, TIMEOUT_MS)

        var n = request()
        if (n < 2 && allowClaim) {
            val control = (0 until device.interfaceCount)
                .map { device.getInterface(it) }
                .firstOrNull { it.id == acNumber && it.interfaceSubclass == SUB_CONTROL }
            if (control != null && c.claimInterface(control, true)) {
                try {
                    n = request()
                } finally {
                    c.releaseInterface(control)
                }
            }
        }
        if (n < 2) return emptyList()

        val count = minOf(le(buffer, 0, 2).toInt(), (n - 2) / 12)
        val ranges = (0 until count).map {
            val o = 2 + it * 12
            Triple(le(buffer, o, 4), le(buffer, o + 4, 4), le(buffer, o + 8, 4))
        }
        return STANDARD_RATES.filter { rate ->
            ranges.any { (min, max, step) ->
                rate.toLong() in min..max && (step == 0L || (rate - min) % step == 0L)
            }
        }
    }

    private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xFF

    private fun le(b: ByteArray, offset: Int, size: Int): Long {
        var v = 0L
        for (i in 0 until size) v = v or (u8(b, offset + i).toLong() shl (8 * i))
        return v
    }

    private companion object {
        const val TAG = "UsbDacDetector"
        const val TIMEOUT_MS = 1000
        const val DT_CONFIG = 0x02
        const val DT_INTERFACE = 0x04
        const val DT_ENDPOINT = 0x05
        const val DT_CS_INTERFACE = 0x24
        const val SUB_CONTROL = 1
        const val SUB_STREAMING = 2
        const val AS_GENERAL = 1
        const val AS_FORMAT_TYPE = 2
        const val UAC1 = 0x00
        const val UAC2 = 0x20
        val STANDARD_RATES = listOf(
            44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000
        )
    }
}
