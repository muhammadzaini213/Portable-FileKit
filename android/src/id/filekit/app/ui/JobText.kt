package id.filekit.app.ui

import android.content.Context
import id.filekit.app.core.formatSize
import id.filekit.app.R
import id.filekit.app.core.jobs.JobEngine
import id.filekit.app.core.compress.CompressTask
import id.filekit.app.core.convert.ConvertTask
import id.filekit.app.core.archive.CreateArchiveTask
import id.filekit.app.core.archive.ExtractArchiveTask
import id.filekit.app.core.image.ImageEditTask
import id.filekit.app.core.pdf.CompressPdfTask
import id.filekit.app.core.pdf.ImagesToPdfTask
import id.filekit.app.core.pdf.MergePdfTask
import id.filekit.app.core.pdf.PdfEditTask
import id.filekit.app.core.pdf.PdfToImagesTask
import id.filekit.app.core.pdf.SplitPdfTask
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobRecord
import id.filekit.app.core.jobs.JobState
import id.filekit.app.core.jobs.TransferTask
import id.filekit.app.core.media.AudioTask
import id.filekit.app.core.media.VideoTask

/** Words for jobs: title, state and errors in the current language. */
object JobText {

    fun title(context: Context, record: JobRecord): String {
        val n = record.inputs.size
        if (record.kind == ConvertTask.KIND) {
            val to = record.options["to"]?.let { Registry.get(context).formats[it]?.name } ?: record.options["to"].orEmpty()
            return context.resources.getQuantityString(R.plurals.job_convert, n, n, to)
        }
        if (record.kind == CompressTask.KIND) return context.resources.getQuantityString(R.plurals.job_compress, n, n)
        if (record.kind == id.filekit.app.core.meta.MetadataTask.KIND) return context.resources.getQuantityString(R.plurals.job_metadata, n, n)
        if (record.kind == ImageEditTask.KIND) return context.resources.getQuantityString(R.plurals.job_image_edit, n, n)
        if (record.kind == CreateArchiveTask.KIND) return context.resources.getQuantityString(R.plurals.job_archive_create, n, n)
        if (record.kind == ExtractArchiveTask.KIND) return context.resources.getQuantityString(R.plurals.job_archive_extract, n, n)
        if (record.kind == AudioTask.KIND) return context.resources.getQuantityString(R.plurals.job_audio, n, n)
        if (record.kind == id.filekit.app.core.codes.CreateCodesTask.KIND) {
            val count = record.options["count"]?.toIntOrNull() ?: 1
            return context.resources.getQuantityString(R.plurals.job_codes, count, count)
        }
        if (record.kind == id.filekit.app.core.scan.ScanTask.KIND) return context.resources.getQuantityString(R.plurals.job_scan, n, n)
        if (record.kind == id.filekit.app.core.ocr.OcrTask.KIND) return context.resources.getQuantityString(R.plurals.job_ocr, n, n)
        if (record.kind == VideoTask.KIND) return context.resources.getQuantityString(R.plurals.job_video, n, n)
        if (record.kind == id.filekit.app.core.media.FramesTask.KIND) return context.resources.getQuantityString(R.plurals.job_frames, n, n)
        if (record.kind == id.filekit.app.core.media.SlideshowTask.KIND) return context.resources.getQuantityString(R.plurals.job_slideshow, n, n)
        val pdfRes = when (record.kind) {
            ImagesToPdfTask.KIND -> R.plurals.job_images_to_pdf
            PdfToImagesTask.KIND -> R.plurals.job_pdf_to_images
            MergePdfTask.KIND -> R.plurals.job_merge_pdf
            PdfEditTask.KIND -> R.plurals.job_pdf_edit
            SplitPdfTask.KIND -> R.plurals.job_split_pdf
            id.filekit.app.core.pdf.ProtectPdfTask.KIND -> R.plurals.job_protect_pdf
            id.filekit.app.core.pdf.UnlockPdfTask.KIND -> R.plurals.job_unlock_pdf
            id.filekit.app.core.pdf.StampPdfTask.KIND_NUMBERS -> R.plurals.job_number_pdf
            id.filekit.app.core.pdf.StampPdfTask.KIND_WATERMARK -> R.plurals.job_watermark_pdf
            id.filekit.app.core.pdf.StampPdfTask.KIND_SIGN -> R.plurals.job_sign_pdf
            id.filekit.app.core.pdf.RedactPdfTask.KIND -> R.plurals.job_redact_pdf
            CompressPdfTask.KIND -> R.plurals.job_compress_pdf
            else -> 0
        }
        if (pdfRes != 0) return context.resources.getQuantityString(pdfRes, n, n)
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

    /**
     * Batch summary (spec/CONVERSIONS.md#jobs): how many files went through, how many had a
     * problem, and for tools that shrink files, how much space was saved.
     */
    fun summary(context: Context, record: JobRecord): String {
        if (record.state != JobState.DONE && record.state != JobState.FAILED) return state(context, record.state)
        val total = record.inputs.size
        val problems = record.errors.map { it.file }.filter { it.isNotBlank() }.distinct().size
        val ok = (total - problems).coerceAtLeast(0)
        val lines = mutableListOf<String>()
        lines += when {
            total <= 1 && problems == 0 -> state(context, record.state)
            problems == 0 -> context.resources.getQuantityString(R.plurals.job_summary_all, total, total)
            else -> context.resources.getQuantityString(R.plurals.job_summary_done, total, ok, total) + " · " +
                context.resources.getQuantityString(R.plurals.job_summary_problems, problems, problems)
        }
        val before = record.options[JobEngine.BYTES_BEFORE]?.toLongOrNull() ?: 0L
        val after = record.options[JobEngine.BYTES_AFTER]?.toLongOrNull() ?: 0L
        if (before > 0 && after in 0 until before) {
            val f = ::formatSize
            lines += context.getString(R.string.job_summary_saved, f(before - after), f(before), f(after))
        }
        return lines.joinToString("\n")
    }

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
            "margins_too_large" -> context.getString(R.string.job_error_margins_too_large)
            "not_image" -> context.getString(R.string.job_error_not_image)
            "not_pdf" -> context.getString(R.string.job_error_not_pdf)
            "code_empty" -> context.getString(R.string.job_error_code_empty)
            "code_digits" -> context.getString(R.string.job_error_code_digits)
            "code_length" -> context.getString(R.string.job_error_code_length)
            "code_check" -> context.getString(R.string.job_error_code_check)
            "code_chars" -> context.getString(R.string.job_error_code_chars)
            "code_too_long" -> context.getString(R.string.job_error_code_too_long)
            "ocr_not_scannable" -> context.getString(R.string.job_error_ocr_not_scannable)
            "pdf_encrypted" -> context.getString(R.string.job_error_pdf_encrypted)
            "metadata_unsupported" -> context.getString(R.string.job_error_metadata_unsupported)
            "pdf_already_protected" -> context.getString(R.string.job_error_pdf_already_protected)
            "pdf_wrong_password" -> context.getString(R.string.job_error_pdf_wrong_password)
            "pdf_not_protected" -> context.getString(R.string.job_error_pdf_not_protected)
            "pdf_unreadable" -> context.getString(R.string.job_error_pdf_unreadable)
            "pdf_no_pages" -> context.getString(R.string.job_error_pdf_no_pages)
            "pdf_bad_range" -> context.getString(R.string.job_error_pdf_bad_range, error.detail.toIntOrNull() ?: 0)
            "not_archive" -> context.getString(R.string.job_error_not_archive)
            "archive_password" -> context.getString(R.string.job_error_archive_password)
            "archive_unsafe" -> context.getString(R.string.job_error_archive_unsafe, error.detail)
            "archive_bomb" -> context.getString(R.string.job_error_archive_bomb)
            "archive_needs_android" -> context.getString(R.string.archive_needs_android)
            "video_needs_android" -> context.getString(R.string.video_needs_android)
            "archive_unreadable" -> context.getString(R.string.job_error_archive_unreadable)
            "not_audio" -> context.getString(R.string.job_error_not_audio)
            "not_video" -> context.getString(R.string.job_error_not_video)
            "media_no_audio" -> context.getString(R.string.job_error_media_no_audio)
            "media_no_video" -> context.getString(R.string.job_error_media_no_video)
            "media_trim" -> context.getString(R.string.job_error_media_trim)
            "frames_too_many" -> context.getString(R.string.job_error_frames_too_many)
            "frames_length" -> context.getString(R.string.job_error_frames_length)
            "not_an_image" -> context.getString(R.string.job_error_not_an_image)
            "media_unsupported" -> context.getString(R.string.job_error_media_unsupported)
            "media_unreadable" -> context.getString(R.string.job_error_media_unreadable)
            "plugin_missing" -> context.getString(R.string.job_error_plugin_missing)
            "plugin_crashed" -> context.getString(R.string.job_error_plugin_crashed)
            "plugin_unsupported" -> context.getString(R.string.job_error_plugin_unsupported)
            "plugin_unreadable" -> context.getString(R.string.job_error_plugin_unreadable)
            "plugin_busy" -> context.getString(R.string.job_error_plugin_busy)
            "plugin_failed" -> context.getString(R.string.job_error_plugin_failed, error.detail.ifBlank { "?" })
            else -> context.getString(R.string.error_failed, error.detail.ifBlank { error.code })
        }
        return if (error.file.isBlank()) text else "${error.file}: $text"
    }

    private fun size(context: Context, bytes: String) =
        formatSize(bytes.toLongOrNull() ?: 0L)
}
