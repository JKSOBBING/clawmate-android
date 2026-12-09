package com.clawmate.shared

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/**
 * Grants a delivered file or an imported classroom material to an external viewer.
 *
 * Every segment is checked against the Codex or classroom layout. The resolved file
 * must stay in the selected root.
 *
 * URI shape: `content://<applicationId>.codex/<sessionDigest>/<artifactId>/<fileName>`
 */
class CodexArtifactProvider : ContentProvider() {

    override fun onCreate() = true

    private fun root(): File = File(requireNotNull(context).filesDir, "codex/sessions").canonicalFile

    private fun file(uri: Uri): File {
        val segments = uri.pathSegments
        if (segments.size == 4 && segments.first() == CLASSROOM) {
            val root = classroomRoot(requireNotNull(context))
            val relative = segments.drop(1)
            require(classroomPath(relative)) { "Unsupported classroom material" }
            val target = File(root, relative.joinToString(File.separator)).canonicalFile
            require(target.isFile && target.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
                "Classroom material outside the delivery root"
            }
            return target
        }
        require(segments.size == 3) { "Unsupported artifact path" }
        val (session, artifact, name) = segments
        require(SESSION.matches(session) && ARTIFACT.matches(artifact)) { "Unsupported artifact id" }
        require(NAME.matches(name) && name != "." && name != "..") { "Unsupported file name" }
        val root = root()
        val target = File(File(File(root, session), artifact), name).canonicalFile
        require(target.isFile && target.canonicalPath.startsWith(root.canonicalPath + File.separator)) {
            "Artifact outside the delivery root"
        }
        return target
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r") { "Delivered files are read-only" }
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = when (file(uri).name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "pdf" -> "application/pdf"
        "txt", "md" -> "text/plain"
        "json" -> "application/json"
        "csv" -> "text/csv"
        "zip" -> "application/zip"
        "doc" -> "application/msword"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "ppt" -> "application/vnd.ms-powerpoint"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "xls" -> "application/vnd.ms-excel"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        else -> "application/octet-stream"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        args: Array<out String>?,
        order: String?,
    ): Cursor {
        val file = file(uri)
        val columns = projection?.filter { it == OpenableColumns.DISPLAY_NAME || it == OpenableColumns.SIZE }
            ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns.toTypedArray()).apply {
            addRow(columns.map { if (it == OpenableColumns.SIZE) file.length() else file.name })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("Unsupported")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0

    companion object {
        private val SESSION = Regex("^[0-9a-f]{64}$")
        private val ARTIFACT = Regex("^[A-Za-z0-9_-]{1,128}$")
        private val NAME = Regex("^[^/\\\\:*?\"<>|\\x00-\\x1f]{1,240}$")
        private const val CLASSROOM = "classroom"
        private val CLASSROOM_ID = Regex("^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$")
        private val CLASSROOM_NAME = Regex("^file\\.(?:pdf|pptx?|docx?|xlsx?|txt|md|jpe?g|png|webp)$")

        private fun classroomRoot(context: android.content.Context): File =
            File(context.filesDir, "files/classroom/assets").canonicalFile

        private fun classroomPath(relative: List<String>): Boolean =
            relative.size == 3 && CLASSROOM_ID.matches(relative[0]) &&
                CLASSROOM_ID.matches(relative[1]) && CLASSROOM_NAME.matches(relative[2])

        /** Builds the content URI for a delivered file, or `null` when it is not deliverable. */
        fun uriFor(context: android.content.Context, path: String): Uri? {
            val root = File(context.filesDir, "codex/sessions").canonicalFile
            val target = File(path).canonicalFile
            if (!target.isFile) return null
            val classroom = classroomRoot(context).path + File.separator
            val codex = root.path + File.separator
            val relative = when {
                target.path.startsWith(codex) -> target.path.removePrefix(codex).split(File.separator)
                    .takeIf { it.size == 3 }
                target.path.startsWith(classroom) -> target.path.removePrefix(classroom).split(File.separator)
                    .takeIf(::classroomPath)?.let { listOf(CLASSROOM) + it }
                else -> null
            } ?: return null
            return Uri.parse("content://${context.packageName}.codex/" +
                relative.joinToString("/") { Uri.encode(it) })
        }
    }
}
