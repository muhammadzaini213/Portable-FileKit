package id.filekit.app.core

import java.io.File

/** One item in a directory listing. Pure Kotlin: no Android imports, easy to unit test. */
data class FileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedMillis: Long,
) {
    companion object {
        fun from(file: File) = FileEntry(
            name = file.name,
            path = file.absolutePath,
            isDirectory = file.isDirectory,
            sizeBytes = if (file.isDirectory) 0L else file.length(),
            modifiedMillis = file.lastModified(),
        )
    }
}
