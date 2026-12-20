package id.filekit.app.core

import java.io.File

/**
 * File system access. Keep all disk work here so the UI only deals with [FileEntry].
 * Later features (copy, move, delete, compress, convert) belong in this layer
 * or in sibling classes under `core/`.
 */
class FileRepository {

    /** Lists [dir], folders first, then by name (case-insensitive). */
    fun list(dir: File): List<FileEntry> {
        val children = dir.listFiles() ?: return emptyList()
        return children
            .filterNot { it.name.startsWith(".") }
            .map(FileEntry::from)
            .sortedWith(compareBy<FileEntry>({ !it.isDirectory }, { it.name.lowercase() }))
    }

    fun parentOf(dir: File, root: File): File? =
        if (dir.absolutePath == root.absolutePath) null else dir.parentFile
}

/** Human-readable size, e.g. 1.4 MB. */
fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes / 1024.0
    var i = 0
    while (value >= 1024 && i < units.lastIndex) {
        value /= 1024
        i++
    }
    return String.format("%.1f %s", value, units[i])
}
