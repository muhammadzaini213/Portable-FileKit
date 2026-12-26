package id.filekit.app.plugin.viewer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.Executor
import kotlin.math.abs

/** One page of a book at a time: swipe or tap an edge to turn it. Only this page and the ones beside it are in memory. */
internal class BookView(context: Context, private val worker: Executor, private val onTap: () -> Unit, private val onLink: (String) -> Unit, private val onTurn: (Int) -> Unit) : View(context) {

    private var pages: BookPages? = null
    private val count get() = pages?.count ?: 0
    var page = 0
        private set
    private val ready = HashMap<Int, Page>()
    private val asked = HashSet<Int>()

    /** How far the page is pulled to the side to turn it. */
    private var pull = 0f
    private var turning: ValueAnimator? = null

    init { isFocusable = true }

    fun show(pages: BookPages?, at: Int) {
        turning?.end()
        this.pages = pages
        page = at
        pull = 0f
        ready.clear()
        asked.clear()
        load()
        invalidate()
    }

    fun goTo(to: Int) {
        turning?.end()
        pull = 0f
        val next = to.coerceIn(0, maxOf(0, count - 1))
        if (next != page) {
            page = next
            load()
            onTurn(page)
        }
        invalidate()
    }

    fun turn(by: Int) {
        turning?.end()
        if (page + by !in 0 until count) slide(0f) {} else slide(-by * width.toFloat()) { goTo(page + by) }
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

    private fun load() {
        val from = pages ?: return
        ready.keys.retainAll { abs(it - page) <= 1 }
        for (i in listOf(page, page + 1, page - 1)) {
            if (i !in 0 until count || i in ready || !asked.add(i)) continue
            worker.execute {
                val made = runCatching { from.page(i) }.getOrNull()
                post {
                    if (from !== pages) return@post
                    asked -= i
                    if (made != null && abs(i - page) <= 1) ready[i] = made
                    if (i == page) describe()
                    invalidate()
                }
            }
        }
        describe()
    }

    private fun describe() {
        contentDescription = listOfNotNull(context.getString(R.string.book_page, page + 1, count), ready[page]?.text).joinToString("\n")
    }

    override fun onDraw(canvas: Canvas) {
        for (i in page - 1..page + 1) {
            val offset = (i - page) * width + pull
            if (abs(offset) >= width) continue
            canvas.save()
            canvas.translate(offset, 0f)
            ready[i]?.draw(canvas)
            canvas.restore()
        }
    }

    private var flung = false
    private var sideways: Boolean? = null

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            turning?.end()
            flung = false
            sideways = null
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val link = ready[page]?.linkAt(e.x, e.y, 10 * resources.displayMetrics.density)
            when {
                link != null -> onLink(link)
                e.x < width * EDGE -> turn(-1)
                e.x > width * (1 - EDGE) -> turn(1)
                else -> performClick()
            }
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (sideways == null) sideways = abs(dx) > abs(dy)
            if (sideways != true) return true
            val end = (pull - dx > 0 && page == 0) || (pull - dx < 0 && page == count - 1)
            pull -= if (end) dx / 3 else dx
            invalidate()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            val by = if (vx < 0) 1 else -1
            if (sideways != true || abs(vx) < abs(vy) || pull * by > 0) return false
            flung = true
            turn(by)
            return true
        }
    }).apply { setIsLongpressEnabled(false) }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }

    @Suppress("ClickableViewAccessibility") // performClick is called by the gesture detector
    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestures.onTouchEvent(event)
        val up = event.actionMasked == MotionEvent.ACTION_UP
        if ((up || event.actionMasked == MotionEvent.ACTION_CANCEL) && !flung && pull != 0f && turning == null) {
            if (up && abs(pull) > width / 3f) turn(if (pull < 0) 1 else -1) else slide(0f) {}
        }
        return true
    }

    private companion object {
        /** A tap on this part of the width at each side turns the page. */
        const val EDGE = 0.22f
    }
}
