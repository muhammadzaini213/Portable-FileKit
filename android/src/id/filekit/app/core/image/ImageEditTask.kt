package id.filekit.app.core.image

import android.media.ExifInterface
import id.filekit.app.core.FileOps
import id.filekit.app.core.convert.Format
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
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
            if (!edit.stripMetadata) copyExif(source, temp, target)
        }
        ctx.checkCancelled()
        return place(temp, source, ext)
    }

    /** Re-encoding drops all metadata; put the common EXIF and GPS tags back when asked to keep them. */
    private fun copyExif(source: File, output: File, target: Format) {
        if (target.id !in setOf("jpg", "png", "webp")) return
        runCatching {
            val from = ExifInterface(source.path)
            val to = ExifInterface(output.path)
            for (tag in KEPT_TAGS) from.getAttribute(tag)?.let { to.setAttribute(tag, it) }
            to.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            to.saveAttributes()
        }
    }

    private fun place(temp: File, source: File, ext: String): File {
        val dir = source.parentFile ?: throw UnsupportedImage()
        val base = source.name.substringBeforeLast('.', source.name)
        val output = File(dir, FileOps.freeName(dir, "$base (edited).$ext"))
        if (!temp.renameTo(output)) {
            try {
                temp.copyTo(output)
            } catch (e: Exception) {
                output.delete()
                throw e
            } finally {
                temp.delete()
            }
        }
        return output
    }

    private class UnsupportedImage : RuntimeException("not an image FileKit can edit")

    companion object {
        const val KIND = "image_edit"
        const val QUALITY = 92

        /** Formats the image engine writes; anything else (HEIC, AVIF) is saved as JPEG. */
        val WRITABLE = setOf("jpg", "png", "webp", "bmp", "ico", "gif", "tiff")

        private val KEPT_TAGS = listOf(
            ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_SOFTWARE,
            ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT, ExifInterface.TAG_IMAGE_DESCRIPTION,
            ExifInterface.TAG_USER_COMMENT, ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_ISO_SPEED_RATINGS, ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE,
            "LensMake", "LensModel",
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP,
        )
    }
}
