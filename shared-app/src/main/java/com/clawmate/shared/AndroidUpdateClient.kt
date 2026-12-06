package com.clawmate.shared

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal data class AndroidUpdate(
    val versionCode: Long,
    val versionName: String,
    val notes: String,
    val downloadUrl: HttpUrl,
    val size: Long
)

internal class AndroidUpdateClient(
    private val context: Context,
    private val endpoint: String,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build(),
    private val mirrorEndpoint: String = ""
) {
    private val manager get() = context.packageManager
    private val signatureFlag = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES

    suspend fun check(): AndroidUpdate? = try {
        checkEndpoint(endpoint)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (mirrorEndpoint.isBlank()) throw failure
        checkEndpoint(mirrorEndpoint)
    }

    private suspend fun checkEndpoint(endpoint: String): AndroidUpdate? = runInterruptible(Dispatchers.IO) {
        val installedVersion = installedPackage().versionCodeLong
        val url = endpoint.toHttpUrl().newBuilder()
            .addQueryParameter("packageName", context.packageName)
            .addQueryParameter("versionCode", installedVersion.toString())
            .build()
        val request = Request.Builder().url(url).header("Accept", "application/json").build()
        http.newCall(request).apply { timeout().timeout(15, TimeUnit.SECONDS) }.execute().use { response ->
            if (response.code == 204) return@runInterruptible null
            check(response.isSuccessful) { "更新服务暂时不可用" }
            val source = response.body?.source() ?: error("更新信息为空")
            check(!source.request(32_769)) { "更新信息过长" }
            val data = JSONObject(source.readUtf8())
            val version = data.getLong("versionCode")
            if (version <= installedVersion) return@runInterruptible null
            check(data.getString("packageName") == context.packageName) { "更新包名与当前应用不一致" }
            val download = data.getString("downloadUrl").toHttpUrl()
            val size = data.getLong("size")
            check(download.isHttps && download.username.isEmpty() && download.password.isEmpty() &&
                size in 1..MAX_APK_SIZE) { "更新文件信息无效" }
            AndroidUpdate(version, data.getString("versionName").take(100),
                data.optString("notes").take(2000), download, size)
        }
    }

    suspend fun download(update: AndroidUpdate, onProgress: (Long) -> Unit = {}): File = runInterruptible(Dispatchers.IO) {
        val dir = File(context.cacheDir, UPDATE_CACHE_DIR)
        dir.mkdirs()
        dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - DAY_MS }?.forEach { it.delete() }
        val file = File(dir, "clawmate-${UUID.randomUUID()}.apk")
        try {
            val request = Request.Builder().url(update.downloadUrl).build()
            http.newCall(request).execute().use { response ->
                check(response.isSuccessful && response.request.url.isHttps) { "无法下载新版 APK" }
                val body = response.body ?: error("下载内容为空")
                val length = body.contentLength()
                check(length < 0 || length == update.size) { "下载文件大小不一致" }
                body.byteStream().use { input ->
                    file.outputStream().buffered().use { output ->
                        var total = 0L
                        var reportedPercent = 0L
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > update.size) throw IOException("下载文件大小不一致")
                            output.write(buffer, 0, count)
                            val percent = total * 100 / update.size
                            if (percent > reportedPercent && percent < 100) {
                                reportedPercent = percent
                                onProgress(total)
                            }
                        }
                        check(total == update.size) { "下载不完整" }
                    }
                }
            }
            onProgress(update.size)
            val apk = manager.getPackageArchiveInfo(file.path, signatureFlag) ?: error("无法读取 APK")
            val installed = installedPackage()
            val currentSigners = installed.signers
            check(apk.packageName == installed.packageName && apk.versionCodeLong == update.versionCode &&
                apk.versionCodeLong > installed.versionCodeLong && currentSigners.isNotEmpty() &&
                apk.signers == currentSigners) { "更新包的包名、版本或签名不匹配" }
            file
        } catch (failure: Exception) {
            file.delete()
            throw failure
        }
    }

    private fun installedPackage() = manager.getPackageInfo(context.packageName, signatureFlag)

    @Suppress("DEPRECATION")
    private val PackageInfo.versionCodeLong: Long
        get() = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    @Suppress("DEPRECATION")
    private val PackageInfo.signers
        get() = (if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures)
            .orEmpty().toSet()

    private companion object {
        const val DAY_MS = 86_400_000L
        const val MAX_APK_SIZE = 2L * 1024 * 1024 * 1024
    }
}
