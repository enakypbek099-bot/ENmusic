package com.enmusic.app.player

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

data class RouteDevice(
    val name: String,
    val bt: Boolean,
    val big: Boolean,
    val spkr: Boolean,
    val car: Boolean
)

object AudioRoute {
    private val spkr = Regex(
        "jbl|speaker|колонк|boom|flip|charge|soundbar|srs-|marshall|harman|xtreme|partybox|wonderboom|soundcore|станци",
        RegexOption.IGNORE_CASE
    )
    private val car = Regex(
        "\\bcar\\b|carplay|android auto|vehicle|автомоб|toyota|bmw|audi|mercedes|kia|hyundai|honda|mazda|ford|volkswagen|\\bvw\\b|skoda|lexus|nissan|renault|chevrolet|lada|uconnect",
        RegexOption.IGNORE_CASE
    )
    private val max = Regex("max|over-?ear|wh-1000|xm\\d|studio|quietcomfort|\\bqc\\d|накладн", RegexOption.IGNORE_CASE)
    private val prefix = Regex("^bluetooth\\s*(headset|audio)?\\s*[:\\-]?\\s*", RegexOption.IGNORE_CASE)
    private val generic = Regex(
        "^(bluetooth( headset| audio)?|bt|headset|headphones?|audio|usb( audio| headset)?|wired( headset)?|speaker)$",
        RegexOption.IGNORE_CASE
    )

    private fun isBt(t: Int): Boolean = when (t) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST -> true
        else -> false
    }

    private fun isWired(t: Int): Boolean = when (t) {
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_ACCESSORY,
        AudioDeviceInfo.TYPE_LINE_ANALOG,
        AudioDeviceInfo.TYPE_LINE_DIGITAL -> true
        else -> false
    }

    fun detect(ctx: Context): RouteDevice? {
        val am = ctx.getSystemService(AudioManager::class.java) ?: return null
        val all = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val bt = all.filter { isBt(it.type) }
        val wired = all.filter { isWired(it.type) }
        val d = bt.lastOrNull() ?: wired.lastOrNull() ?: return null
        val isWire = bt.isEmpty()
        val label = d.productName?.toString().orEmpty()
        var n = label.replace(prefix, "").replace("(", "").replace(")", "").trim()
        if (n.isEmpty() || generic.matches(n)) n = ""
        return RouteDevice(
            name = n,
            bt = !isWire,
            big = isWire || max.containsMatchIn(label),
            spkr = !isWire && spkr.containsMatchIn(label),
            car = !isWire && car.containsMatchIn(label)
        )
    }

    /**
     * Режим наушников, как acIsHp() в HTML.
     * forced: тип, выбранный вручную («headphones», «speaker», «car», «hearing», «other») или null для авто.
     */
    fun isHeadphones(ctx: Context, forced: String?): Boolean {
        val type = forced ?: detect(ctx)?.let { if (it.car) "car" else "headphones" } ?: "speaker"
        return type == "headphones" || type == "hearing"
    }
}
