package com.clawmate.platform.display

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.clawmate.platform.gui.GuiControlService
import com.wangzan101.mika.core.shell.PairingScreen
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/** Read only the pairing fields in the system dialog the owner opened for this setup. */
internal object SystemWirelessPairing {
    class Credentials(val code: String, val port: Int)

    fun developerSettings(context: Context): Intent? {
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
        val app = context.packageManager.resolveActivity(intent,
            PackageManager.MATCH_SYSTEM_ONLY or PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
        val highlight = ":settings:fragment_args_key"
        val preference = "toggle_adb_wireless"
        return intent.setComponent(ComponentName(app.packageName, app.name))
            .putExtra(highlight, preference)
            .putExtra(":settings:show_fragment_args", Bundle().apply { putString(highlight, preference) })
    }

    suspend fun awaitCredentials(settingsPackage: String): Credentials {
        return withTimeoutOrNull(90_000) {
            var reading: Credentials? = null
            while (reading == null) {
                reading = GuiControlService.connected?.let { service ->
                    val windows = service.windowsOnAllDisplays[Display.DEFAULT_DISPLAY].orEmpty()
                    windows.asSequence().filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                        .mapNotNull { window -> window.root?.let { readDialog(it, settingsPackage) } }
                        .distinctBy { it.code to it.port }
                        .singleOrNull()
                }
                if (reading == null) delay(300)
            }
            reading
        } ?: throw IOException("没有读到系统配对窗口。请重新打开「使用配对码配对设备」，或使用手动连接。")
    }

    private fun readDialog(root: AccessibilityNodeInfo, settingsPackage: String): Credentials? {
        if (root.packageName?.toString() != settingsPackage) return null
        val code = visibleText(root, settingsPackage, "pairing_code") ?: return null
        val endpoint = visibleText(root, settingsPackage, "ip_addr") ?: return null
        return parseFields(code, endpoint)
    }

    internal fun parseFields(code: String, endpoint: String): Credentials? {
        val pin = PairingScreen.read(listOf(code)).code ?: return null
        val port = PairingScreen.read(listOf(endpoint)).port ?: return null
        return Credentials(pin, port)
    }

    private fun visibleText(panel: AccessibilityNodeInfo, settingsPackage: String, id: String): String? {
        return panel.findAccessibilityNodeInfosByViewId("$settingsPackage:id/$id")
            .singleOrNull { it.isVisibleToUser && it.packageName?.toString() == settingsPackage }
            ?.text?.toString()
    }
}
