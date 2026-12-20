package id.filekit.app.core.pdf

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import id.filekit.app.core.convert.image.ImageCodec
import java.io.File
import java.io.IOException
import kotlin.math.min
import kotlin.math.roundToInt

/** Page size choices for Images → PDF. Sizes are in PDF points (72 per inch). */
enum class PdfPageSize { A4, LETTER, FIT }

/** Page ranges like "1-3,5" over a document with [count] pages, returned as 0-based indices. */
object PageRanges {
    class BadRange : RuntimeException("page out of range")

    fun parse(spec: String, count: Int): List<Int> {
        val out = ArrayList<Int>()
        val parts = spec.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) throw BadRange()
        for (part in parts) {
            val dash = part.indexOf('-')
            if (dash < 0) {
                val p = part.toIntOrNull() ?: throw BadRange()
                if (p !in 1..count) throw BadRange()
                out += p - 1
            } else {
                val a = part.substring(0, dash).trim().toIntOrNull() ?: throw BadRange()
                val b = part.substring(dash + 1).trim().toIntOrNull() ?: throw BadRange()
                if (a !in 1..count || b !in 1..count) throw BadRange()
                val step = if (a <= b) 1 else -1
                var p = a
                while (true) {
                    out += p - 1
                    if (p == b) break
                    p += step
                }
            }
        }
        return out
    }
}

/** Renderers and writers built on the Android framework: PdfDocument and PdfRenderer. */
object PdfRender {

    // --- Images → PDF ---------------------------------------------------------

    /** Writes [images] as one page each into [out]. [onImage] runs per image (for cancel checks). */
    fun imagesToPdf(
        out: File,
        images: List<Pair<File, String>>,
        pageSize: PdfPageSize,
        onImage: (index: Int) -> Unit,
    ) {
        val pdf = PdfDocument()
        try {
            images.forEachIndexed { index, (file, formatId) ->
                onImage(index)
                val bitmap = ImageCodec.decode(file, formatId)
                try {
                    val page = when (pageSize) {
                        PdfPageSize.A4 -> 595 to 842
                        PdfPageSize.LETTER -> 612 to 792
                        PdfPageSize.FIT -> {
                            val w = (bitmap.width * 72.0 / 96.0).roundToInt().coerceIn(72, 14_400)
                            val h = (bitmap.height * 72.0 / 96.0).roundToInt().coerceIn(72, 14_400)
                            w to h
                        }
                    }
                    val (pw, ph) = page
                    val info = PdfDocument.PageInfo.Builder(pw, ph, index + 1).create()
                    val pageObj = pdf.startPage(info)
                    val canvas = pageObj.canvas
                    canvas.drawColor(Color.WHITE)
                    val scale = min(pw.toFloat() / bitmap.width, ph.toFloat() / bitmap.height)
                    val dw = bitmap.width * scale
                    val dh = bitmap.height * scale
                    canvas.drawBitmap(bitmap, (pw - dw) / 2f, (ph - dh) / 2f, null)
                    pdf.finishPage(pageObj)
                } finally {
                    bitmap.recycle()
                }
            }
            out.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
    }

    // --- PDF → images ---------------------------------------------------------

    /**
     * Renders each page of [pdf] at [dpi] and calls [onPage] with a fresh bitmap (the caller
     * does not need to recycle; it is recycled after the callback). Pages larger than
     * [MAX_RENDER_SIDE] are scaled down to fit memory.
     */
    fun renderPages(pdf: File, dpi: Int, onPage: (pageIndex: Int, pageCount: Int, bitmap: Bitmap) -> Unit) {
        open(pdf).use { renderer ->
            val count = renderer.pageCount
            for (i in 0 until count) {
                renderer.openPage(i).use { page ->
                    val scale = dpi / 72f
                    var w = (page.width * scale).roundToInt().coerceAtLeast(1)
                    var h = (page.height * scale).roundToInt().coerceAtLeast(1)
                    val maxSide = maxOf(w, h)
                    if (maxSide > MAX_RENDER_SIDE) {
                        val f = MAX_RENDER_SIDE.toFloat() / maxSide
                        w = (w * f).roundToInt().coerceAtLeast(1)
                        h = (h * f).roundToInt().coerceAtLeast(1)
                    }
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    val matrix = Matrix().apply { setScale(w / page.width.toFloat(), h / page.height.toFloat()) }
                    page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    try {
                        onPage(i, count, bitmap)
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        }
    }

    fun pageCount(pdf: File): Int = open(pdf).use { it.pageCount }

    /** A small preview of one page, longest side [maxSide] pixels. */
    fun thumbnail(pdf: File, pageIndex: Int, maxSide: Int): Bitmap? = runCatching {
        open(pdf).use { renderer ->
            if (pageIndex !in 0 until renderer.pageCount) return null
            renderer.openPage(pageIndex).use { page ->
                val f = maxSide.toFloat() / maxOf(page.width, page.height)
                val w = (page.width * f).roundToInt().coerceAtLeast(1)
                val h = (page.height * f).roundToInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                val matrix = Matrix().apply { setScale(w / page.width.toFloat(), h / page.height.toFloat()) }
                page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            }
        }
    }.getOrNull()

    private fun open(pdf: File): PdfRenderer {
        val pfd = ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)
        return try {
            PdfRenderer(pfd)
        } catch (e: IOException) {
            pfd.close()
            throw e
        } catch (e: SecurityException) {
            pfd.close()
            throw e
        }
    }

    private const val MAX_RENDER_SIDE = 4096
}
