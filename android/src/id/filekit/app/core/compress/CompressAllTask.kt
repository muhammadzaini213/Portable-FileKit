package id.filekit.app.core.compress

import id.filekit.app.core.convert.Registry
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.media.AudioTask
import id.filekit.app.core.media.VideoTask
import id.filekit.app.core.pdf.CompressPdfTask
import java.io.File

/**
 * Compresses images, PDFs, audio and video of one selection in one job, all at the same level
 * (spec/COMPRESSION.md). The task of each kind does its share. The same rules as
 * compress_tools.rs of the desktop app.
 */
class CompressAllTask internal constructor(
    private val parts: List<JobTask>,
    override val options: Map<String, String>,
) : JobTask {

    override val kind = CompressTask.KIND
    override val inputs = parts.flatMap { it.inputs }

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        var before = 0L
        var after = 0L
        var done = 0
        for (part in parts) {
            val offset = done
            val result = part.run(ctx.part { p ->
                ctx.report(p.copy(
                    fileIndex = offset + p.fileIndex,
                    fileCount = inputs.size,
                    overall = (offset + p.overall * part.inputs.size) / inputs.size,
                ))
            })
            outputs += result.outputs
            errors += result.errors
            before += result.bytesBefore
            after += result.bytesAfter
            done += part.inputs.size
        }
        return JobResult(outputs, errors, before, after)
    }

    companion object {
        /** The kinds that can be compressed, in the order in which they are done. */
        enum class Part { IMAGE, PDF, AUDIO, VIDEO }

        /** How [file] is compressed, or null. */
        fun partOf(registry: Registry, file: File): Part? {
            val format = registry.formatOf(file) ?: return null
            return when {
                format.id == "pdf" -> Part.PDF
                format.id in ImageCompression.SUPPORTED -> Part.IMAGE
                format.kind == "audio" -> Part.AUDIO
                format.kind == "video" -> Part.VIDEO
                else -> null
            }
        }

        fun of(registry: Registry, sources: List<File>, opts: CompressOptions, storageRoot: File): JobTask {
            val level = opts.level ?: Level.MEDIUM
            val groups = sources.groupBy { partOf(registry, it) ?: Part.IMAGE } // it names the ones it cannot use
            val parts = Part.values().mapNotNull { part ->
                val files = groups[part] ?: return@mapNotNull null
                when (part) {
                    Part.IMAGE -> CompressTask(registry, files, opts, storageRoot)
                    Part.PDF -> CompressPdfTask(registry, files, opts, storageRoot)
                    Part.AUDIO -> AudioTask(registry, files, "aac", level, false, opts.keepOriginal, storageRoot, shrink = true)
                    Part.VIDEO -> VideoTask(registry, files, VideoTask.Mode.MP4, level, 0L, 0L, opts.keepOriginal, storageRoot, shrink = true)
                }
            }
            // Only images or only PDFs keep their own name in the history.
            return parts.singleOrNull()?.takeIf { Part.IMAGE in groups || Part.PDF in groups } ?: CompressAllTask(parts, opts.toMap())
        }
    }
}
