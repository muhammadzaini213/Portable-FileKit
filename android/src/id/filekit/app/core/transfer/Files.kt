package id.filekit.app.core.transfer

import id.filekit.app.core.FileOps
import id.filekit.app.core.archive.ArchiveOps
import id.filekit.plugin.TransferException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files

/** The files to send: [sources] and everything inside the folders among them. */
class Outgoing(device: String, sources: List<File>, private val onMoved: (Long) -> Unit) : Outbox {
    private val files = mutableListOf<File>()
    override val offer: Offer

    init {
        val items = mutableListOf<Item>()
        fun add(file: File, path: String) {
            // Links are left out: they can loop or reach outside the selection.
            if (Files.isSymbolicLink(file.toPath())) return
            if (file.isDirectory) return file.listFiles().orEmpty().sortedBy { it.name }.forEach { add(it, "$path/${it.name}") }
            if (!file.isFile) return
            if (files.size == Wire.MOST_FILES) throw TransferException("too_many_files")
            files += file
            items += Item(path, file.length())
        }
        sources.forEach { add(it, it.name) }
        if (items.isEmpty()) throw TransferException("nothing_to_send")
        offer = Offer(device, items)
    }

    override fun open(index: Int): InputStream = files[index].inputStream()
    override fun moved(bytes: Long) = onMoved(bytes)
}

/**
 * Puts what comes into [folder]. The other device is not trusted: names are cleaned, nothing is
 * overwritten and nothing lands outside [folder]. A file has a hidden name until it is whole.
 */
class Incoming(
    private val folder: File,
    private val room: () -> Long = { folder.usableSpace },
    private val ask: (Offer) -> Boolean,
    private val onMoved: (Long) -> Unit = {},
) : Inbox {
    private var paths = emptyList<List<String>>()
    /** Folders on offer, and the free names they got here. */
    private val tops = mutableMapOf<String, String>()
    private var part: File? = null
    /** What arrived, for the summary: files, or the folders they are in. */
    val results = linkedSetOf<File>()

    override fun accept(offer: Offer): Boolean {
        paths = offer.items.map { path(it.path) }
        if (offer.bytes > room() - SPARE) throw TransferException("no_space")
        return ask(offer)
    }

    override fun create(index: Int): OutputStream = try {
        val file = File.createTempFile(".filekit-", ".part", target(index))
        part = file
        file.outputStream()
    } catch (e: IOException) {
        throw TransferException("cannot_write", e.message)
    }

    private fun target(index: Int): File {
        val path = paths[index]
        if (path.size == 1) return folder
        val top = tops.getOrPut(path[0]) { FileOps.freeName(folder, path[0]) }
        val dir = path.subList(1, path.size - 1).fold(File(folder, top), ::File)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("cannot create ${dir.name}")
        return dir
    }

    override fun finish(index: Int, whole: Boolean) {
        val file = part ?: return
        part = null
        val dir = file.parentFile ?: return
        val target = File(dir, FileOps.freeName(dir, paths[index].last()))
        if (whole && file.renameTo(target)) {
            results += if (paths[index].size == 1) target else File(folder, tops.getValue(paths[index][0]))
            return
        }
        file.delete()
        if (whole) throw TransferException("cannot_write", target.name)
    }

    override fun moved(bytes: Long) = onMoved(bytes)

    /** Folders that stayed empty because the transfer ended early. */
    fun tidy() = tops.values.forEach { top ->
        File(folder, top).walkBottomUp().filter { it.isDirectory }.forEach { it.delete() } // only empty ones go
    }

    companion object {
        private const val SPARE = 32L shl 20
        private const val DEEPEST = 32

        /** The folders and the name of a file on offer, safe to create here. */
        fun path(raw: String): List<String> {
            val parts = try {
                ArchiveOps.safeName(raw.replace(':', '_')).split('/') // "1: intro.mp3" is no drive
            } catch (e: Exception) {
                throw TransferException("bad_name", raw)
            }
            if (parts.size > DEEPEST) throw TransferException("bad_name", raw)
            // What SD cards cannot have, and nothing that hides the real name when it is shown.
            return parts.map { part ->
                part.map { if (it in "\\:*?\"<>|" || hidden(it)) '_' else it }.joinToString("").trimEnd('.', ' ').ifEmpty { "_" }
            }
        }

        /** Characters that turn text around or cannot be seen: they can hide what a file really is. */
        private fun hidden(c: Char) = Character.isISOControl(c) || c in "\u061C\u200E\u200F" || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

        /** A name from the other device, for the screen. */
        fun shown(name: String) = name.filterNot(::hidden).trim().ifEmpty { "?" }
    }
}
