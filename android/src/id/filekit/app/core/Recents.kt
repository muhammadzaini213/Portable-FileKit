package id.filekit.app.core

import android.content.Context
import org.json.JSONArray
import java.io.File

/**
 * Recent output files shown on Home, newest first. The job engine adds each output;
 * files that were deleted or moved since are dropped when the list is read.
 */
class Recents(context: Context) {

    private val sp = context.applicationContext
        .getSharedPreferences("filekit", Context.MODE_PRIVATE)

    fun list(): List<File> {
        val files = read().map(::File).filter { it.exists() }
        if (files.size != read().size) write(files.map { it.absolutePath })
        return files
    }

    fun add(file: File) {
        val path = file.absolutePath
        write((listOf(path) + read().filter { it != path }).take(MAX))
    }

    fun clear() = write(emptyList())

    private fun read(): List<String> {
        val json = JSONArray(sp.getString(KEY, "[]"))
        return List(json.length()) { json.getString(it) }
    }

    private fun write(paths: List<String>) {
        sp.edit().putString(KEY, JSONArray(paths).toString()).apply()
    }

    private companion object {
        const val KEY = "recent_outputs"
        const val MAX = 20
    }
}
