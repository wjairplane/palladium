package app.palladium.browser

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Hands the self-test report zips (and nothing else) to the share sheet: `content://<package>.selftest/<name>.zip` reads
 * `files/selftest/<name>.zip`. A tiny provider of our own because androidx's FileProvider is not a dependency of the app.
 */
class SelfTestProvider : ContentProvider() {
    private fun fileFor(uri: Uri): File? {
        val name = uri.lastPathSegment ?: return null
        val ctx = context ?: return null
        val dir = File(ctx.filesDir, "selftest")
        val f = File(dir, name)
        if (!name.endsWith(".zip") || !f.isFile || f.parentFile?.canonicalPath != dir.canonicalPath) return null
        return f
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val f = fileFor(uri) ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? {
        val f = fileFor(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val c = MatrixCursor(cols)
        c.addRow(cols.map { col -> if (col == OpenableColumns.DISPLAY_NAME) f.name else if (col == OpenableColumns.SIZE) f.length() else null })
        return c
    }

    override fun getType(uri: Uri): String? = "application/zip"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0
}
