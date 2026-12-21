package id.filekit.app.core

import java.io.File

/** Why a quick file operation failed; the UI maps each to a message. */
enum class OpError { INVALID_NAME, EXISTS, FAILED }

/** Quick, same-folder operations. Copy and move run as jobs instead (they can be long). */
object FileOps {

    fun isValidName(name: String): Boolean =
        name.isNotBlank() && '/' !in name && '\u0000' !in name && name.trim('.').isNotEmpty() &&
            name.toByteArray().size <= 255

    fun newFolder(parent: File, name: String): OpError? {
        val clean = name.trim()
        if (!isValidName(clean)) return OpError.INVALID_NAME
        val dir = File(parent, clean)
        if (dir.exists()) return OpError.EXISTS
        return if (dir.mkdir()) null else OpError.FAILED
    }

    fun rename(file: File, name: String): OpError? {
        val clean = name.trim()
        if (!isValidName(clean)) return OpError.INVALID_NAME
        if (clean == file.name) return null
        val target = File(file.parentFile, clean)
        // Case-only renames are fine on case-insensitive storage: the target "exists" as itself.
        if (target.exists() && !target.canonicalPath.equals(file.canonicalPath)) return OpError.EXISTS
        return if (file.renameTo(target)) null else OpError.FAILED
    }

    /** "name.ext" → "name (2).ext", the first one that does not exist in [dir]. */
    fun freeName(dir: File, name: String): String {
        if (!File(dir, name).exists()) return name
        var dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        // "a.tar (2).gz" would be another kind of file than "a (2).tar.gz".
        if (dot > 4 && name.substring(0, dot).endsWith(".tar", ignoreCase = true)) dot -= 4
        val base = name.substring(0, dot)
        val ext = name.substring(dot)
        var n = 2
        while (File(dir, "$base ($n)$ext").exists()) n++
        return "$base ($n)$ext"
    }

    /** Deletes a file or a folder tree; false if anything stayed behind. */
    fun deleteTree(file: File): Boolean = file.walkBottomUp().fold(true) { ok, f -> f.delete() && ok }
}
