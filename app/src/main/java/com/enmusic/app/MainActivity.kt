package com.enmusic.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.enmusic.app.player.HiRes
import com.enmusic.app.ui.App
import com.enmusic.app.ui.ENTheme

object NpSignal {
    var tick by mutableIntStateOf(0)
}

/**
 * Выдано ли приложению специальное разрешение WRITE_SETTINGS (Settings.System.canWrite).
 * До Android 6 разрешение выдаётся при установке. Любой сбой даёт false, приложение работает дальше.
 */
fun canWriteSystemSettings(ctx: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
    return try {
        Settings.System.canWrite(ctx)
    } catch (t: Throwable) {
        false
    }
}

/**
 * Открывает системный экран выдачи WRITE_SETTINGS для этого приложения. Вызывать только по явному действию пользователя,
 * автоматически при запуске он не открывается. Возвращает true, если экран удалось открыть; при отказе системы ничего не падает.
 */
fun openWriteSettingsPermission(ctx: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
    try {
        ctx.startActivity(
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + ctx.packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        return true
    } catch (t: Throwable) {
    }
    // Запасной вариант: общий экран списка приложений с этим разрешением.
    return try {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (t: Throwable) {
        false
    }
}

class MainActivity : ComponentActivity() {
    // Ответ пользователя не обязателен: при отказе приложение работает дальше, кодек показывается как неизвестный.
    private val btPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        try {
            HiRes.refreshBtCodec()
        } catch (t: Throwable) {
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        if (savedInstanceState == null) {
            handle(intent)
            askBluetoothConnect()
        }
        setContent {
            ENTheme {
                App()
            }
        }
    }

    /** Android 12+ (API 31+): BLUETOOTH_CONNECT нужен для чтения активного Bluetooth кодека. */
    private fun askBluetoothConnect() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) return
        try {
            btPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } catch (t: Throwable) {
        }
    }

    override fun onResume() {
        super.onResume()
        // Разрешение могли выдать или отозвать в системных настройках приложения.
        try {
            HiRes.refreshBtCodec()
        } catch (t: Throwable) {
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent?) {
        if (i?.getBooleanExtra("open_np", false) == true) NpSignal.tick++
    }
}
