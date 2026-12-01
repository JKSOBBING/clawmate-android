package com.clawmate.shared

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

internal const val UPDATE_CACHE_DIR = "android-updates"
internal const val UPDATE_APK_MIME_TYPE = "application/vnd.android.package-archive"

/** Exposes a single cached APK to the installer through a temporary read grant. */
class AndroidUpdateProvider : ContentProvider() {
    override fun onCreate() = true

    private fun apk(uri: Uri): File {
        val name = uri.pathSegments.singleOrNull() ?: throw FileNotFoundException()
        if (!APK_NAME.matches(name)) throw FileNotFoundException()
        val directory = File(requireNotNull(context).cacheDir, UPDATE_CACHE_DIR).canonicalFile
        return File(directory, name).canonicalFile.also {
            if (it.parentFile != directory || !it.isFile) throw FileNotFoundException()
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException()
        return ParcelFileDescriptor.open(apk(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri) = UPDATE_APK_MIME_TYPE

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor {
        val file = apk(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { column ->
                when (column) {
                    OpenableColumns.DISPLAY_NAME -> "ClawMate.apk"
                    OpenableColumns.SIZE -> file.length()
                    else -> null
                }
            })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0

    private companion object {
        val APK_NAME = Regex("clawmate-[0-9a-f-]{36}\\.apk")
    }
}
