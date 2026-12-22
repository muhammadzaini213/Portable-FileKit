package id.filekit.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import id.filekit.app.R
import id.filekit.app.core.scan.DocScan
import id.filekit.app.core.scan.Pt
import kotlin.math.hypot
import kotlin.math.min

/**
 * A picture with the four corners of the page on it; each corner can be dragged. The corners are
 * fractions of the picture (spec/SCANNER.md).
 */
@SuppressLint("ViewConstructor")
class CornerView(context: Context, private val onChange: () -> Unit) : View(context) {
    var bitmap: Bitmap? = null
        set(value) { field = value; invalidate() }

    var corners: List<Pt> = DocScan.WHOLE
        set(value) { field = value; invalidate(); onChange() }

    private val frame = RectF()
    private val shade = Paint().apply { color = 0x99000000.toInt() }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2).toFloat()
        color = context.color(R.color.accent)
    }
    private val handle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.color(R.color.accent) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2).toFloat()
        color = 0xFF1A1A00.toInt()
    }
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)
    private var dragging = -1

    init {
        contentDescription = context.getString(R.string.scan_corners_hint)
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        val pad = context.dp(24).toFloat()
        val scale = min((width - 2 * pad) / b.width, (height - 2 * pad) / b.height)
        val w = b.width * scale
        val h = b.height * scale
        frame.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        canvas.drawBitmap(b, null, frame, picture)
        val points = corners.map { at(it) }
        val page = Path().apply {
            moveTo(points[0].first, points[0].second)
            points.drop(1).forEach { lineTo(it.first, it.second) }
            close()
        }
        // Darker outside the page.
        canvas.save()
        canvas.clipRect(frame)
        val outside = Path().apply { addRect(frame, Path.Direction.CW); addPath(page); fillType = Path.FillType.EVEN_ODD }
        canvas.drawPath(outside, shade)
        canvas.restore()
        canvas.drawPath(page, line)
        val r = context.dp(11).toFloat()
        points.forEach { (x, y) ->
            canvas.drawCircle(x, y, r, handle)
            canvas.drawCircle(x, y, r, ring)
        }
    }

    private fun at(p: Pt) = Pair(frame.left + (p.x * frame.width()).toFloat(), frame.top + (p.y * frame.height()).toFloat())

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (bitmap == null || frame.isEmpty) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val reach = context.dp(48).toFloat()
                dragging = corners.indices.minByOrNull { i -> at(corners[i]).let { hypot(it.first - event.x, it.second - event.y) } }
                    ?.takeIf { i -> at(corners[i]).let { hypot(it.first - event.x, it.second - event.y) } <= reach } ?: -1
                if (dragging >= 0) parent?.requestDisallowInterceptTouchEvent(true)
                return dragging >= 0
            }
            MotionEvent.ACTION_MOVE -> if (dragging >= 0) {
                val x = ((event.x - frame.left) / frame.width()).toDouble().coerceIn(0.0, 1.0)
                val y = ((event.y - frame.top) / frame.height()).toDouble().coerceIn(0.0, 1.0)
                corners = corners.toMutableList().also { it[dragging] = Pt(x, y) }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = -1
                return true
            }
        }
        return false
    }
}
