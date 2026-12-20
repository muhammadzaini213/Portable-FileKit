package id.filekit.app

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

/**
 * content:// access for other apps (Android 7+ forbids file:// URIs between apps). Not
 * exported: other apps only get the URIs FileKit hands them, with a temporary grant.
 *
 * - Shared storage: read-only, for "Open with", "Share" and plugin inputs.
 * - Job workspaces (cache/jobs/<id>): read and write, so a plugin can write its output
 *   there; FileKit then moves the finished file into place.
 */
class FilesProvider : ContentProvider() {

    override fun onCreate() = true

    override fun getType(uri: Uri): String = mimeOf(fileFor(uri))

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode == "r") return ParcelFileDescriptor.open(fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY)
        val file = workspaceFile(uri) ?: throw SecurityException("read-only")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode) or ParcelFileDescriptor.MODE_CREATE)
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?,
    ): Cursor {
        val file = fileFor(uri)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = columns.map { col ->
            when (col) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        }
        return MatrixCursor(columns, 1).apply { addRow(row) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) =
        throw UnsupportedOperationException()
    override fun delete(uri: Uri, s: String?, a: Array<out String>?) = throw UnsupportedOperationException()

    private fun fileFor(uri: Uri): File {
        workspaceFile(uri)?.let { if (it.isFile) return it }
        val path = uri.path ?: throw FileNotFoundException()
        val file = File(path).canonicalFile
        val root = Environment.getExternalStorageDirectory().canonicalFile
        // Only shared storage, never other app-private files, and no ../ tricks (canonical paths).
        if (!file.path.startsWith(root.path + File.separator) || !file.isFile) {
            throw FileNotFoundException(uri.toString())
        }
        return file
    }

    /** The file when [uri] points inside a job workspace (it may not exist yet), else null. */
    private fun workspaceFile(uri: Uri): File? {
        val path = uri.path ?: return null
        val jobs = File(context?.cacheDir ?: return null, "jobs").canonicalFile
        val file = File(path).canonicalFile
        // At least <jobs>/<job id>/<name>: never the jobs folder itself.
        return file.takeIf { it.path.startsWith(jobs.path + File.separator) && it.parentFile != jobs }
    }

    companion object {
        private const val AUTHORITY = "id.filekit.app.files"

        fun uriFor(file: File): Uri = Uri.Builder()
            .scheme("content")
            .authority(AUTHORITY)
            .path(file.absolutePath)
            .build()

        fun mimeOf(file: File): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
                ?: "application/octet-stream"
    }
}
