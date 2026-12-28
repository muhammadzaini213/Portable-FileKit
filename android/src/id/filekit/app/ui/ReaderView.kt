package id.filekit.app.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import id.filekit.app.R
import id.filekit.app.core.books.Drawn
import id.filekit.app.core.books.PageSource
import id.filekit.app.core.pdf.PdfLink
import id.filekit.app.core.pdf.PdfNav
import kotlin.math.abs
import kotlin.math.ceil

/**
 * One page of a book at a time: swipe or tap an edge to turn it, pinch or double-tap to zoom, drag
 * to look around. Only this page and the ones beside it are in memory; a zoomed page gets a sharp
 * picture of just the part on the screen.
 */
class ReaderView(
    context: Context,
    private val source: PageSource,
    private val count: Int,
    start: Int,
    private val onTap: () -> Unit,
    /** The links on the page that is shown. */
    private val links: () -> List<PdfLink>,
    private val onLink: (Int) -> Unit,
    private val onPage: (Int) -> Unit,
) : View(context) {

    @Volatile var page = start
        private set
    private val pages = HashMap<Int, Drawn>()
    private val asked = HashSet<Int>()
    private val broken = HashSet<Int>()
    private var sharp: Drawn? = null

    private var zoom = 1f
    /** The middle of the page from the middle of the view, in pixels. */
    private var x = FAR
    private var y = FAR
    /** How far the page is pulled to the side to turn it. */
    private var pull = 0f
    private var turning: ValueAnimator? = null
    /** Counts the sizes of the view and the places on the page, so that late pictures are dropped. */
    @Volatile private var size = 0
    @Volatile private var place = 0

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val paper = Paint().apply { color = Color.WHITE }
    private val words = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.DKGRAY
        textSize = 14 * resources.displayMetrics.scaledDensity
        textAlign = Paint.Align.CENTER
    }
    private val gap = context.dp(16)

    init {
        isFocusable = true
        describe()
    }

    fun goTo(to: Int, fromEnd: Boolean = false) {
        turning?.end()
        val next = to.coerceIn(0, count - 1)
        pull = 0f
        if (next != page) {
            page = next
            dropSharp()
            pages.keys.filter { abs(it - page) > 1 }.forEach { pages.remove(it)?.bitmap?.recycle() }
            describe()
            onPage(page)
        }
        startOfPage(fromEnd)
        load()
        invalidate()
    }

    /** False at the first and the last page. */
    fun turn(by: Int): Boolean {
        turning?.end()
        if (page + by !in 0 until count) {
            slide(0f) {}
            return false
        }
        // A zoomed page stays as large, and the next one starts at its corner.
        if (zoom > ZOOMED) goTo(page + by, fromEnd = by < 0)
        else slide(-by * (width + gap).toFloat()) { goTo(page + by, fromEnd = by < 0) }
        return true
    }

    private fun slide(to: Float, then: () -> Unit) {
        val animator = ValueAnimator.ofFloat(pull, to).apply {
            duration = 180
            addUpdateListener { pull = it.animatedValue as Float; invalidate() }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    turning = null
                    then()
                }
            })
        }
        turning = animator // before the start: without animations it may end at once
        animator.start()
    }

    private fun describe() {
        contentDescription = context.getString(R.string.book_page, page + 1, count)
    }

    // --- Pictures ----------------------------------------------------------------

    private fun load() {
        if (width == 0 || height == 0) return
        val now = size
        for (i in listOf(page, page + 1, page - 1)) {
            if (i !in 0 until count || i in pages || i in broken || !asked.add(i)) continue
            val wanted = { now == size && abs(i - page) <= 1 }
            source.page(i, width, height, { wanted().also { if (!it) post { forget(i, now) } } }) { drawn ->
                when {
                    !wanted() -> drawn?.bitmap?.recycle()
                    drawn == null -> broken += i
                    else -> {
                        pages[i] = drawn
                        if (i == page) startOfPage(false, keep = true)
                    }
                }
                forget(i, now)
                invalidate()
            }
        }
        sharpen()
    }

    /** The page may be asked for again: it was turned back to while its picture was not wanted. */
    private fun forget(i: Int, of: Int) {
        if (of != size) return
        asked -= i
        if (i !in pages && i !in broken && abs(i - page) <= 1) load()
    }

    private val drawSharp = Runnable {
        val whole = pages[page] ?: return@Runnable
        val scale = fit(whole) * zoom
        if (scale < whole.scale * 1.1f) return@Runnable
        val left = maxOf(0f, whole.pageWidth / 2f - (width / 2f + x) / scale)
        val top = maxOf(0f, whole.pageHeight / 2f - (height / 2f + y) / scale)
        val w = minOf(width.toFloat(), (whole.pageWidth - left) * scale)
        val h = minOf(height.toFloat(), (whole.pageHeight - top) * scale)
        if (w < 1 || h < 1) return@Runnable
        val now = place
        source.part(page, scale, left, top, ceil(w).toInt(), ceil(h).toInt(), { now == place }) { drawn ->
            if (now != place) drawn?.bitmap?.recycle()
            else if (drawn != null) {
                sharp?.bitmap?.recycle()
                sharp = drawn
                invalidate()
            }
        }
    }

    /** Once the page rests. */
    private fun sharpen() {
        place++
        removeCallbacks(drawSharp)
        postDelayed(drawSharp, 150)
    }

    private fun dropSharp() {
        place++
        sharp?.bitmap?.recycle()
        sharp = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        turning?.end()
        size++
        asked.clear()
        broken.clear()
        dropSharp()
        pages.values.forEach { it.bitmap.recycle() }
        pages.clear()
        zoom = 1f; pull = 0f; x = FAR; y = FAR
        load()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(drawSharp)
        size++
        dropSharp()
        pages.values.forEach { it.bitmap.recycle() }
        pages.clear()
    }

    // --- Place on the page ---------------------------------------------------------

    /** All of the page on the screen; as wide as the screen if that is wider than high. */
    private fun fit(d: Drawn): Float {
        val wide = width / d.pageWidth.toFloat()
        return if (width > height) wide else minOf(wide, height / d.pageHeight.toFloat())
    }

    private fun roomX(d: Drawn) = maxOf(0f, (d.pageWidth * fit(d) * zoom - width) / 2)
    private fun roomY(d: Drawn) = maxOf(0f, (d.pageHeight * fit(d) * zoom - height) / 2)

    private fun startOfPage(fromEnd: Boolean, keep: Boolean = false) {
        val d = pages[page]
        if (d == null) {
            // Its size is not known yet; keepInside brings this to the corner.
            x = if (fromEnd) -FAR else FAR
            y = if (fromEnd) -FAR else FAR
        } else {
            if (!keep) {
                x = if (fromEnd) -FAR else FAR
                y = if (fromEnd) -FAR else FAR
            }
            keepInside()
        }
    }

    private fun keepInside() {
        val d = pages[page] ?: return
        x = x.coerceIn(-roomX(d), roomX(d))
        y = y.coerceIn(-roomY(d), roomY(d))
        sharpen()
        invalidate()
    }

    private fun zoomTo(next: Float, focusX: Float, focusY: Float) {
        if (pages[page] == null) return
        val to = next.coerceIn(1f, 6f)
        val by = to / zoom
        val fx = focusX - width / 2f
        val fy = focusY - height / 2f
        x = fx - (fx - x) * by
        y = fy - (fy - y) * by
        zoom = to
        keepInside()
    }

    // --- Drawing ---------------------------------------------------------------------

    private val target = RectF()

    override fun onDraw(canvas: Canvas) {
        if (width == 0 || height == 0) return
        val step = width + gap
        for (i in page - 1..page + 1) {
            if (i !in 0 until count) continue
            val offset = (i - page) * step + pull
            if (abs(offset) >= step) continue
            val d = pages[i]
            if (d == null) {
                if (i in broken) canvas.drawText(context.getString(R.string.book_page_broken, i + 1), width / 2f + offset, height / 2f, words.apply { color = context.color(R.color.muted) })
                continue
            }
            val scale = fit(d) * zoom
            val left = width / 2f + offset + (if (i == page) x else 0f) - d.pageWidth * scale / 2
            // The page beside this one shows its top, or its end if it comes before.
            val middle = when { i == page -> y; i > page -> roomY(d); else -> -roomY(d) }
            val top = height / 2f + middle - d.pageHeight * scale / 2
            target.set(left, top, left + d.pageWidth * scale, top + d.pageHeight * scale)
            canvas.drawRect(target, paper)
            canvas.drawBitmap(d.bitmap, null, target, paint)
            val s = sharp?.takeIf { it.page == i } ?: continue
            val by = scale / s.scale
            target.set(left + s.left * scale, top + s.top * scale,
                left + s.left * scale + s.bitmap.width * by, top + s.top * scale + s.bitmap.height * by)
            canvas.drawBitmap(s.bitmap, null, target, paint)
        }
    }

    // --- Touch -----------------------------------------------------------------------

    private var flung = false
    private var pinched = false
    private var sideways: Boolean? = null

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            pinched = true
            pull = 0f
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomTo(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            turning?.end()
            flung = false
            pinched = false
            sideways = null
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            // First: the lines of a contents page reach the edge.
            val link = linkAt(e.x, e.y)
            when {
                link != null -> onLink(link.to)
                e.x < width * EDGE -> turn(-1)
                e.x > width * (1 - EDGE) -> turn(1)
                else -> performClick()
            }
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (zoom > ZOOMED) 1f else 2f, e.x, e.y)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (pinched) return true
            if (zoom > ZOOMED) {
                x -= dx; y -= dy
                keepInside()
                return true
            }
            if (sideways == null) sideways = abs(dx) > abs(dy)
            if (sideways == true) {
                val end = (pull - dx > 0 && page == 0) || (pull - dx < 0 && page == count - 1)
                pull -= if (end) dx / 3 else dx
                invalidate()
            } else {
                y -= dy
                keepInside()
            }
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (pinched || abs(vx) < abs(vy) * 1.5f) return false
            val by = if (vx < 0) 1 else -1
            if (zoom > ZOOMED) {
                // Only from the edge of the page: before that it moves the page.
                val d = pages[page] ?: return false
                if (abs(x + by * roomX(d)) > 1f) return false
            } else if (sideways != true || pull * by > 0) return false
            flung = true
            turn(by)
            return true
        }
    }).apply { setIsLongpressEnabled(false) }

    private fun linkAt(x: Float, y: Float): PdfLink? {
        val d = pages[page] ?: return null
        val wide = (d.pageWidth * fit(d) * zoom).toDouble()
        val high = (d.pageHeight * fit(d) * zoom).toDouble()
        val left = width / 2 + this.x - wide / 2
        val top = height / 2 + this.y - high / 2
        val slop = context.dp(8)
        return PdfNav.at(links(), (x - left) / wide, (y - top) / high, slop / wide, slop / high)
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }

    @Suppress("ClickableViewAccessibility") // performClick is called by the gesture detector
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if ((event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) && !flung && pull != 0f && turning == null) {
            if (event.actionMasked == MotionEvent.ACTION_UP && abs(pull) > width / 3f) turn(if (pull < 0) 1 else -1) else slide(0f) {}
        }
        return true
    }

    private companion object {
        const val ZOOMED = 1.01f
        const val FAR = 1e6f
        /** A tap on this part of the width at each side turns the page. */
        const val EDGE = 0.22f
    }
}
