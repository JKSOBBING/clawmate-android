package com.clawmate.platform.codex

import java.io.File
import java.util.UUID
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CodexClassroomPackageTest {
    @get:Rule val temporary = TemporaryFolder()
    private val course = UUID.randomUUID().toString()
    private val lesson = UUID.randomUUID().toString()
    private val foreign = UUID.randomUUID().toString()
    private fun classroom(): File {
        val folder = File(temporary.root, "files/classroom").apply { mkdirs() }
        File(folder, "catalog.json").writeText(
            """{"version":1,"courses":[{"id":"$course"}],"lessons":[{"id":"$lesson","courseId":"$course"},{"id":"$foreign","courseId":""}]}""",
        )
        return folder
    }
    private fun add(root: File, owner: String, name: String, text: String): CodexClassroomFile {
        val id = UUID.randomUUID().toString()
        val directory = File(root, "assets/$owner/$id").apply { mkdirs() }
        val original = File(directory, "file.txt").apply { writeText(text) }
        File(directory, "asset.json").writeText(
            """{"id":"$id","name":"$name","size":${original.length()},"extension":"txt"}""",
        )
        return CodexClassroomFile(owner, id, name, original.length())
    }

    @Test
    fun `selected same-name assets survive as separate files while foreign files are rejected`() {
        val root = classroom()
        val first = add(root, course, "notes.txt", "course document")
        val second = add(root, lesson, "notes.txt", "lesson document")
        val unrelated = add(root, foreign, "notes.txt", "outside this course")
        val runId = UUID.randomUUID().toString()
        val selected = CodexClassroomSelection("# Selected references", listOf(first, second))
        val parts = CodexClassroomPackage.create(temporary.root, runId, "classroom-$course", selected) {}
        val part = parts.single()
        assertEquals("classroom.zip", part.name)
        assertFalse(part.image)
        val entries = linkedMapOf<String, String>()
        ZipInputStream(part.verifiedBytes().inputStream()).use { archive ->
            generateSequence { archive.nextEntry }.forEach { entry -> entries[entry.name] = archive.readBytes().decodeToString() }
        }
        assertEquals(mapOf(
            "course.md" to "# Selected references",
            "attachment-01.txt" to "course document",
            "attachment-02.txt" to "lesson document",
        ), entries)
        assertTrue(runCatching {
            CodexClassroomPackage.create(temporary.root, UUID.randomUUID().toString(), "classroom-$course",
                selected.copy(files = listOf(unrelated))) {}
        }.isFailure)
        assertTrue(runCatching {
            CodexClassroomPackage.create(temporary.root, UUID.randomUUID().toString(), "classroom-$lesson", selected) {}
        }.isFailure)
        val packageFile = File(part.path)
        val bytes = packageFile.readBytes().also { it[10] = (it[10].toInt() xor 1).toByte() }
        packageFile.writeBytes(bytes)
        assertTrue(runCatching { part.verifiedBytes() }.isFailure)
        CodexClassroomPackage.discard(temporary.root, runId)
        assertFalse(packageFile.parentFile!!.exists())
    }

    @Test
    fun `over-budget inputs and cancellation leave the approved course assets intact`() {
        val root = classroom()
        val chosen = add(root, lesson, "selected.txt", "a".repeat(256 * 1024))
        val runId = UUID.randomUUID().toString()
        val selected = CodexClassroomSelection("# Selected", listOf(chosen))
        var checkpoints = 0
        assertTrue(runCatching {
            CodexClassroomPackage.create(temporary.root, runId, "classroom-$lesson", selected) {
                if (++checkpoints > 3) throw IllegalStateException("stopped")
            }
        }.isFailure)
        assertFalse(File(temporary.root, "codex/classroom-inputs/$runId").exists())
        assertTrue(File(root, "assets/$lesson/${chosen.id}/file.txt").isFile)
        assertTrue(runCatching {
            CodexClassroomPackage.create(temporary.root, runId, "classroom-$lesson",
                selected.copy(manifest = "课".repeat(70_000))) {}
        }.isFailure)
        assertFalse(File(temporary.root, "codex/classroom-inputs/$runId").exists())
    }
}
