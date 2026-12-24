package id.filekit.app.core

import android.content.Context
import android.os.Environment
import id.filekit.app.core.jobs.JobEngine
import java.io.File

/**
 * Everything FileKit keeps about the user's files, and "Clear all FileKit data"
 * (Settings → Privacy). Language and theme stay: they are not about files.
 *
 * - job history (file names of past jobs),
 * - recent files on Home,
 * - scanned QR codes and barcodes,
 * - the books that were read, and their last pages,
 * - the drawn signature kept for next time,
 * - the trash (deleted files, kept until emptied),
 * - temporary files: job workspaces and plugin installs in the app cache.
 */
object AppData {

    data class Usage(val historyEntries: Int, val recentFiles: Int, val trashItems: Int, val trashBytes: Long, val tempBytes: Long, val scannedCodes: Int = 0, val signature: Boolean = false, val books: Int = 0) {
        val empty get() = historyEntries == 0 && recentFiles == 0 && trashItems == 0 && tempBytes == 0L && scannedCodes == 0 && !signature && books == 0
    }

    fun usage(context: Context): Usage {
        val trash = Trash(Environment.getExternalStorageDirectory())
        val items = trash.list()
        return Usage(
            historyEntries = JobEngine.history.list().count { it.state.finished },
            recentFiles = Recents(context).list().size,
            trashItems = items.size,
            trashBytes = items.sumOf { size(it.stored(trash)) },
            tempBytes = context.cacheDir.listFiles().orEmpty().sumOf(::size),
            scannedCodes = id.filekit.app.core.codes.CodeHistory(context).list().size,
            signature = id.filekit.app.ui.SavedSignature.load(context).isNotEmpty(),
            books = id.filekit.app.ReaderActivity.books(context).list().size,
        )
    }

    /** False when a job is running: its workspace and history entry are in use. */
    fun clearAll(context: Context): Boolean {
        if (JobEngine.snapshot().isNotEmpty()) return false
        JobEngine.history.clearFinished()
        Recents(context).clear()
        id.filekit.app.core.codes.CodeHistory(context).clear()
        id.filekit.app.ReaderActivity.books(context).clear()
        id.filekit.app.ui.SavedSignature.save(context, null)
        val trash = Trash(Environment.getExternalStorageDirectory())
        trash.empty()
        FileOps.deleteTree(trash.dir)
        trash.dir.parentFile?.takeIf { it.name == ".FileKit" && it.list().isNullOrEmpty() }?.delete()
        clearCache(context)
        return true
    }

    /**
     * Temporary files of a process that died (crash, force stop, low memory): job
     * workspaces and plugin APK copies. Called at start, before any job can run.
     */
    fun clearCache(context: Context) {
        context.cacheDir.listFiles().orEmpty().forEach(FileOps::deleteTree)
    }

    private fun size(file: File): Long =
        if (file.isDirectory) file.listFiles().orEmpty().sumOf(::size) else file.length()
}
