package id.filekit.app.plugin.viewer

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.CharacterStyle
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.TypefaceSpan
import kotlin.math.roundToInt

/** How a book is set. Sizes in pixels. */
internal class Setting(val width: Int, val height: Int, val density: Float, val letters: Float, val color: Int, val linkColor: Int, val foundColor: Int)

/** A link inside the book; see [Epub.placeOf]. */
private class LinkSpan(val target: String, private val color: Int) : CharacterStyle() {
    override fun updateDrawState(paint: TextPaint) { paint.color = color }
}

/** What stands on one page, ready to be drawn. */
internal class Page(private val pieces: List<Piece>) {
    /** Lines of a paragraph from [top] of its layout on, or a picture. */
    class Piece(val x: Float, val y: Float, val height: Float, val layout: StaticLayout?, val top: Float, val picture: Bitmap?, val width: Float, val text: CharSequence)

    /** For a screen reader. */
    val text get() = pieces.joinToString("\n") { it.text }

    /** The link nearest to this point, at most [slop] from its letters: the number of a footnote is small. */
    fun linkAt(x: Float, y: Float, slop: Float): String? {
        var best: String? = null
        var least = slop
        for (p in pieces) {
            val layout = p.layout ?: continue
            if (y < p.y - slop || y > p.y + p.height + slop) continue
            val text = layout.text as Spanned
            val inX = x - p.x
            val inY = y - p.y + p.top
            // Only the lines of this page: a paragraph can go on over the next one.
            val last = layout.getLineForVertical((p.top + p.height - 1).toInt())
            for (line in layout.getLineForVertical(p.top.toInt())..last) {
                val start = layout.getLineStart(line)
                val end = layout.getLineEnd(line)
                val bottom = layout.getLineBaseline(line).toFloat()
                val dy = maxOf(bottom - layout.paint.textSize - inY, inY - bottom, 0f)
                if (dy > least) continue
                for (link in text.getSpans(start, end, LinkSpan::class.java)) {
                    val from = layout.getPrimaryHorizontal(maxOf(start, text.getSpanStart(link)))
                    val to = text.getSpanEnd(link).let { if (it >= end) layout.getLineRight(line) else layout.getPrimaryHorizontal(it) }
                    val away = maxOf(minOf(from, to) - inX, inX - maxOf(from, to), dy)
                    if (away <= least) { least = away; best = link.target }
                }
            }
        }
        return best
    }

    fun draw(canvas: Canvas) {
        for (p in pieces) {
            if (p.picture != null) canvas.drawBitmap(p.picture, null, RectF(p.x, p.y, p.x + p.width, p.y + p.height), PAINT)
            if (p.layout == null) continue
            canvas.save()
            // Letters may lean out at the sides, but not show lines of another page.
            canvas.clipRect(0f, p.y, canvas.width.toFloat(), p.y + p.height)
            canvas.translate(p.x, p.y - p.top)
            p.layout.draw(canvas)
            canvas.restore()
        }
    }

    private companion object { val PAINT = Paint(Paint.FILTER_BITMAP_FLAG) }
}

/**
 * Divides a book into pages for one screen and size of text. Only where each page begins is kept:
 * a page is laid out again when it is shown, so a long book needs little memory.
 */
internal class BookPages(private val book: Epub, private val set: Setting, private val sizes: MutableMap<String, Pair<Int, Int>?>, stopped: () -> Boolean) {

    private class Start(val block: Int, val line: Int, val place: Int)

    private val starts = ArrayList<Start>()
    private val side = 24 * set.density
    private val above = 24 * set.density
    private val wide = maxOf(1f, set.width - 2 * side)
    private val high = maxOf(1f, set.height - 2 * above)

    val count get() = starts.size

    /** What was looked for and found: it gets a background. */
    @Volatile var found: Hit? = null

    init {
        starts += Start(0, 0, 0)
        var y = 0f
        for ((i, block) in book.blocks.withIndex()) {
            if (stopped()) break
            fun turn(line: Int, place: Int) { starts += Start(i, line, place); y = 0f }
            if (block.chapter && y > 0) turn(0, block.start)
            val size = picture(block)
            if (size != null) {
                if (y > 0 && y + gap(block) + size.second > high) turn(0, block.start)
                y += (if (y > 0) gap(block) else 0f) + size.second
                continue
            }
            if (block.text.isBlank()) continue
            val layout = layout(block)
            // A heading stays with the first lines after it.
            if (block.heading > 0 && y > 0 && y + gap(block) + layout.height + 3 * set.letters * SPACING > high) turn(0, block.start)
            y += if (y > 0) gap(block) else 0f
            var top = 0
            for (line in 0 until layout.lineCount) {
                if (y + layout.getLineBottom(line) - top > high && (y > 0 || layout.getLineTop(line) > top)) {
                    turn(line, block.start + layout.getLineStart(line))
                    top = layout.getLineTop(line)
                }
            }
            y += layout.height - top
        }
    }

    /** The page that holds this place of the book. */
    fun pageAt(place: Int): Int = starts.binarySearchBy(place) { it.place }.let { if (it >= 0) it else maxOf(0, -it - 2) }

    fun placeOf(page: Int) = starts[page].place

    /** Reads pictures: not for the main thread. */
    fun page(index: Int): Page {
        val from = starts[index]
        val to = starts.getOrNull(index + 1)
        val pieces = ArrayList<Page.Piece>()
        var y = 0f
        for (i in from.block..(to?.block ?: book.blocks.lastIndex)) {
            if (to != null && i == to.block && to.line == 0) break
            val block = book.blocks[i]
            val size = picture(block)
            if (size == null && block.text.isBlank()) continue
            if (y > 0) y += gap(block)
            if (size != null) {
                val (w, h) = size
                pieces += Page.Piece(side + (wide - w) / 2, above + y, h, null, 0f, load(block.image!!, w), w, block.text)
                y += h
                continue
            }
            val layout = layout(block)
            val first = if (i == from.block) from.line else 0
            val last = if (to != null && i == to.block) to.line else layout.lineCount
            val top = layout.getLineTop(first)
            val h = (layout.getLineTop(last) - top).toFloat()
            pieces += Page.Piece(side + indent(block), above + y, h, layout, top.toFloat(), null, layout.width.toFloat(),
                layout.text.subSequence(layout.getLineStart(first), if (last < layout.lineCount) layout.getLineStart(last) else layout.text.length))
            y += h
        }
        return Page(pieces)
    }

    private fun gap(block: Block) = when {
        block.joined -> 0f
        block.heading > 0 || block.image != null -> set.letters * 1.2f
        else -> set.letters * 0.6f
    }

    private fun indent(block: Block) = minOf(block.indent * set.letters * 1.3f, wide / 3)

    private fun layout(block: Block): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = set.color
            textSize = set.letters * when (block.heading) { 1 -> 1.6f; 2 -> 1.4f; 3 -> 1.2f; else -> 1f }
            typeface = Typeface.SERIF
        }
        val text = SpannableString(block.text)
        for (m in block.marks) {
            fun put(span: Any) = text.setSpan(span, m.from, m.to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (m.mono) { put(TypefaceSpan("monospace")); put(RelativeSizeSpan(0.85f)) }
            if (m.bold || m.italic) put(StyleSpan((if (m.bold) Typeface.BOLD else 0) or (if (m.italic) Typeface.ITALIC else 0)))
            if (m.link != null) put(LinkSpan(m.link, set.linkColor))
            if (m.raised != 0) { put(if (m.raised > 0) SuperscriptSpan() else SubscriptSpan()); put(RelativeSizeSpan(0.7f)) }
        }
        found?.let { hit ->
            val from = hit.place - block.start
            if (from >= 0 && from + hit.length <= block.text.length) text.setSpan(BackgroundColorSpan(set.foundColor), from, from + hit.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        val align = when (block.align) {
            Markup.Align.CENTER -> Layout.Alignment.ALIGN_CENTER
            Markup.Align.END -> Layout.Alignment.ALIGN_OPPOSITE
            Markup.Align.START -> Layout.Alignment.ALIGN_NORMAL
        }
        @Suppress("DEPRECATION") // its follower came with Android 6
        return StaticLayout(text, paint, maxOf(1, (wide - indent(block)).toInt()), align, SPACING, 0f, false)
    }

    // --- Pictures --------------------------------------------------------------------

    /** The size on the page, or null for a text and for a picture Android does not know (SVG): then its text is shown. */
    private fun picture(block: Block): Pair<Float, Float>? {
        val name = block.image ?: return null
        val (w, h) = sizes.getOrPut(name) {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            runCatching { book.bytes(name) }.getOrNull()?.let { BitmapFactory.decodeByteArray(it, 0, it.size, o) }
            if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null
        } ?: return null
        val scale = minOf(set.density, wide / w, high / h)
        return w * scale to h * scale
    }

    private fun load(name: String, width: Float): Bitmap? = runCatching { book.bytes(name)?.let { small(it, width.roundToInt()) } }.getOrNull()

    companion object {
        private const val SPACING = 1.3f

        /** At least [width] wide if the picture is, and less than twice that. */
        fun small(data: ByteArray, width: Int): Bitmap? = BitmapFactory.Options().run {
            inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(data, 0, data.size, this)
            inSampleSize = 1
            while (outWidth / (inSampleSize * 2) >= maxOf(1, width)) inSampleSize *= 2
            inJustDecodeBounds = false
            BitmapFactory.decodeByteArray(data, 0, data.size, this)
        }
    }
}
