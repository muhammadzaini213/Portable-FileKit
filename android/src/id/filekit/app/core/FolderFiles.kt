package id.filekit.app.core

import java.io.File
import java.nio.file.Files

/** The files that tools can use, from a selection of files and folders. The same rules as `files_inside` in fs.rs of the desktop app. */
class FolderFiles private constructor(
    val files: List<File>,
    /** Links inside the folders: following them could lead anywhere, also back. */
    val links: Int,
    val unreadable: Int,
    /** There are more files than the limit. */
    val more: Boolean,
) {
    companion object {
        const val LIMIT = 20_000

        /**
         * Every folder gives its own files first, then the ones of its subfolders, by name. Hidden
         * files are skipped, as in Files.
         */
        fun find(selected: List<File>, subfolders: Boolean, limit: Int = LIMIT): FolderFiles {
            val (roots, own) = selected.partition { it.isDirectory }
            val files = own.filter { it.exists() }.toMutableList()
            var links = 0
            var unreadable = own.size - files.size
            var more = false
            val seen = HashSet<String>()
            val folders = ArrayDeque(roots) // to be read, the next one first
            while (folders.isNotEmpty()) {
                val folder = folders.removeFirst()
                if (!seen.add(folder.canonicalPath)) continue
                val listed = folder.listFiles()
                if (listed == null) {
                    unreadable++
                    continue
                }
                val (linked, real) = listed.filterNot { it.name.startsWith(".") }.partition { Files.isSymbolicLink(it.toPath()) }
                links += linked.size
                val (inside, found) = real.sortedBy { it.name.lowercase() }.partition { it.isDirectory }
                files += found
                if (files.size > limit) {
                    more = true
                    break
                }
                if (subfolders) folders.addAll(0, inside)
            }
            return FolderFiles(files.take(limit), links, unreadable, more)
        }

        /** How to show the names of [files]: with their folder, if they come from more than one. */
        fun names(files: List<File>): (File) -> String {
            val several = files.distinctBy { it.parent }.size > 1
            return { if (several) "${it.parentFile?.name}/${it.name}" else it.name }
        }
    }
}
