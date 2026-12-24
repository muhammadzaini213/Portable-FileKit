package id.filekit.app.core.books

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import id.filekit.app.core.pdf.PdfRender
import java.io.File
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A whole page, or a part of one: [bitmap] starts at [left], [top] of the page and has [scale] pixels per point. */
class Drawn(val page: Int, val bitmap: Bitmap, val scale: Float, val left: Float, val top: Float, val pageWidth: Int, val pageHeight: Int)

/**
 * Draws the pages of one PDF, one after the other on a thread of its own: Android's renderer can
 * have one page open at a time. The answers come on the main thread, and none after [close].
 */
class PageSource {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var renderer: PdfRenderer? = null
    @Volatile var closed = false
        private set

    /** Runs [work] on the thread of this book and gives [done] what came of it. */
    fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        if (closed) return
        worker.execute {
            if (closed) return@execute
            val result = runCatching(work)
            main.post { if (!closed) done(result) }
        }
    }

    /** Only inside [run]. Returns the number of pages. */
    fun open(file: File): Int = synchronized(PdfRender.LOCK) { PdfRender.open(file).also { renderer = it }.pageCount }

    /** All of [page], sharp enough for a screen of [width] x [height], if it is still [wanted]. */
    fun page(page: Int, width: Int, height: Int, wanted: () -> Boolean, done: (Drawn?) -> Unit) = draw(page, wanted, done) {
        // As many pixels as the screen has, however long the page is.
        val scale = minOf(width / it.width.toFloat(), sqrt(width.toFloat() * height / (it.width.toFloat() * it.height)))
        Part(scale, 0f, 0f, (it.width * scale).roundToInt(), (it.height * scale).roundToInt())
    }

    /** The part of [page] that is on the screen, with [scale] pixels per point. */
    fun part(page: Int, scale: Float, left: Float, top: Float, width: Int, height: Int, wanted: () -> Boolean, done: (Drawn?) -> Unit) =
        draw(page, wanted, done) { Part(scale, left, top, width, height) }

    private class Part(val scale: Float, val left: Float, val top: Float, val width: Int, val height: Int)

    /** [done] gets nothing if the page cannot be drawn, and is not called if nobody wants it any more. */
    private fun draw(index: Int, wanted: () -> Boolean, done: (Drawn?) -> Unit, part: (PdfRenderer.Page) -> Part) = run({
        if (!wanted()) return@run false to null
        true to synchronized(PdfRender.LOCK) { renderer!!.openPage(index).use { page ->
            val p = part(page)
            val bitmap = Bitmap.createBitmap(maxOf(1, p.width), maxOf(1, p.height), Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            val matrix = Matrix().apply { setScale(p.scale, p.scale); postTranslate(-p.left * p.scale, -p.top * p.scale) }
            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            Drawn(index, bitmap, p.scale, p.left, p.top, page.width, page.height)
        } }
    }) { result ->
        val (asked, drawn) = result.getOrElse { true to null }
        if (asked) done(drawn)
    }

    fun close() {
        if (closed) return
        closed = true
        worker.execute { synchronized(PdfRender.LOCK) { runCatching { renderer?.close() } } }
        worker.shutdown()
    }
}
