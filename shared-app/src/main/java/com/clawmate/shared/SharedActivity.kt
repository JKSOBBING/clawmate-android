package com.clawmate.shared

import android.Manifest
import android.os.Bundle
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.WindowManager
import android.content.res.Configuration
import android.content.Intent
import android.content.pm.PackageManager
import android.app.Activity
import android.net.Uri
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File
import java.util.UUID
import ohos.stage.ability.adapter.StageActivity
import android.app.KeyguardManager
import com.clawmate.platform.reminder.CollectionReminderEngine

class SharedActivity : StageActivity() {
    private val appUpdates by lazy { AndroidAppUpdates(this) }
    private var accessTicket = ""
    private var accessReturnedAt = 0L

    internal fun openTaskAccessibility(): String {
        val ticket = UUID.randomUUID().toString()
        startActivityForResult(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS), 7247)
        accessTicket = ticket
        accessReturnedAt = 0L
        return ticket
    }

    internal fun takeTaskAccessibilityResult(ticket: String): String {
        if (ticket.isEmpty() || ticket != accessTicket) return "missing"
        if (accessReturnedAt == 0L || !reminderWindowReady() || !hasWindowFocus()) return "waiting"
        if (com.clawmate.platform.gui.GuiControlService.connected == null &&
            android.os.SystemClock.elapsedRealtime() - accessReturnedAt < 1500) return "waiting"
        accessTicket = ""
        return if (com.clawmate.platform.gui.GuiControlService.connected != null) "ready" else "cancelled"
    }

    private var wirelessTicket = ""
    private var wirelessReturn = ""

    internal fun openChatWirelessSetup(taskSetup: Boolean = false): String {
        check(wirelessTicket.isEmpty() || wirelessReturn != "waiting") { "已有无线设置正在进行" }
        val ticket = UUID.randomUUID().toString()
        startActivityForResult(Intent(this, com.clawmate.platform.display.WirelessPairingActivity::class.java)
            .putExtra(com.clawmate.platform.display.WirelessPairingActivity.EXTRA_AUTO_SETUP, true)
            .putExtra(com.clawmate.platform.display.WirelessPairingActivity.EXTRA_TASK_SETUP, taskSetup)
            .putExtra(com.clawmate.platform.display.WirelessPairingActivity.EXTRA_TICKET, ticket), 7236)
        wirelessTicket = ticket
        wirelessReturn = "waiting"
        return ticket
    }

    internal fun takeChatWirelessResult(ticket: String): String {
        if (ticket.isEmpty() || ticket != wirelessTicket) return "missing"
        if (wirelessReturn == "waiting" || !reminderWindowReady() || !hasWindowFocus()) return "waiting"
        val result = if (wirelessReturn == "ready" && !com.clawmate.platform.display.BackgroundDisplay.available)
            "disconnected" else wirelessReturn
        wirelessTicket = ""
        return result
    }
    private lateinit var platform: PlatformBridge
    private var captureId = ""
    private var photoPickerId = ""
    private var photoPickerStatus = "missing"
    private var photoPickerLimit = 1
    private var photoPickerUris = emptyList<String>()

    internal fun startPhotoPicker(limit: Int): String {
        check(photoPickerStatus != "running") { "系统选图尚未结束" }
        photoPickerId = UUID.randomUUID().toString()
        photoPickerLimit = limit.coerceIn(1, 9)
        photoPickerUris = emptyList()
        photoPickerStatus = "running"
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "image/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, photoPickerLimit > 1)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, 7202)
        } catch (_: Exception) { photoPickerStatus = "failed" }
        return photoPickerId
    }
    internal fun pollPhotoPicker(id: String): String = JSONObject().put("v", 1)
        .put("status", if (id == photoPickerId) photoPickerStatus else "missing")
        .put("uris", org.json.JSONArray(if (id == photoPickerId && photoPickerStatus == "done") photoPickerUris else emptyList<String>()))
        .toString()
    internal fun cancelPhotoPicker(id: String): Boolean {
        if (id == photoPickerId) {
            photoPickerStatus = "cancelled"; photoPickerUris = emptyList()
        }
        return true
    }
    private var captureStatus = "missing"
    private var captureFile: File? = null
    private var cameraPermissionResult: ((Boolean) -> Unit)? = null
    @Volatile private var resumedForReminder = false
    private var pendingReminder = ""

    internal fun takeFloatingHomeRequest(): Boolean {
        if (!reminderWindowReady() || intent?.action != com.clawmate.platform.gui.FloatingNotes.OPEN_HOME) return false
        intent.action = Intent.ACTION_MAIN
        return true
    }

    private fun notifyFloatingHome() {
        if (intent?.action == com.clawmate.platform.gui.FloatingNotes.OPEN_HOME && reminderWindowReady()) {
            platform.callMethod("floatingNoteHomeArrived")
        }
    }

    internal fun reminderWindowReady(): Boolean = resumedForReminder && !getSystemService(KeyguardManager::class.java).isKeyguardLocked
    internal fun reminderRequest(): String {
        if (pendingReminder.isEmpty()) return ""
        pendingReminder = runCatching {
            val value = JSONObject(pendingReminder)
            CollectionReminderEngine(this).pending(value.getString("planToken"), value.getLong("dueAt"))
        }.getOrDefault("")
        return pendingReminder
    }
    internal fun clearReminderRequest() {
        pendingReminder = ""
        intent?.removeExtra(CollectionReminderEngine.TOKEN); intent?.removeExtra(CollectionReminderEngine.DUE)
    }
    private fun acceptReminder(value: Intent?) {
        if (value?.action != CollectionReminderEngine.ACTION) return
        pendingReminder = runCatching { CollectionReminderEngine(this).pending(value.getStringExtra(CollectionReminderEngine.TOKEN).orEmpty(),
            value.getLongExtra(CollectionReminderEngine.DUE, 0)) }.getOrDefault("")
    }
    override fun onNewIntent(value: Intent) {
        super.onNewIntent(value); setIntent(value); acceptReminder(value)
        notifyFloatingHome()
        acceptJAccountLink(value)
        if (reminderRequest().isNotEmpty() && reminderWindowReady()) platform.callMethod("collectionReminderArrived")
    }
    /** jAccount 授权 Deep Link 回到应用时兑换令牌；其它链接不做处理。 */
    private fun acceptJAccountLink(value: Intent?) {
        if (value?.action != Intent.ACTION_VIEW) return
        val data = value.data?.toString() ?: return
        runCatching { platform.acceptJAccountLinkFromActivity(data) }
    }
    override fun onResume() {
        super.onResume(); resumedForReminder = true
        appUpdates.resume()
        platform.memorySync.resume()
        platform.notifyTaskAppsChanged()
        notifyFloatingHome()
        if (reminderRequest().isNotEmpty()) platform.callMethod("collectionReminderArrived")
    }
    override fun onPause() {
        appUpdates.pause()
        platform.memorySync.pause()
        resumedForReminder = false; platform.guiScreenshotDetach(); super.onPause()
    }

    internal fun startCapture(): String {
        check(captureStatus != "running") { "相机已打开" }
        captureId = UUID.randomUUID().toString()
        captureStatus = "running"
        if (!withCameraPermission { granted ->
                if (granted) launchCapture() else captureStatus = "permission"
            }) captureStatus = "failed"
        return captureId
    }

    internal fun withCameraPermission(onResult: (Boolean) -> Unit): Boolean {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            onResult(true)
            return true
        }
        if (cameraPermissionResult != null) return false
        cameraPermissionResult = onResult
        return try {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 7203)
            true
        } catch (_: Exception) {
            cameraPermissionResult = null
            false
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 7310) platform.calendarPermissionReturned()
        if (requestCode == 7203) {
            val callback = cameraPermissionResult
            cameraPermissionResult = null
            callback?.invoke(results.firstOrNull() == PackageManager.PERMISSION_GRANTED)
        }
    }

    private fun launchCapture() {
        try {
            val root = File(cacheDir, "chat-camera").also { it.mkdirs() }
            captureFile = File(root, "$captureId.jpg").also { it.createNewFile() }
            val uri = Uri.parse("content://$packageName.capture/$captureId.jpg")
            startActivityForResult(Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = android.content.ClipData.newRawUri("camera", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }, 7201)
        } catch (_: Exception) {
            captureFile?.delete(); captureFile = null; captureStatus = "failed"
        }
    }
    internal fun pollCapture(id: String): String {
        val status = if (id == captureId) captureStatus else "missing"
        return JSONObject().put("v", 1).put("status", status)
            .put("uri", if (status == "done") Uri.fromFile(captureFile).toString() else "").toString()
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (appUpdates.onActivityResult(requestCode)) return
        if (requestCode == 7247) { accessReturnedAt = android.os.SystemClock.elapsedRealtime(); return }
        if (requestCode == 7236) {
            wirelessReturn = if (resultCode == Activity.RESULT_OK && wirelessTicket.isNotEmpty() &&
                data?.getStringExtra(com.clawmate.platform.display.WirelessPairingActivity.EXTRA_TICKET) == wirelessTicket)
                "ready" else "cancelled"
            return
        }
        if (platform.ggufActivityResult(requestCode, resultCode, data)) return
        if (platform.sourceAuthActivityResult(requestCode, resultCode, data)) return
        if (platform.meetingActivityResult(requestCode, resultCode, data)) return
        if (requestCode == 7202) {
            if (photoPickerStatus != "running") return
            if (resultCode != Activity.RESULT_OK) { photoPickerStatus = "cancelled"; return }
            val selected = data?.clipData?.let { clip ->
                (0 until clip.itemCount).map { clip.getItemAt(it).uri }
            } ?: listOfNotNull(data?.data)
            // Keep the actual granted content URI. Never resolve MediaStore _data paths.
            photoPickerUris = selected.filter { it.scheme == "content" && !it.authority.isNullOrBlank() }
                .map { it.toString() }.distinct().take(photoPickerLimit)
            photoPickerStatus = if (photoPickerUris.isEmpty()) "failed" else "done"
            return
        }
        if (requestCode == 7201) {
            revokeUriPermission(Uri.parse("content://$packageName.capture/$captureId.jpg"),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            captureStatus = if (resultCode == Activity.RESULT_OK && (captureFile?.length() ?: 0) > 0) "done" else "cancelled"
            if (captureStatus != "done") { captureFile?.delete(); captureFile = null }
        }
        if (requestCode == 7203) {
            platform.deviceFilesPicked(if (resultCode == Activity.RESULT_OK) data?.data else null)
            return
        }
        if (requestCode == CodexPickers.REQUEST_EXPORT) {
            // The user chose a destination; the waiting export call copies the file there.
            platform.codexExportPicked(if (resultCode == Activity.RESULT_OK) data?.data else null)
            return
        }
        if (platform.codexActivityResult(requestCode, resultCode, data)) return
    }

    override fun onCreate(state: Bundle?) {
        platform = PlatformBridge(this)
        setInstanceName("com.clawmate.shared:entry:EntryAbility:")
        super.onCreate(state)
        platform.registerTaskAppReceiver()
        acceptReminder(intent); acceptJAccountLink(intent)
        updateSystemBars()
    }

    internal fun updateSystemBars() {
        val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val color = if (dark) Color.rgb(17, 21, 29) else Color.WHITE
        if ((window.decorView.background as? ColorDrawable)?.color != color) {
            window.decorView.setBackgroundColor(color)
        }
        val translucent = WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION
        if (window.attributes.flags and translucent != 0) window.clearFlags(translucent)
        if (window.attributes.flags and WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS == 0) {
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        }
        if (window.statusBarColor != color) window.statusBarColor = color
        if (window.navigationBarColor != color) window.navigationBarColor = color
        val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val flags = (window.decorView.systemUiVisibility and mask.inv()) or if (dark) 0 else mask
        if (window.decorView.systemUiVisibility != flags) window.decorView.systemUiVisibility = flags
    }

    override fun onConfigurationChanged(configuration: Configuration) {
        super.onConfigurationChanged(configuration)
        updateSystemBars()
    }

    override fun onStop() { platform.stopLocalInference(); platform.speechDetach(); platform.ttsStop(); platform.asrCancel(); platform.meetingDetach(); platform.meetingStopPlayback(); super.onStop() }
    override fun onDestroy() { appUpdates.close(); platform.close(); super.onDestroy() }
}
