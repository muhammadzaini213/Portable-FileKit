package id.filekit.app.core.image

import id.filekit.app.core.convert.Registry
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import java.io.File

/**
 * Image tools (resize, crop, rotate/flip, remove metadata) on each input. The output keeps
 * the input's format when FileKit can write it, otherwise it becomes JPEG (HEIC, AVIF).
 * Removing metadata alone never re-encodes JPEG, PNG or WebP.
 */
class ImageEditTask(
    private val registry: Registry,
    sources: List<File>,
    private val edit: ImageEdit,
    private val quality: Int = QUALITY,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = edit.toOptions()

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            try {
                outputs += editOne(source, ctx)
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
        return JobResult(outputs, errors)
    }

    private fun editOne(source: File, ctx: JobContext): File {
        val from = registry.formatOf(source)?.takeIf { it.kind == "image" } ?: throw UnsupportedImage()
        val target = if (from.id in WRITABLE) from else registry.formats.getValue("jpg")
        val ext = if (target.id == from.id) source.extension.ifEmpty { target.extensions.first() } else target.extensions.first()
        val temp = File(ctx.workspace, "out.$ext")

        if (!edit.changesPixels && target.id == from.id && from.id in MetadataStripper.SUPPORTED) {
            temp.outputStream().use { MetadataStripper.strip(from.id, source, it) }
        } else {
            val edited = edit.apply(ImageCodec.decode(source, from.id))
            ctx.checkCancelled()
            temp.outputStream().use { ImageCodec.encode(edited, target.id, quality, it) }
            edited.recycle()
            if (!edit.stripMetadata) ExifCopy.copy(source, temp, target.id)
        }
        ctx.checkCancelled()
        return place(temp, source, ext)
    }

    private fun place(temp: File, source: File, ext: String): File {
        val dir = source.parentFile ?: throw UnsupportedImage()
        val base = source.name.substringBeforeLast('.', source.name)
        return Outputs.place(temp, dir, "$base (edited).$ext")
    }

    private class UnsupportedImage : RuntimeException("not an image FileKit can edit")

    companion object {
        const val KIND = "image_edit"
        const val QUALITY = 92

        /** Formats the image engine writes; anything else (HEIC, AVIF) is saved as JPEG. */
        val WRITABLE = setOf("jpg", "png", "webp", "bmp", "ico", "gif", "tiff")
    }
}
