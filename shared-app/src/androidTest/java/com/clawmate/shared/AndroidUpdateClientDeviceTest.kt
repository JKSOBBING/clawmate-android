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
}
