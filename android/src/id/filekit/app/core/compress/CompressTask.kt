package id.filekit.app.core.compress

import id.filekit.app.core.Trash
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.image.ExifCopy
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import java.io.File

/**
 * Compresses images in their own format (JPEG, WebP, PNG). A result that is not smaller
 * than the original is not written. With "keep original" off, the original goes to the
 * FileKit trash and the result takes its name.
 */
class CompressTask(
    private val registry: Registry,
    sources: List<File>,
    private val opts: CompressOptions,
    private val storageRoot: File,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = opts.toMap()

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        var before = 0L
        var after = 0L
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            try {
                val size = source.length()
                compressOne(source, ctx, errors)?.let { outputs += it; before += size; after += it.length() }
            } catch (e: CancelledException) {
                throw e
            } catch (e: ImageCodec.UnreadableImage) {
                errors += JobError(source.name, "unreadable", e.message.orEmpty())
            } catch (e: OutOfMemoryError) {
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                errors += JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)
            }
        }
        ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors, before, after)
    }

    private fun compressOne(source: File, ctx: JobContext, errors: MutableList<JobError>): File? {
        val format = registry.formatOf(source)
        if (format == null || format.id !in ImageCompression.SUPPORTED) {
            errors += JobError(source.name, "compress_unsupported")
            return null
        }
        val size = source.length()
        if (opts.targetBytes > 0 && size <= opts.targetBytes) {
            errors += JobError(source.name, "already_under_target", size.toString())
            return null
        }

        val bitmap = ImageCodec.decode(source, format.id)
        ctx.checkCancelled()
        val bytes = try {
            when {
                opts.targetBytes > 0 -> ImageCompression.fitTarget(bitmap, format.id, opts.targetBytes).let { (b, fit) ->
                    if (!fit) errors += JobError(source.name, "target_missed", b.size.toString())
                    b
                }
                opts.custom != null -> ImageCompression.encode(bitmap, format.id, opts.custom)
                else -> ImageCompression.encode(bitmap, format.id, ImageCompression.preset(opts.level ?: Level.MEDIUM, format.id))
            }
        } finally {
            bitmap.recycle()
        }
        ctx.checkCancelled()
        if (bytes.size >= size) {
            errors += JobError(source.name, "not_smaller")
            return null
        }

        val ext = source.extension.ifEmpty { format.extensions.first() }
        val temp = File(ctx.workspace, "out.$ext")
        temp.writeBytes(bytes)
        if (!opts.stripMetadata) ExifCopy.copy(source, temp, format.id)
        ctx.checkCancelled()

        val dir = source.parentFile ?: return null
        if (!opts.keepOriginal) {
            // Replace: the original goes to the trash (restorable), the result takes its place.
            if (Trash(storageRoot).moveIn(listOf(source)).isEmpty()) {
                Outputs.moveOrCopy(temp, source)
                return source
            }
        }
        val base = source.name.substringBeforeLast('.', source.name)
        return Outputs.place(temp, dir, "$base (compressed).$ext")
    }

    companion object {
        const val KIND = "compress"
    }
}
