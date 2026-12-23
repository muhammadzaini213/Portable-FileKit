package id.filekit.app.core

import java.io.File

/** Symbolic links, which FileKit never follows. Android has java.nio.file since 8.0; before that the real path tells. */
object Links {
    /** Also what the libraries for 7Z, TAR, GZ and BZ2 need (core/archive). */
    val HAS_NIO: Boolean = runCatching { Class.forName("java.nio.file.Files") }.isSuccess

    fun isLink(file: File): Boolean = if (HAS_NIO) byNio(file) else byPath(file)

    private fun byNio(file: File): Boolean =
        runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)

    /** The folder's own path is made real first, so only a link in the last place counts. */
    fun byPath(file: File): Boolean = runCatching {
        val inside = File(file.absoluteFile.parentFile?.canonicalFile ?: return false, file.name)
        inside.canonicalPath != inside.path
    }.getOrDefault(false)
}
