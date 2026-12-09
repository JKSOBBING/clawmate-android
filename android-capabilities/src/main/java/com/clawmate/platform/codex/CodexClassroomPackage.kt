package com.clawmate.platform.codex

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class CodexClassroomSelection(val manifest: String, val files: List<CodexClassroomFile>)

@Serializable
data class CodexClassroomFile(val ownerId: String, val id: String, val name: String, val size: Long)

@Serializable
data class CodexClassroomPart(
    val path: String,
    override val name: String,
    override val size: Int,
    val sha256: String,
) : CodexReservedAttachment {
    override val image: Boolean get() = false

    override fun verifiedBytes(): ByteArray {
        val file = File(path)
        if (file.canonicalFile != file || file.name != name || size.toLong() !in 1..CodexTypes.MAX_FILE_BYTES ||
            !Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() != size.toLong()
        ) throw CodexValidationException("课堂资料包已变化，请重新准备")
        val bytes = Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            val data = ByteArray(size)
            var copied = 0
            while (copied < data.size) {
                val read = input.read(data, copied, data.size - copied)
                if (read <= 0) throw CodexValidationException("课堂资料包读取不完整")
                copied += read
            }
            if (input.read() != -1) throw CodexValidationException("课堂资料包已变化，请重新准备")
            data
        }
        if (sha256 != digest(bytes)) throw CodexValidationException("课堂资料包已变化，请重新准备")
        return bytes
    }
}

/** Native preparation accepts catalog identifiers, never an arbitrary device path. */
object CodexClassroomPackage {
    private const val MAX_FILES = 16
    private const val MAX_PARTS = 6
    private const val MAX_MANIFEST_BYTES = 200_000
    private const val MAX_TOTAL_BYTES = CodexTypes.MAX_FILE_BYTES * MAX_PARTS
    private const val MAX_CATALOG_BYTES = 8L * 1024 * 1024
    private val uuid = Regex("^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$")
    private val extensions = setOf("pdf", "ppt", "pptx", "doc", "docx", "xls", "xlsx", "txt", "md", "jpg", "jpeg", "png", "webp")
    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Catalog(
        val version: Int,
        val courses: List<Course> = emptyList(),
        val lessons: List<Lesson> = emptyList(),
    )

    @Serializable private data class Course(val id: String)
    @Serializable private data class Lesson(val id: String, val courseId: String)
    @Serializable private data class Asset(val id: String, val name: String, val size: Long, val extension: String)
    private data class SelectedSource(val file: File, val length: Long, val archiveName: String)

    fun create(
        filesDir: File,
        runId: String,
        sessionId: String,
        selection: CodexClassroomSelection,
        checkActive: () -> Unit,
    ): List<CodexClassroomPart> {
        val ownerId = sessionId.removePrefix("classroom-")
        if (sessionId == ownerId || !uuid.matches(ownerId) || !uuid.matches(runId)) throw invalidSelection()
        val manifest = selection.manifest.toByteArray(Charsets.UTF_8)
        if (selection.manifest.isBlank() || manifest.size > MAX_MANIFEST_BYTES || selection.files.size > MAX_FILES) {
            throw CodexValidationException("课堂资料清单过长或资料超过 16 个，请减少选择")
        }
        val root = directChild(directChild(filesDir.canonicalFile, "files"), "classroom")
        val catalog = json.decodeFromString<Catalog>(readJson(directChild(root, "catalog.json"), MAX_CATALOG_BYTES))
        if (catalog.version != 1) throw invalidSelection()
        val ownerIsCourse = catalog.courses.any { it.id == ownerId }
        if (!ownerIsCourse && catalog.lessons.none { it.id == ownerId }) throw invalidSelection()
        val allowedOwners = if (ownerIsCourse) {
            catalog.lessons.filter { it.courseId == ownerId }.map { it.id }.toSet() + ownerId
        } else setOf(ownerId)
        val sources = resolveSources(root, selection.files, allowedOwners)
        if (sources.sumOf { it.length } + manifest.size > MAX_TOTAL_BYTES) {
            throw CodexValidationException("课堂资料超过 48 MiB，请减少选择")
        }
        checkActive()
        val directory = outputDirectory(filesDir, runId)
        Files.createDirectories(directory.parentFile!!.toPath())
        Files.createDirectory(directory.toPath())
        try {
            val archive = File(directory, "package.tmp")
            ZipOutputStream(Files.newOutputStream(archive.toPath(), CREATE_NEW, WRITE)).use { output ->
                output.setLevel(Deflater.BEST_SPEED)
                output.putNextEntry(ZipEntry(if (ownerIsCourse) "course.md" else "lesson.md"))
                output.write(manifest)
                output.closeEntry()
                val buffer = ByteArray(64 * 1024)
                for (source in sources) {
                    checkActive()
                    output.putNextEntry(ZipEntry(source.archiveName))
                    Files.newInputStream(source.file.toPath(), NOFOLLOW_LINKS).use { input ->
                        copyExact(input, output, source.length, buffer, checkActive)
                        if (input.read() != -1) throw invalidSelection()
                    }
                    output.closeEntry()
                }
            }
            if (archive.length() !in 1..MAX_TOTAL_BYTES) {
                throw CodexValidationException("压缩后的课堂资料包超过 48 MiB，请减少选择")
            }
            val parts = splitArchive(archive, directory, checkActive)
            Files.delete(archive.toPath())
            return parts
        } catch (error: Exception) {
            discard(filesDir, runId)
            throw error
        }
    }

    /**
     * Delete only files created for this reservation. Keep the package until the receipt is
     * abandoned, so retries never reread editable course materials.
     */
    fun discard(filesDir: File, runId: String) {
        if (!uuid.matches(runId)) return
        runCatching {
            val directory = outputDirectory(filesDir, runId)
            if (!Files.isDirectory(directory.toPath(), NOFOLLOW_LINKS)) return
            directory.listFiles()?.forEach { file -> Files.deleteIfExists(file.toPath()) }
            Files.deleteIfExists(directory.toPath())
        }
    }

    private fun resolveSources(
        root: File,
        files: List<CodexClassroomFile>,
        allowedOwners: Set<String>,
    ): List<SelectedSource> {
        val seen = mutableSetOf<Pair<String, String>>()
        val assetRoot = directChild(root, "assets")
        return files.mapIndexed { index, requested ->
            if (!uuid.matches(requested.id) || !uuid.matches(requested.ownerId) || requested.ownerId !in allowedOwners ||
                !seen.add(requested.ownerId to requested.id)
            ) throw invalidSelection()
            val folder = directChild(directChild(assetRoot, requested.ownerId), requested.id)
            val asset = json.decodeFromString<Asset>(readJson(directChild(folder, "asset.json"), 16 * 1024))
            if (asset.id != requested.id || asset.name != requested.name || asset.size != requested.size ||
                asset.extension !in extensions || asset.size !in 1..MAX_TOTAL_BYTES
            ) throw invalidSelection()
            val file = directChild(folder, "file.${asset.extension}")
            if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || file.length() != asset.size) throw invalidSelection()
            SelectedSource(file, asset.size, "attachment-${(index + 1).toString().padStart(2, '0')}.${asset.extension}")
        }
    }

    private fun splitArchive(archive: File, directory: File, checkActive: () -> Unit): List<CodexClassroomPart> {
        val result = mutableListOf<CodexClassroomPart>()
        val total = archive.length()
        val buffer = ByteArray(64 * 1024)
        Files.newInputStream(archive.toPath(), NOFOLLOW_LINKS).use { input ->
            var remaining = total
            while (remaining > 0) {
                checkActive()
                val length = minOf(remaining, CodexTypes.MAX_FILE_BYTES)
                val name = if (total <= CodexTypes.MAX_FILE_BYTES) "classroom.zip"
                    else "classroom.zip.${(result.size + 1).toString().padStart(3, '0')}"
                val part = File(directory, name)
                val digest = MessageDigest.getInstance("SHA-256")
                Files.newOutputStream(part.toPath(), CREATE_NEW, WRITE).use { output ->
                    val hashing = java.security.DigestOutputStream(output, digest)
                    copyExact(input, hashing, length, buffer, checkActive)
                }
                result += CodexClassroomPart(part.path, name, length.toInt(), hex(digest.digest()))
                remaining -= length
            }
            if (input.read() != -1) throw CodexValidationException("课堂资料包读取不完整")
        }
        return result
    }

    private fun copyExact(
        input: InputStream,
        output: OutputStream,
        size: Long,
        buffer: ByteArray,
        checkActive: () -> Unit,
    ) {
        var remaining = size
        while (remaining > 0) {
            checkActive()
            val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (count <= 0) throw invalidSelection()
            output.write(buffer, 0, count)
            remaining -= count
        }
    }

    private fun readJson(file: File, limit: Long): String {
        val length = file.length()
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) || length !in 1..limit) throw invalidSelection()
        return Files.newInputStream(file.toPath(), NOFOLLOW_LINKS).use { input ->
            val output = ByteArrayOutputStream(length.toInt())
            copyExact(input, output, length, ByteArray(64 * 1024)) {}
            if (input.read() != -1) throw invalidSelection()
            output.toString(Charsets.UTF_8.name())
        }
    }

    private fun outputDirectory(filesDir: File, runId: String): File =
        directChild(directChild(directChild(filesDir.canonicalFile, "codex"), "classroom-inputs"), runId)

    private fun directChild(parent: File, name: String): File {
        val file = File(parent, name)
        if (file.canonicalFile != file) throw invalidSelection()
        return file
    }

    private fun invalidSelection() = CodexValidationException("所选课堂资料不属于本次课堂或已变化，请重新选择")
}

private fun digest(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
