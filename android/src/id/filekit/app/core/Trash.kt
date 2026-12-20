package id.filekit.app.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** One item in the trash: where it is now and where it came from. */
data class TrashItem(
    val id: String,
    val name: String,
    val original: String,
    val deletedAt: Long,
    val isDirectory: Boolean,
) {
    fun stored(trash: Trash) = File(trash.dir, id)
}

/**
 * FileKit trash: delete moves items into `<storage>/.FileKit/trash/` (same volume, so it is a
 * rename, not a copy) and records where they came from. Items older than [KEEP_DAYS] are
 * removed for good the next time the trash is read.
 */
class Trash(storageRoot: File) {

    val dir = File(storageRoot, ".FileKit/trash")
    private val index = File(dir, "index.json")

    /** Moves [files] to the trash; returns the ones that could not be moved. */
    fun moveIn(files: List<File>): List<File> {
        dir.mkdirs()
        File(dir, ".nomedia").takeIf { !it.exists() }?.createNewFile()
        val items = read().toMutableList()
        val failed = mutableListOf<File>()
        for (file in files) {
            val id = "${System.currentTimeMillis()}-${items.size}-${file.name}"
            val isDir = file.isDirectory
            if (file.renameTo(File(dir, id))) {
                items += TrashItem(id, file.name, file.absolutePath, System.currentTimeMillis(), isDir)
            } else {
                failed += file
            }
        }
        write(items)
        return failed
    }

    fun list(): List<TrashItem> {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(KEEP_DAYS)
        val (old, keep) = read().partition { it.deletedAt < cutoff }
        old.forEach { FileOps.deleteTree(it.stored(this)) }
        val present = keep.filter { it.stored(this).exists() }
        if (present.size != read().size) write(present)
        return present.sortedByDescending { it.deletedAt }
    }

    /** Puts [item] back; if its old name is taken, uses "name (2)". Returns the new location. */
    fun restore(item: TrashItem): File? {
        val original = File(item.original)
        val parent = original.parentFile ?: return null
        parent.mkdirs()
        val target = File(parent, FileOps.freeName(parent, original.name))
        if (!item.stored(this).renameTo(target)) return null
        write(read().filter { it.id != item.id })
        return target
    }

    fun deleteForever(item: TrashItem): Boolean {
        val ok = FileOps.deleteTree(item.stored(this))
        if (ok) write(read().filter { it.id != item.id })
        return ok
    }

    fun empty(): Boolean = read().fold(true) { ok, item -> deleteForever(item) && ok }

    private fun read(): List<TrashItem> {
        if (!index.exists()) return emptyList()
        val json = runCatching { JSONArray(index.readText()) }.getOrElse { return emptyList() }
        return List(json.length()) { i ->
            val o = json.getJSONObject(i)
            TrashItem(
                id = o.getString("id"),
                name = o.getString("name"),
                original = o.getString("original"),
                deletedAt = o.getLong("deletedAt"),
                isDirectory = o.optBoolean("dir"),
            )
        }
    }

    private fun write(items: List<TrashItem>) {
        dir.mkdirs()
        val json = JSONArray()
        items.forEach {
            json.put(JSONObject()
                .put("id", it.id).put("name", it.name).put("original", it.original)
                .put("deletedAt", it.deletedAt).put("dir", it.isDirectory))
        }
        // Write then rename, so a crash never leaves half an index.
        val tmp = File(dir, "index.json.tmp")
        tmp.writeText(json.toString())
        tmp.renameTo(index)
    }

    companion object {
        const val KEEP_DAYS = 30L
    }
}
