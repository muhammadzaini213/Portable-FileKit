package id.filekit.app.core.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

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

/** Renderers and writers for PDF pages: [ImagePdf] and Android's PdfRenderer. */
object PdfRender {

    /** Old Androids crash in their PDF engine when two threads use it at once, even for two files. */
    internal val LOCK = Any()

    // --- Images → PDF ---------------------------------------------------------

    /** Writes [images] into [out], laid out as [sheet] says. [onImage] runs per image (for cancel checks). */
    fun imagesToPdf(
        out: File,
        images: List<ImageSource>,
        sheet: Sheet,
        onImage: (index: Int) -> Unit,
    ) = ImagePdf.write(out, images, sheet, onImage)

    // --- PDF → images ---------------------------------------------------------

    /**
     * Renders each page of [pdf] at [dpi] and calls [onPage] with a fresh bitmap (the caller
     * does not need to recycle; it is recycled after the callback). Pages larger than
     * [MAX_RENDER_SIDE] are scaled down to fit memory.
     */
    fun renderPages(pdf: File, dpi: Int, onPage: (pageIndex: Int, pageCount: Int, bitmap: Bitmap) -> Unit) {
        val renderer = synchronized(LOCK) { open(pdf) }
        try {
            val count = renderer.pageCount
            for (i in 0 until count) {
                val bitmap = synchronized(LOCK) { draw(renderer, i, dpi) }
                try {
                    onPage(i, count, bitmap)
                } finally {
                    bitmap.recycle()
                }
            }
        } finally {
            synchronized(LOCK) { renderer.close() }
        }
    }

    private fun draw(renderer: PdfRenderer, index: Int, dpi: Int): Bitmap = renderer.openPage(index).use { page ->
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
        bitmap
    }

    fun pageCount(pdf: File): Int = synchronized(LOCK) { open(pdf).use { it.pageCount } }

    /** A small preview of one page, longest side [maxSide] pixels. */
    fun thumbnail(pdf: File, pageIndex: Int, maxSide: Int): Bitmap? = runCatching {
        synchronized(LOCK) { open(pdf).use { renderer ->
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
        } }
    }.getOrNull()

    internal fun open(pdf: File): PdfRenderer {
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
