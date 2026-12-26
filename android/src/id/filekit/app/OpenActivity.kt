package id.filekit.app

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.system.Os
import android.widget.Toast
import id.filekit.app.core.viewer.Viewer
import id.filekit.app.ui.BaseActivity
import java.io.File

/**
 * Android's "Open with" in other apps ends here: PDFs go to the reader, pictures, audio, video and
 * EPUB books to the Viewer plugin (spec/VIEWER.md). It has no screen of its own, changes nothing, and tells the
 * other app nothing.
 */
class OpenActivity : BaseActivity() {

    private class Found(val uri: Uri, val name: String, val kind: String?, val file: File?, val folder: List<File>)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data
        if (intent.action != Intent.ACTION_VIEW || uri == null) return finish()
        Thread {
            val found = runCatching { find(uri) }.getOrNull()
            runOnUiThread { if (!isFinishing && !isDestroyed) show(found) }
        }.start()
    }

    private fun show(found: Found?) {
        val done = when {
            found?.kind == null || (found.file == null && found.uri.scheme != "content") -> {
                Toast.makeText(this, R.string.open_failed, Toast.LENGTH_LONG).show()
                true
            }
            found.kind == "epub" && !Viewer.readsBooks(this) -> false
            found.kind == "pdf" || found.kind == "epub" -> {
                if (found.file != null) ReaderActivity.open(this, found.file) else ReaderActivity.open(this, found.uri, found.name)
                true
            }
            found.file != null && Viewer.open(this, found.file, found.folder) -> true
            else -> Viewer.open(this, if (found.file != null) FilesProvider.uriFor(found.file) else found.uri, found.kind)
        }
        if (done) finish() else askPlugin()
    }

    private fun askPlugin() {
        AlertDialog.Builder(this)
            .setTitle(R.string.open_needs_viewer)
            .setMessage(R.string.plugin_desc_viewer)
            .setPositiveButton(R.string.plugins_manage) { _, _ -> startActivity(Intent(this, PluginsActivity::class.java)) }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { finish() }
            .show()
    }

    private fun find(uri: Uri): Found {
        val file = fileOf(uri)
        val name = file?.name ?: column(uri, OpenableColumns.DISPLAY_NAME) ?: uri.lastPathSegment.orEmpty()
        val type = listOfNotNull(contentResolver.getType(uri), intent.type, FilesProvider.mimeOf(File(name)))
        val kind = type.firstNotNullOfOrNull { Viewer.kindOfMime(it) }
        val folder = if (file == null || kind == "pdf" || kind == "epub") emptyList()
        else file.parentFile?.listFiles().orEmpty().filter { it.isFile && !it.isHidden }.sortedBy { it.name.lowercase() }
        return Found(uri, name, kind, file, folder)
    }

    /**
     * The file itself if it lies in the shared storage and FileKit may read it: then its neighbours
     * come along, and a book is found again. Private files of any app are never taken this way.
     */
    private fun fileOf(uri: Uri): File? {
        if (uri.scheme == "file" || uri.authority == FilesProvider.AUTHORITY) return shared(uri.path)
        val size: Long
        val link: String?
        try {
            contentResolver.openFileDescriptor(uri, "r").use { fd ->
                size = fd?.statSize ?: return null
                link = runCatching { Os.readlink("/proc/self/fd/${fd.fd}") }.getOrNull()
            }
        } catch (_: Exception) {
            return null
        }
        return listOfNotNull(column(uri, "_data"), link).firstNotNullOfOrNull { shared(it) }?.takeIf { it.length() == size }
    }

    private fun shared(path: String?): File? = runCatching {
        val root = Environment.getExternalStorageDirectory().canonicalFile
        val file = File(path!!.replaceFirst(Regex("^(/data/media/0|/mnt/runtime/\\w+/emulated/0|/mnt/user/0/emulated/0|/sdcard)/"), "${root.path}/")).canonicalFile
        file.takeIf { it.path.startsWith(root.path + File.separator) && it.isFile && it.canRead() }
    }.getOrNull()

    private fun column(uri: Uri, name: String): String? = runCatching {
        contentResolver.query(uri, arrayOf(name), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()
}
