package id.filekit.app.ui

import android.content.Context
import id.filekit.app.R
import id.filekit.app.core.compress.CompressTask
import id.filekit.app.core.convert.ConvertTask
import id.filekit.app.core.image.ImageEditTask
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobRecord
import id.filekit.app.core.jobs.JobState
import id.filekit.app.core.jobs.TransferTask

/** Words for jobs: title, state and errors in the current language. */
object JobText {

    fun title(context: Context, record: JobRecord): String {
        val n = record.inputs.size
        if (record.kind == ConvertTask.KIND) {
            val to = record.options["to"]?.let { Registry.get(context).formats[it]?.name } ?: record.options["to"].orEmpty()
            return context.resources.getQuantityString(R.plurals.job_convert, n, n, to)
        }
        if (record.kind == CompressTask.KIND) return context.resources.getQuantityString(R.plurals.job_compress, n, n)
        if (record.kind == ImageEditTask.KIND) return context.resources.getQuantityString(R.plurals.job_image_edit, n, n)
        val res = when (record.kind) {
            TransferTask.KIND_COPY -> R.plurals.job_copy
            TransferTask.KIND_MOVE -> R.plurals.job_move
            else -> return record.kind
        }
        return context.resources.getQuantityString(res, n, n)
    }

    fun state(context: Context, state: JobState): String = context.getString(
        when (state) {
            JobState.QUEUED -> R.string.state_queued
            JobState.RUNNING -> R.string.state_running
            JobState.DONE -> R.string.state_done
            JobState.FAILED -> R.string.state_failed
            JobState.CANCELLED -> R.string.state_cancelled
        },
    )

    fun error(context: Context, error: JobError): String {
        val text = when (error.code) {
            "missing" -> context.getString(R.string.job_error_missing)
            "into_itself" -> context.getString(R.string.job_error_into_itself)
            "same_folder" -> context.getString(R.string.job_error_same_folder)
            "source_kept" -> context.getString(R.string.job_error_source_kept)
            "interrupted" -> context.getString(R.string.job_error_interrupted)
            "no_route" -> context.getString(R.string.job_error_no_route)
            "too_large" -> context.getString(R.string.job_error_too_large)
            "unreadable" -> context.getString(R.string.job_error_unreadable)
            "compress_unsupported" -> context.getString(R.string.job_error_compress_unsupported)
            "not_smaller" -> context.getString(R.string.job_error_not_smaller)
            "already_under_target" -> context.getString(R.string.job_error_under_target, size(context, error.detail))
            "target_missed" -> context.getString(R.string.job_error_target_missed, size(context, error.detail))
            else -> context.getString(R.string.error_failed, error.detail.ifBlank { error.code })
        }
        return if (error.file.isBlank()) text else "${error.file}: $text"
    }

    private fun size(context: Context, bytes: String) =
        android.text.format.Formatter.formatShortFileSize(context, bytes.toLongOrNull() ?: 0L)
}
