package com.clawmate.shared

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class AndroidUpdateClientDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val endpoint = "https://updates.example.com/android"

    @Test
    fun skipsCurrentVersionAndRejectsTruncatedDownload() = runBlocking {
        val installedVersion = context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        var advertisedVersion = installedVersion
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val content = if (request.url.encodedPath == "/android") {
                assertEquals(context.packageName, request.url.queryParameter("packageName"))
                assertEquals(installedVersion.toString(), request.url.queryParameter("versionCode"))
                JSONObject().put("versionCode", advertisedVersion)
                    .put("versionName", "test").put("packageName", context.packageName)
                    .put("downloadUrl", "https://updates.example.com/test.apk").put("size", 100)
                    .toString()
            } else "small error response"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(content.toResponseBody("application/octet-stream".toMediaType())).build()
        }.build()
        val client = AndroidUpdateClient(context, endpoint, http)
        assertNull(client.check())
        advertisedVersion++
        val candidate = requireNotNull(client.check())
        assertEquals(advertisedVersion.toLong(), candidate.versionCode)
        val cache = File(context.cacheDir, "android-updates")
        val before = cache.list().orEmpty().toSet()
        assertTrue(runCatching { client.download(candidate) }.isFailure)
        assertEquals(before, cache.list().orEmpty().toSet())
    }

    @Test
    fun usesMirrorOnlyWhenPrimaryCheckFails() = runBlocking {
        val installedVersion = context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        val requests = mutableListOf<String>()
        var primaryAvailable = true
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val host = request.url.host
            requests += host
            val primary = host == "updates.example.com"
            val code = if (primary && !primaryAvailable) 403 else 200
            assertEquals(context.packageName, request.url.queryParameter("packageName"))
            assertEquals(installedVersion.toString(), request.url.queryParameter("versionCode"))
            val manifest = JSONObject().put("versionCode", if (primary) installedVersion else installedVersion + 1)
                .put("packageName", context.packageName).put("versionName", "test")
                .put("downloadUrl", "https://updates.example.com/test.apk").put("size", 100)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Test response")
                .body(manifest.toString().toResponseBody("application/json".toMediaType())).build()
        }.build()
        val client = AndroidUpdateClient(context, endpoint, http, mirrorEndpoint = "https://mirror.example.com/android")

        assertNull(client.check())
        assertEquals(listOf("updates.example.com"), requests)

        primaryAvailable = false
        requests.clear()
        assertEquals(installedVersion.toLong() + 1, requireNotNull(client.check()).versionCode)
        assertEquals(listOf("updates.example.com", "mirror.example.com"), requests)
    }
}
