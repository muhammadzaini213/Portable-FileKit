package id.filekit.app.core.scan

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import id.filekit.app.core.pdf.ImageSource
import id.filekit.app.core.pdf.Paper
import id.filekit.app.core.pdf.PdfRender
import id.filekit.app.core.pdf.Sheet
import java.io.File

/** The parts of the scanner that draw: the page found in a picture, straightened and coloured. */
object ScanImage {
    /** Pictures are read at most this large: enough for a page at 250 dpi, and it fits a phone's memory. */
    const val LOAD_SIDE = 3000

    /** The corners of the page in [bitmap] (spec/SCANNER.md, step 1). */
    fun corners(bitmap: Bitmap): List<Pt> {
        val (w, h) = DocScan.smallSize(bitmap.width, bitmap.height)
        val small = if (w == bitmap.width && h == bitmap.height) bitmap else Bitmap.createScaledBitmap(bitmap, w, h, false)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== bitmap) small.recycle()
        return DocScan.corners(pixels, w, h)
    }

    /** The page inside [corners] as an upright rectangle (step 2). */
    fun straighten(bitmap: Bitmap, corners: List<Pt>): Bitmap {
        val (w, h) = DocScan.pageSize(corners, bitmap.width, bitmap.height)
        val src = FloatArray(8)
        corners.forEachIndexed { i, p ->
            src[2 * i] = (p.x * bitmap.width).toFloat()
            src[2 * i + 1] = (p.y * bitmap.height).toFloat()
        }
        val dst = floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat())
        val matrix = Matrix()
        if (!matrix.setPolyToPoly(src, 0, dst, 0, 4)) throw IllegalArgumentException("corners in a line")
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(android.graphics.Color.WHITE)
            drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }
        return out
    }

    /** Grey or black and white, in place (step 3). */
    fun colour(bitmap: Bitmap, colour: ScanColour) {
        if (colour == ScanColour.COLOUR) return
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        for (i in pixels.indices) pixels[i] = DocScan.grey(pixels[i])
        if (colour == ScanColour.BLACK_WHITE) DocScan.blackWhiteInPlace(pixels, w, h)
        for (i in pixels.indices) {
            val g = pixels[i]
            pixels[i] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    fun saveJpeg(bitmap: Bitmap, file: File) {
        file.outputStream().use { if (!bitmap.compress(Bitmap.CompressFormat.JPEG, DocScan.JPEG_QUALITY, it)) throw java.io.IOException("cannot write JPEG") }
    }

    /** A photo from the camera, upright: [turn] is the sensor's orientation in degrees. */
    fun fromCamera(jpeg: ByteArray, turn: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= LOAD_SIDE) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw java.io.IOException("cannot decode the photo")
        if (turn % 360 == 0) return bitmap
        val m = Matrix().apply { postRotate(turn.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true).also { if (it !== bitmap) bitmap.recycle() }
    }
}

/**
 * Straightened pages (JPEG files from the scanner screen) → one PDF in [folder] called [name].
 * The pages are FileKit's own files and are removed afterwards.
 */
class ScanTask(
    pages: List<File>,
    private val folder: File,
    private val name: String,
    private val colour: ScanColour,
    private val paper: Paper,
) : JobTask {
    override val kind = KIND
    override val inputs = pages
    override val options = mapOf("colour" to colour.code, "page_size" to paper.name.lowercase(), "name" to name)

    override fun run(ctx: JobContext): JobResult {
        val label = "$name.pdf"
        try {
            val ready = inputs.mapIndexed { index, page ->
                ctx.checkCancelled()
                ctx.report(Progress(index, inputs.size, label, index * 0.5f / inputs.size))
                if (colour == ScanColour.COLOUR) page
                else {
                    val bitmap = BitmapFactory.decodeFile(page.path) ?: throw java.io.IOException("cannot read page ${index + 1}")
                    ScanImage.colour(bitmap, colour)
                    File(ctx.workspace, "page-$index.jpg").also { ScanImage.saveJpeg(bitmap, it); bitmap.recycle() }
                }
            }
            val temp = File(ctx.workspace, "scan.pdf")
            val sources = ready.map { ImageSource(it, "jpg") }
            PdfRender.imagesToPdf(temp, sources, Sheet(paper = paper)) { index ->
                ctx.checkCancelled()
                ctx.report(Progress(index, inputs.size, label, 0.5f + index * 0.5f / inputs.size))
            }
            if (!folder.isDirectory) return JobResult(emptyList(), listOf(JobError(label, "failed", "no folder")))
            val output = Outputs.place(temp, folder, label)
            ctx.report(Progress(inputs.size - 1, inputs.size, label, 1f))
            return JobResult(listOf(output), emptyList())
        } catch (e: CancelledException) {
            throw e
        } catch (e: OutOfMemoryError) {
            return JobResult(emptyList(), listOf(JobError(label, "too_large")))
        } catch (e: Exception) {
            return JobResult(emptyList(), listOf(JobError(label, "failed", e.message ?: e.javaClass.simpleName)))
        } finally {
            inputs.firstOrNull()?.parentFile?.takeIf { it.name.startsWith(PAGES_PREFIX) }?.deleteRecursively()
        }
    }

    companion object {
        const val KIND = "scan"
        /** The folders of pages waiting for a PDF, in the app's cache. */
        const val PAGES_PREFIX = "scan-"
    }
}
