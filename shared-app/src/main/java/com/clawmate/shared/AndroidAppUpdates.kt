package com.clawmate.shared

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

internal class AndroidAppUpdates(
    private val activity: Activity,
    private val endpoint: String = BuildConfig.ANDROID_UPDATE_URL
) {
    private val client by lazy { AndroidUpdateClient(activity.applicationContext, endpoint) }
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var checking = false
    private var nextCheckAt = 0L
    private var resumed = false
    private var dialog: AlertDialog? = null
    private var onResume: (() -> Unit)? = null
    private var downloaded: File? = null

    fun resume() {
        resumed = true
        val pending = onResume
        onResume = null
        pending?.invoke()
        val now = SystemClock.elapsedRealtime()
        if (pending != null || endpoint.isBlank() || checking || downloaded != null ||
            dialog?.isShowing == true || now < nextCheckAt) return
        checking = true
        nextCheckAt = now + CHECK_INTERVAL_MS
        scope.launch {
            val update = try {
                client.check()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            } finally {
                checking = false
            }
            if (update != null) whenResumed { offer(update) }
        }
    }

    fun pause() {
        resumed = false
    }

    fun close() {
        scope.cancel()
        onResume = null
        dialog?.dismiss()
        downloaded?.delete()
    }

    fun onActivityResult(requestCode: Int): Boolean {
        if (requestCode != INSTALL_PERMISSION_REQUEST) return false
        val file = downloaded ?: return true
        downloaded = null
        whenResumed {
            if (activity.packageManager.canRequestPackageInstalls()) install(file)
            else {
                file.delete()
                showError("请在系统设置中允许 ClawMate 安装应用后重试。")
            }
        }
        return true
    }

    private fun whenResumed(action: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (resumed) action() else onResume = action
    }

    private fun offer(update: AndroidUpdate) {
        val message = listOf("版本 ${update.versionName}", update.notes).filter { it.isNotBlank() }.joinToString("\n\n")
        dialog = AlertDialog.Builder(activity)
            .setTitle("发现 ClawMate 新版本")
            .setMessage(message)
            .setNegativeButton("稍后", null)
            .setPositiveButton("立即更新") { _, _ -> download(update) }
            .show()
    }

    private fun download(offered: AndroidUpdate) {
        val progress = AlertDialog.Builder(activity).setTitle("正在下载 ClawMate")
            .setMessage("下载完成后将打开系统安装界面。").create()
        dialog = progress
        val job = scope.launch {
            try {
                val current = client.check()
                when {
                    current == null -> whenResumed { showError("当前没有可用的新版。") }
                    current.versionCode != offered.versionCode -> whenResumed { offer(current) }
                    else -> {
                        val file = client.download(current)
                        downloaded = file
                        whenResumed { requestInstall(file) }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                whenResumed { showError("下载或验证失败。请检查网络后重试。") { download(offered) } }
            } finally {
                progress.dismiss()
            }
        }
        progress.setButton(AlertDialog.BUTTON_NEGATIVE, "取消") { _, _ -> job.cancel() }
        progress.setOnCancelListener { job.cancel() }
        progress.show()
    }

    private fun requestInstall(file: File) {
        if (activity.packageManager.canRequestPackageInstalls()) {
            downloaded = null
            install(file)
            return
        }
        try {
            activity.startActivityForResult(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.fromParts("package", activity.packageName, null)), INSTALL_PERMISSION_REQUEST)
        } catch (_: Exception) {
            downloaded = null
            file.delete()
            showError("无法打开安装授权设置。")
        }
    }

    private fun install(file: File) {
        try {
            nextCheckAt = SystemClock.elapsedRealtime() + CHECK_INTERVAL_MS
            val uri = Uri.Builder().scheme("content").authority("${activity.packageName}.updates")
                .appendPath(file.name).build()
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, UPDATE_APK_MIME_TYPE)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (_: Exception) {
            file.delete()
            showError("无法打开系统安装界面。")
        }
    }

    private fun showError(message: String, action: (() -> Unit)? = null) {
        val builder = AlertDialog.Builder(activity).setTitle("ClawMate 更新").setMessage(message)
        if (action != null) {
            builder.setNegativeButton("关闭", null).setPositiveButton("重试") { _, _ -> action() }
        } else {
            builder.setPositiveButton("确定", null)
        }
        dialog = builder.show()
    }

    private companion object {
        const val INSTALL_PERMISSION_REQUEST = 7292
        const val CHECK_INTERVAL_MS = 60_000L
    }
}
