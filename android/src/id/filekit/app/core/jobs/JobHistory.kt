package id.filekit.app.core.jobs

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Job history in a private JSON file, newest first. Kept until the user clears it. */
class JobHistory(private val file: File) {

    @Synchronized
    fun list(): List<JobRecord> = read().sortedByDescending { it.createdAt }

    @Synchronized
    fun get(id: String): JobRecord? = read().firstOrNull { it.id == id }

    @Synchronized
    fun put(record: JobRecord) = write(read().filter { it.id != record.id } + record)

    /** Removes finished jobs; running and queued ones stay. */
    @Synchronized
    fun clearFinished() = write(read().filterNot { it.state.finished })

    /** Jobs left RUNNING or QUEUED by a process that died did not finish: mark them so. */
    @Synchronized
    fun markInterrupted(now: Long) {
        val records = read()
        if (records.none { !it.state.finished }) return
        write(records.map {
            if (it.state.finished) it
            else it.copy(state = JobState.FAILED, finishedAt = now, errors = it.errors + JobError("", "interrupted"))
        })
    }

    private fun read(): List<JobRecord> {
        if (!file.exists()) return emptyList()
        val json = runCatching { JSONArray(file.readText()) }.getOrElse { return emptyList() }
        return List(json.length()) { i -> fromJson(json.getJSONObject(i)) }
    }

    private fun write(records: List<JobRecord>) {
        file.parentFile?.mkdirs()
        val json = JSONArray().apply { records.forEach { put(toJson(it)) } }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.toString())
        tmp.renameTo(file)
    }

    private fun toJson(r: JobRecord) = JSONObject()
        .put("id", r.id)
        .put("kind", r.kind)
        .put("inputs", JSONArray(r.inputs))
        .put("options", JSONObject(r.options))
        .put("state", r.state.name)
        .put("createdAt", r.createdAt)
        .put("finishedAt", r.finishedAt)
        .put("outputs", JSONArray(r.outputs))
        .put("errors", JSONArray().apply {
            r.errors.forEach { put(JSONObject().put("file", it.file).put("code", it.code).put("detail", it.detail)) }
        })

    private fun fromJson(o: JSONObject): JobRecord {
        fun strings(key: String) = o.optJSONArray(key)?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
        val options = o.optJSONObject("options")?.let { opts -> opts.keys().asSequence().associateWith { opts.getString(it) } }
        val errors = o.optJSONArray("errors")?.let { a ->
            List(a.length()) { a.getJSONObject(it).let { e -> JobError(e.optString("file"), e.optString("code"), e.optString("detail")) } }
        }
        return JobRecord(
            id = o.getString("id"),
            kind = o.getString("kind"),
            inputs = strings("inputs"),
            options = options ?: emptyMap(),
            state = runCatching { JobState.valueOf(o.getString("state")) }.getOrDefault(JobState.FAILED),
            createdAt = o.optLong("createdAt"),
            finishedAt = o.optLong("finishedAt"),
            outputs = strings("outputs"),
            errors = errors ?: emptyList(),
        )
    }
}
