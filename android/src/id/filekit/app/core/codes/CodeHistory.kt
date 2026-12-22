package id.filekit.app.core.codes

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One code that was scanned; [time] is in milliseconds since 1970. */
data class Scanned(val format: String, val text: String, val time: Long)

/**
 * Codes scanned with the camera or read from pictures, newest first and at most
 * [Codes.MAX_HISTORY]. "Clear all FileKit data" removes them.
 */
class CodeHistory(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences("filekit", Context.MODE_PRIVATE)

    fun list(): List<Scanned> {
        val json = runCatching { JSONArray(sp.getString(KEY, "[]")) }.getOrDefault(JSONArray())
        return List(json.length()) { json.getJSONObject(it) }.map { Scanned(it.getString("format"), it.getString("text"), it.getLong("time")) }
    }

    /** Adds [found] at the top; the same code scanned again moves up instead of showing twice. */
    fun add(found: List<Found>, time: Long = System.currentTimeMillis()) {
        if (found.isEmpty()) return
        val fresh = found.map { Scanned(it.format, it.text, time) }
        val kept = list().filter { old -> fresh.none { it.format == old.format && it.text == old.text } }
        write((fresh + kept).take(Codes.MAX_HISTORY))
    }

    fun remove(item: Scanned) = write(list().filter { it != item })

    fun clear() = sp.edit().remove(KEY).apply()

    private fun write(items: List<Scanned>) {
        val json = JSONArray()
        items.forEach { json.put(JSONObject().put("format", it.format).put("text", it.text).put("time", it.time)) }
        sp.edit().putString(KEY, json.toString()).apply()
    }

    private companion object {
        const val KEY = "scanned_codes"
    }
}
