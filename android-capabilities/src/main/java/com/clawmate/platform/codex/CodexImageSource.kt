package com.clawmate.platform.codex

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import kotlinx.serialization.Serializable

/** A verified local image selected for one specific chat delegation. */
@Serializable
data class CodexImageSource(
    val path: String,
    override val name: String,
    override val size: Int,
    val sha256: String,
) : CodexReservedAttachment {
    override val image: Boolean get() = true

    override fun verifiedBytes(): ByteArray {
        val file = File(path)
        if (file.canonicalPath != path || file.name != name) throw invalidImage()
        val bytes = readImage(file, size)
        if (digest(bytes) != sha256) throw CodexValidationException("附件内容已变化，请重新选择并确认委托")
        return bytes
    }

    companion object {
        private val PNG_HEADER = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)

        fun seal(filesDir: File, sessionId: String, paths: List<String>): List<CodexImageSource> {
            if (paths.isEmpty()) return emptyList()
            if (!CodexTypes.isValidTaskId(sessionId) || paths.size > CodexBackend.MAX_IMAGES) {
                throw CodexValidationException("一次最多委托 ${CodexBackend.MAX_IMAGES} 张本聊天图片")
            }
            val folder = File(filesDir.canonicalFile, "chat-sessions/assets/$sessionId")
            if (folder.canonicalFile != folder) throw invalidImage()
            val sources = mutableListOf<CodexImageSource>()
            val seen = mutableSetOf<String>()
            for (path in paths.distinct()) {
                val requested = File(path.removePrefix("file://"))
                val file = requested.canonicalFile
                val name = requested.name
                if (!requested.isAbsolute || requested.parentFile?.canonicalFile != folder ||
                    file != File(folder, name) || Files.isSymbolicLink(requested.toPath()) ||
                    !validName(name)
                ) throw invalidImage()
                val length = file.length()
                if (length !in 1..CodexTypes.MAX_FILE_BYTES) throw invalidImage()
                val bytes = readImage(file, length.toInt())
                val fingerprint = digest(bytes)
                if (seen.add(fingerprint)) sources += CodexImageSource(file.path, name, bytes.size, fingerprint)
            }
            return sources
        }

        private fun readImage(file: File, expected: Int): ByteArray {
            if (expected.toLong() !in 1..CodexTypes.MAX_FILE_BYTES ||
                !Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) throw invalidImage()
            val bytes = ByteArray(expected)
            try {
                Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
                    var copied = 0
                    while (copied < expected) {
                        val count = input.read(bytes, copied, expected - copied)
                        if (count <= 0) throw invalidImage()
                        copied += count
                    }
                    if (input.read() != -1) throw invalidImage()
                }
            } catch (_: java.io.IOException) {
                throw invalidImage()
            }
            val png = bytes.size >= PNG_HEADER.size && PNG_HEADER.indices.all { bytes[it] == PNG_HEADER[it] }
            val jpeg = bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
            val webp = bytes.size >= 12 && bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" &&
                bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP"
            if (!png && !jpeg && !webp) throw CodexValidationException("只能发送 PNG、JPEG 或 WebP 图片")
            return bytes
        }

        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
            .digest(bytes).joinToString("") { "%02x".format(it) }

        private fun validName(name: String) = name.length in 1..180 && !name.startsWith(".") &&
            name.none { it < ' ' || it == '\\' || it == '/' || it == ':' }

        private fun invalidImage() = CodexValidationException("只能发送本聊天保存的图片，单张上限为 8 MB")
    }
}
