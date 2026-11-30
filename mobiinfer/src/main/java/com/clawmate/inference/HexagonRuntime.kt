package com.clawmate.inference

import android.content.Context
import android.os.Build
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** SM8750 uses a v79 DSP. Ship its matching MobiInfer skeleton separately from Android ELF libraries. */
class HexagonRuntime(private val context: Context) {
    private val preferences = context.getSharedPreferences("local-inference", Context.MODE_PRIVATE)
    private val supported get() = Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL.equals("SM8750", true)

    fun mode(): String = if (!supported) "cpu-only" else preferences.getString("backend", "cpu") ?: "cpu"

    fun select(mode: String): String {
        require(mode == "cpu" || (supported && mode == "hexagon")) { "设备没有受支持的 Hexagon DSP" }
        preferences.edit().putString("backend", mode).apply()
        return mode()
    }

    fun selectedDirectory(): File? {
        if (mode() != "hexagon") return null
        val dir = File(context.codeCacheDir, "mobiinfer/230f08a8-v79")
        check(dir.isDirectory || dir.mkdirs())
        val name = "libggml-htp-v79.so"
        val skel = File(dir, name)
        if (!skel.isFile) {
            val tmp = File.createTempFile("htp-", ".tmp", dir)
            try {
                context.assets.open("mobiinfer-hexagon/" + name).use { input ->
                    tmp.outputStream().use { input.copyTo(it) }
                }
                Files.move(tmp.toPath(), skel.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { tmp.delete() }
        }
        return dir
    }
}
