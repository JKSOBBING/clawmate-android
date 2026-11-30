package com.clawmate.inference

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.GZIPInputStream
import org.json.JSONObject

/** Language weights from the default download. The Kirin vision graphs are independent. */
object Mobi2bText {
    private const val repo = "fengerhu1/mobi_2B_offline_npu2_kirin9030_online_v2"
    private const val outputBytes = 2165040224L
    private val sources = mapOf(
        "llm.mnn" to (508944L to "f66883f9a1c09a7f6a65d17fdf9ec21e8ce971d30e67a4d7cfca089045e56106"),
        "llm.mnn.weight" to (2120738968L to "23c072fb9a870812cdf4c859bf2fe57b3b9594852fb8794dc34dbf62c0c29095"),
        "embeddings_bf16.bin" to (622329856L to "b4f4b0a21e9b080729b3de7153b5f29f956e08c5d440c7d2fe4a8258c31178c9"),
        "tokenizer.mtok" to (4107249L to "1b4eb220a6ce2a634ed3e20d53aec9e67da0e81dcfc7fe196c45d474b2b98c57"),
    )

    fun recognizes(name: String, dir: File): Boolean {
        if (name != repo) return false
        val manifest = File(dir, ".download_manifest.json")
        if (!manifest.isFile || manifest.length() !in 1L..1048576L) return false
        return runCatching {
            val files = JSONObject(manifest.readText()).getJSONArray("files")
            val entries = (0 until files.length()).map { files.getJSONObject(it) }.associateBy { it.getString("path") }
            sources.all { (path, spec) ->
                val file = File(dir, path)
                Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() == spec.first &&
                    entries[path]?.optString("sha256").equals(spec.second, ignoreCase = true)
            }
        }.getOrDefault(false)
    }

    @Synchronized
    fun prepare(context: Context, dir: File, cancelled: () -> Boolean): File {
        fun checkActive() {
            if (cancelled()) throw CancellationException("本地模型准备已取消")
        }
        checkActive()
        require(recognizes(repo, dir)) { "此 Mobi 2B 模型版本不匹配，请核对默认下载包" }
        val cache = File(dir, ".clawmate-text-v1")
        val model = File(cache, "language.q8")
        check(cache.isDirectory || cache.mkdirs())
        RandomAccessFile(File(cache, "prepare.lock"), "rw").use { lockFile ->
            lockFile.channel.lock().use {
                if (model.length() == outputBytes) return model
                val tmp = File(cache, "language.part")
                try {
                    if (tmp.exists()) check(tmp.delete())
                    check(cache.usableSpace > outputBytes) { "首次准备 Mobi 2B 文字权重需要约 2.2 GB 可用存储空间" }
                    val buf = ByteArray(1024 * 1024)
                    for ((name, spec) in sources) {
                        val digest = MessageDigest.getInstance("SHA-256")
                        File(dir, name).inputStream().use { input ->
                            while (true) {
                                checkActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                digest.update(buf, 0, n)
                            }
                        }
                        check(digest.digest().joinToString("") { "%02x".format(it) } == spec.second) {
                            "Mobi 2B 文件校验失败：" + name
                        }
                    }
                    GZIPInputStream(context.assets.open("mobi2b/text-header.bin")).use { input ->
                        tmp.outputStream().use { output -> input.copyTo(output) }
                    }
                    NativeGguf.prepareMobi2b(dir.absolutePath.toByteArray(), tmp.absolutePath.toByteArray(), ::checkActive)
                    checkActive()
                    check(tmp.length() == outputBytes) { "Mobi 2B 权重缓存不完整" }
                    Files.move(tmp.toPath(), model.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } finally { tmp.delete() }
            }
        }
        return model
    }
}
