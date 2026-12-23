package id.filekit.app.core.jobs

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import id.filekit.app.core.FileOps
import id.filekit.app.core.Recents
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs jobs one at a time on a background thread. Each job gets a fresh workspace in the
 * app cache, deleted afterwards. Listeners hear about changes on the main thread; progress
 * is throttled. JobService keeps the process alive while anything is queued or running.
 */
object JobEngine {

    fun interface Listener {
        /** [finished] is set when a job just ended. */
        fun onJobsChanged(finished: JobRecord?)
    }

    class Active internal constructor(
        @Volatile var record: JobRecord,
        internal val task: JobTask,
    ) {
        internal val cancelled = AtomicBoolean()
        @Volatile var progress: Progress? = null
            internal set
    }

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "filekit-jobs") }
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val active = mutableListOf<Active>()
    private var lastProgressPost = 0L

    private lateinit var appContext: Context
    lateinit var history: JobHistory
        private set

    @Synchronized
    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        history = JobHistory(File(appContext.filesDir, "jobs.json"))
        history.markInterrupted(System.currentTimeMillis())
        // Workspaces and other temporary files of a process that died are stale.
        id.filekit.app.core.AppData.clearCache(appContext)
    }

    fun addListener(l: Listener) { listeners += l }
    fun removeListener(l: Listener) { listeners -= l }

    /** Running job first, then the queue. */
    @Synchronized
    fun snapshot(): List<Active> = active.toList()

    val isIdle: Boolean @Synchronized get() = active.isEmpty()

    fun submit(context: Context, task: JobTask): String {
        init(context)
        val record = JobRecord(
            id = UUID.randomUUID().toString(),
            kind = task.kind,
            inputs = task.inputs.map { it.absolutePath },
            options = task.options,
            state = JobState.QUEUED,
            createdAt = System.currentTimeMillis(),
        )
        val job = Active(record, task)
        synchronized(this) { active += job }
        history.put(record)
        // The service keeps the process alive and shows progress; it stops itself when idle.
        val service = Intent().setClassName(appContext, SERVICE)
        if (Build.VERSION.SDK_INT >= 26) appContext.startForegroundService(service) else appContext.startService(service)
        post(null)
        executor.execute { run(job) }
        return record.id
    }

    fun cancel(id: String) {
        synchronized(this) { active.firstOrNull { it.record.id == id } }?.cancelled?.set(true)
        post(null)
    }

    private fun run(job: Active) {
        if (job.cancelled.get()) return finish(job, JobState.CANCELLED, JobResult(emptyList(), emptyList()))
        job.record = job.record.copy(state = JobState.RUNNING)
        history.put(job.record)
        post(null)

        val workspace = File(workspaceRoot(), job.record.id).apply { mkdirs() }
        val ctx = JobContext(workspace, job.cancelled) { p ->
            job.progress = p
            val now = SystemClock.uptimeMillis()
            if (now - lastProgressPost >= PROGRESS_INTERVAL_MS) {
                lastProgressPost = now
                post(null)
            }
        }
        try {
            val result = job.task.run(ctx)
            val state = when {
                job.cancelled.get() -> JobState.CANCELLED
                result.outputs.isEmpty() && result.errors.isNotEmpty() -> JobState.FAILED
                else -> JobState.DONE
            }
            finish(job, state, result)
        } catch (e: CancelledException) {
            finish(job, JobState.CANCELLED, JobResult(emptyList(), emptyList()))
        } catch (e: OutOfMemoryError) {
            finish(job, JobState.FAILED, JobResult(emptyList(), listOf(JobError("", "too_large"))))
        } catch (e: StackOverflowError) { // hostile nesting: the job fails, the app stays
            finish(job, JobState.FAILED, JobResult(emptyList(), listOf(JobError("", "failed", "nested too deep"))))
        } catch (e: Exception) {
            finish(job, JobState.FAILED, JobResult(emptyList(), listOf(JobError("", "failed", e.message ?: e.javaClass.simpleName))))
        } finally {
            FileOps.deleteTree(workspace)
        }
    }

    private fun finish(job: Active, state: JobState, result: JobResult) {
        val record = job.record.copy(
            state = state,
            finishedAt = System.currentTimeMillis(),
            outputs = result.outputs.map { it.absolutePath },
            errors = result.errors,
            options = if (result.bytesBefore > 0) job.record.options +
                mapOf(BYTES_BEFORE to result.bytesBefore.toString(), BYTES_AFTER to result.bytesAfter.toString())
            else job.record.options,
        )
        job.record = record
        history.put(record)
        if (state == JobState.DONE) {
            val recents = Recents(appContext)
            result.outputs.filter { it.isFile }.forEach(recents::add)
        }
        synchronized(this) { active -= job }
        post(record)
    }

    private fun post(finished: JobRecord?) {
        main.post { listeners.forEach { it.onJobsChanged(finished) } }
    }

    private fun workspaceRoot() = File(appContext.cacheDir, "jobs")

    const val BYTES_BEFORE = "bytes_before"
    const val BYTES_AFTER = "bytes_after"
    private const val PROGRESS_INTERVAL_MS = 150L
    private const val SERVICE = "id.filekit.app.JobService"
}
