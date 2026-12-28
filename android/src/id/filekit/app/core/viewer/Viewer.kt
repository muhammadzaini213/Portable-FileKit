package id.filekit.app.core.viewer

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import id.filekit.app.FilesProvider
import id.filekit.app.core.Prefs
import id.filekit.app.core.ThemeMode
import id.filekit.app.core.convert.Registry
import id.filekit.plugin.Protocol
import java.io.File

/** Opens pictures, audio, video and EPUB books in the Viewer plugin (spec/VIEWER.md). */
object Viewer {
    const val PLUGIN = "viewer"

    private val KINDS = setOf("image", "audio", "video")

    /** Files that go along on each side of the picked one; more would not fit in one message to the plugin. */
    private const val AROUND = 100

    /** "image", "audio" or "video"; null for a file the plugin is not for. */
    fun kindOf(registry: Registry, file: File): String? =
        if (file.isDirectory) null else registry.formatOf(file)?.kind?.takeIf { it in KINDS }

    /** For a file of another app, which may have no name with an extension; also "pdf" and "epub", for the reader. */
    fun kindOfMime(mime: String): String? =
        when (mime) {
            "application/pdf" -> "pdf"
            "application/epub+zip" -> "epub"
            else -> mime.substringBefore('/').takeIf { it in KINDS }
        }

    fun isEpub(file: File) = file.extension.equals("epub", ignoreCase = true) && !file.isDirectory

    /** False without the plugin, and with one from before v1.2, which cannot read books. */
    fun readsBooks(context: Context): Boolean {
        val plugin = Registry.get(context).installed[PLUGIN]?.takeIf { it.compatible } ?: return false
        return runCatching { context.packageManager.getActivityInfo(ComponentName(plugin.packageName, Protocol.BOOK_ACTIVITY), 0) }.isSuccess
    }

    /** Opens the EPUB at [uri] where [spot] says, with its bookmarks; the plugin tells [place] every turn of a page and every change of [marks]. */
    fun openBook(activity: Activity, uri: Uri, spot: Int, marks: List<Int>, place: Uri): Boolean {
        if (!readsBooks(activity)) return false
        val packageName = Registry.get(activity).installed[PLUGIN]?.packageName ?: return false
        val intent = Intent()
            .setClassName(packageName, Protocol.BOOK_ACTIVITY)
            .setData(uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(Protocol.EXTRA_SPOT, spot)
            .putExtra(Protocol.EXTRA_MARKS, marks.toIntArray())
            .putExtra(Protocol.EXTRA_PLACE, place)
        dress(activity, intent)
        return runCatching {
            // By itself: the grant of the intent is for the book, which nobody may write to.
            activity.grantUriPermission(packageName, place, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            activity.startActivity(intent)
        }.isSuccess
    }

    /** FileKit's language and theme. */
    private fun dress(activity: Activity, intent: Intent) {
        val prefs = Prefs(activity)
        prefs.language.tag?.let { intent.putExtra(Protocol.EXTRA_LANGUAGE, it) }
        if (prefs.theme != ThemeMode.SYSTEM) intent.putExtra(Protocol.EXTRA_THEME, prefs.theme.key)
    }

    /** [picked] and at most [side] of [all] before and after it, and its place among them. */
    internal fun <T> around(all: List<T>, picked: Int, side: Int = AROUND): Pair<List<T>, Int> {
        val from = maxOf(0, picked - side)
        return all.subList(from, minOf(all.size, picked + side + 1)) to picked - from
    }

    /**
     * Opens [file] in the plugin, with the others of its kind from [folder] before and after it.
     * False if the plugin is not there or not for this file.
     */
    fun open(activity: Activity, file: File, folder: List<File>): Boolean {
        val registry = Registry.get(activity)
        val kind = kindOf(registry, file) ?: return false
        val same = folder.filter { kindOf(registry, it) == kind }
        val (files, index) = same.indexOf(file).let { if (it < 0) listOf(file) to 0 else around(same, it) }
        return start(activity, files.map(FilesProvider::uriFor), kind, index)
    }

    /** Opens what another app lent to FileKit; the plugin gets it on loan too. */
    fun open(activity: Activity, uri: Uri, kind: String): Boolean = start(activity, listOf(uri), kind, 0)

    private fun start(activity: Activity, uris: List<Uri>, kind: String, index: Int): Boolean {
        val plugin = Registry.get(activity).installed[PLUGIN]?.takeIf { it.compatible } ?: return false
        val intent = Intent()
            .setClassName(plugin.packageName, Protocol.VIEWER_ACTIVITY)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(Protocol.EXTRA_KINDS, Array(uris.size) { kind })
            .putExtra(Protocol.EXTRA_INDEX, index)
        // ClipData carries the read grant to every URI.
        intent.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        dress(activity, intent)
        // Removed a moment ago, or too much for one message: then another app opens the file.
        return runCatching { activity.startActivity(intent) }.isSuccess
    }
}
