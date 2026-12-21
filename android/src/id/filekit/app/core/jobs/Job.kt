package id.filekit.app.core.jobs

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

enum class JobState { QUEUED, RUNNING, DONE, FAILED, CANCELLED;
    val finished get() = this == DONE || this == FAILED || this == CANCELLED
}

/**
 * One job as kept in the history (spec/CONVERSIONS.md#jobs): tool, inputs, outputs,
 * options, time, result. [errors] are per-file problems: one failing file does not
 * stop a batch, so a DONE job can still carry errors.
 */
data class JobRecord(
    val id: String,
    val kind: String,
    val inputs: List<String>,
    val options: Map<String, String>,
    val state: JobState,
    val createdAt: Long,
    val finishedAt: Long = 0L,
    val outputs: List<String> = emptyList(),
    val errors: List<JobError> = emptyList(),
)

/** A problem with one input, in words the UI can show: [code] maps to a string resource. */
data class JobError(val file: String, val code: String, val detail: String = "")

data class Progress(
    val fileIndex: Int,
    val fileCount: Int,
    val fileName: String,
    /** 0..1 over the whole job. */
    val overall: Float,
)

class CancelledException : RuntimeException()

/** What a running task may use: its private workspace, the cancel flag and progress. */
class JobContext(
    val workspace: File,
    private val cancelled: AtomicBoolean,
    private val onProgress: (Progress) -> Unit,
) {
    val isCancelled get() = cancelled.get()

    /** The same job with its own progress, for a task that runs other tasks. */
    fun part(onProgress: (Progress) -> Unit) = JobContext(workspace, cancelled, onProgress)

    /** Call often (every chunk, every file); throws once the user cancels. */
    fun checkCancelled() {
        if (cancelled.get()) throw CancelledException()
    }

    fun report(progress: Progress) = onProgress(progress)
}

/** The work of one job. Must delete its partial output before letting [CancelledException] out. */
interface JobTask {
    val kind: String
    val inputs: List<File>
    val options: Map<String, String>

    /** Runs on the engine thread. Returns the outputs and the per-file errors. */
    fun run(ctx: JobContext): JobResult
}

/**
 * [bytesBefore] / [bytesAfter]: total size of the inputs that produced a smaller output and of
 * those outputs, for tools that shrink files (the "saved" line of the batch summary).
 */
data class JobResult(
    val outputs: List<File>,
    val errors: List<JobError>,
    val bytesBefore: Long = 0,
    val bytesAfter: Long = 0,
)
