package com.goldcd.audiobookdrive.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Strictly read-only ContentProvider that serves cached book cover JPEGs (`filesDir/covers/<id>.jpg`)
 * via `content://<package>.covers/<fileName>` URIs so external media surfaces (Android Auto,
 * Lock Screen / SystemUI, Bluetooth AVRCP) can render cover artwork across process boundaries.
 */
class CoverArtContentProvider : ContentProvider() {

    companion object {
        fun authority(context: Context): String = "${context.packageName}.covers"

        fun uriForFile(context: Context, coverFile: File?): Uri? {
            if (coverFile == null || !coverFile.exists() || coverFile.length() <= 0L) return null
            return Uri.Builder()
                .scheme("content")
                .authority(authority(context))
                .appendPath(coverFile.name)
                .build()
        }
    }

    private fun resolveSafeCoverFile(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("Provider context unavailable")
        val requestedName = uri.lastPathSegment
            ?.takeIf { it.isNotBlank() && !it.contains('/') && !it.contains('\\') && !it.contains("..") }
            ?: throw FileNotFoundException("Invalid cover path: $uri")

        val coversRoot = File(ctx.filesDir, "covers").canonicalFile
        val candidate = File(coversRoot, requestedName).canonicalFile
        if (candidate.parentFile != coversRoot || !candidate.exists() || !candidate.isFile) {
            throw FileNotFoundException("Cover not found: $requestedName")
        }
        return candidate
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("CoverArtContentProvider is strictly read-only.")
        }
        val file = resolveSafeCoverFile(uri)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val file = runCatching { resolveSafeCoverFile(uri) }.getOrNull() ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { idx ->
            when (cols[idx]) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
