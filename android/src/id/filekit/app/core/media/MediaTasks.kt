package id.filekit.app.core.media

import id.filekit.app.core.FileOps
import id.filekit.app.core.Trash
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import java.io.File

private fun baseName(file: File) = file.name.substringBeforeLast('.', file.name)

/**
 * "name (suffix).ext" next to the source. With [keepOriginal] off, the source goes to the
 * FileKit trash and the result takes its base name (and the source path when the extension
 * is the same).
 */
internal fun placeMedia(
    temp: File, source: File, ext: String, suffix: String,
    keepOriginal: Boolean, storageRoot: File,
): File {
    val dir = source.parentFile ?: throw MediaUnreadable("no folder")
    if (!keepOriginal) {
        if (Trash(storageRoot).moveIn(listOf(source)).isEmpty()) {
            val target = if (source.extension.equals(ext, ignoreCase = true)) source
            else File(dir, FileOps.freeName(dir, "${baseName(source)}.$ext"))
            Outputs.moveOrCopy(temp, target)
            return target
        }
    }
    return Outputs.place(temp, dir, "${baseName(source)} ($suffix).$ext")
}

private fun jobError(source: File, e: Exception): JobError = when (e) {
    is MediaNoAudio -> JobError(source.name, "media_no_audio")
    is MediaUnsupported -> JobError(source.name, "media_unsupported", e.message.orEmpty())
    is VideoNeedsAndroid -> JobError(source.name, "video_needs_android")
    is MediaUnreadable -> JobError(source.name, "media_unreadable", e.message.orEmpty())
    else -> JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)
}

/** Convert (or compress, when the format stays the same) audio files to M4A/AAC or WAV. */
class AudioTask(
    private val registry: Registry,
    sources: List<File>,
    private val targetId: String,
    private val level: Level,
    private val mono: Boolean,
    private val keepOriginal: Boolean,
    private val storageRoot: File,
    /** Compress: a result that is not smaller is not kept. */
    private val shrink: Boolean = false,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = buildMap {
        put("to", targetId)
        put("level", level.name.lowercase())
        if (mono) put("mono", "true")
        put("keep_original", keepOriginal.toString())
    }

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        var before = 0L
        var after = 0L
        val target = if (targetId == AudioTarget.WAV.id) AudioTarget.WAV else AudioTarget.AAC
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            val format = registry.formatOf(source)
            if (format == null || format.kind != "audio") {
                errors += JobError(source.name, "not_audio")
                return@forEachIndexed
            }
            try {
                val size = source.length()
                val temp = File(ctx.workspace, "out-$index.${target.ext}")
                MediaOps.transcodeAudio(source, temp, target.id, level, mono, 0L, 0L) { ctx.checkCancelled() }
                ctx.checkCancelled()
                if (shrink && temp.length() >= size) {
                    temp.delete()
                    errors += JobError(source.name, "not_smaller")
                    return@forEachIndexed
                }
                val suffix = if (shrink || format.id == target.id) "compressed" else "converted"
                val out = placeMedia(temp, source, target.ext, suffix, keepOriginal, storageRoot)
                outputs += out
                if (shrink) { before += size; after += out.length() }
            } catch (e: CancelledException) {
                throw e
            } catch (e: OutOfMemoryError) {
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                errors += jobError(source, e)
            }
        }
        if (inputs.isNotEmpty()) ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors, before, after)
    }

    companion object { const val KIND = "audio" }
}

/**
 * Video tool: encode to MP4 (H.264 + AAC) with an optional trim, or take the audio track
 * out as M4A or WAV. Trim times are in microseconds; 0 means the start or the end.
 */
class VideoTask(
    private val registry: Registry,
    sources: List<File>,
    private val mode: Mode,
    private val level: Level,
    private val startUs: Long,
    private val endUs: Long,
    private val keepOriginal: Boolean,
    private val storageRoot: File,
    /** Compress: a result that is not smaller is not kept. */
    private val shrink: Boolean = false,
) : JobTask {

    enum class Mode(val id: String, val ext: String) {
        MP4("mp4", "mp4"),
        AUDIO_M4A("aac", "m4a"),
        AUDIO_WAV("wav", "wav"),
    }

    override val kind = KIND
    override val inputs = sources
    override val options = buildMap {
        put("mode", mode.name.lowercase())
        put("level", level.name.lowercase())
        if (startUs > 0) put("start_us", startUs.toString())
        if (endUs > 0) put("end_us", endUs.toString())
        put("keep_original", keepOriginal.toString())
    }

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        var before = 0L
        var after = 0L
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            val format = registry.formatOf(source)
            if (format == null || format.kind != "video") {
                errors += JobError(source.name, "not_video")
                return@forEachIndexed
            }
            try {
                val size = source.length()
                val temp = File(ctx.workspace, "out-$index.${mode.ext}")
                val out = when (mode) {
                    Mode.MP4 -> {
                        MediaOps.transcodeVideo(source, temp, level, startUs, endUs, ctx.workspace) { ctx.checkCancelled() }
                        ctx.checkCancelled()
                        if (shrink && temp.length() >= size) {
                            temp.delete()
                            errors += JobError(source.name, "not_smaller")
                            return@forEachIndexed
                        }
                        val trimmed = startUs > 0 || endUs > 0
                        val suffix = when {
                            trimmed -> "trimmed"
                            shrink || format.id == "mp4" -> "compressed"
                            else -> "converted"
                        }
                        placeMedia(temp, source, "mp4", suffix, keepOriginal, storageRoot)
                    }
                    Mode.AUDIO_M4A, Mode.AUDIO_WAV -> {
                        val target = if (mode == Mode.AUDIO_WAV) AudioTarget.WAV else AudioTarget.AAC
                        MediaOps.transcodeAudio(source, temp, target.id, level, false, startUs, endUs) { ctx.checkCancelled() }
                        ctx.checkCancelled()
                        placeMedia(temp, source, target.ext, "audio", keepOriginal, storageRoot)
                    }
                }
                outputs += out
                if (shrink) { before += size; after += out.length() }
            } catch (e: CancelledException) {
                throw e
            } catch (e: OutOfMemoryError) {
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                errors += jobError(source, e)
            }
        }
        if (inputs.isNotEmpty()) ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors, before, after)
    }

    companion object { const val KIND = "video" }
}
