package id.filekit.app.plugin.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs

/** A picture that fits the screen: pinch or double-tap to zoom, drag to look around, swipe for the next one. */
class PictureView(
    context: Context,
    private val onTap: () -> Unit,
    /** -1 for the previous picture, 1 for the next. */
    private val onSwipe: (Int) -> Unit,
) : View(context) {

    private var picture: Drawable? = null
    private var zoom = 1f
    /** From the middle of the view, in pixels. */
    private var x = 0f
    private var y = 0f
    private var turned = 0

    fun show(drawable: Drawable?) {
        (picture as? Animatable)?.stop()
        picture?.callback = null
        picture = drawable
        turned = 0
        reset()
        setLayerType(if (drawable is MovingPicture) LAYER_TYPE_SOFTWARE else LAYER_TYPE_NONE, null)
        if (drawable != null) {
            drawable.setBounds(0, 0, maxOf(1, drawable.intrinsicWidth), maxOf(1, drawable.intrinsicHeight))
            drawable.isFilterBitmap = true
            drawable.callback = this
            (drawable as? Animatable)?.start()
        }
        invalidate()
    }

    fun turn() {
        turned = (turned + 90) % 360
        reset()
    }

    private fun reset() {
        zoom = 1f; x = 0f; y = 0f
        invalidate()
    }

    override fun verifyDrawable(who: Drawable) = who === picture || super.verifyDrawable(who)

    // MovingPicture asks for its next frame while it is drawn.
    override fun invalidateDrawable(who: Drawable) {
        if (who === picture) postInvalidateOnAnimation() else super.invalidateDrawable(who)
    }

    /** Width and height on the screen before zooming, and the scale for that. */
    private fun fit(drawable: Drawable): Triple<Float, Float, Float> {
        val side = turned % 180 != 0
        val w = (if (side) drawable.bounds.height() else drawable.bounds.width()).toFloat()
        val h = (if (side) drawable.bounds.width() else drawable.bounds.height()).toFloat()
        // Small pictures such as icons grow, but not to a blur over the whole screen.
        val scale = minOf(width / w, height / h, 4f)
        return Triple(w * scale, h * scale, scale)
    }

    override fun onDraw(canvas: Canvas) {
        val drawable = picture ?: return
        if (width == 0 || height == 0) return
        val (_, _, scale) = fit(drawable)
        canvas.save()
        canvas.translate(width / 2f + x, height / 2f + y)
        canvas.scale(scale * zoom, scale * zoom)
        canvas.rotate(turned.toFloat())
        canvas.translate(-drawable.bounds.width() / 2f, -drawable.bounds.height() / 2f)
        drawable.draw(canvas)
        canvas.restore()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = reset()

    private fun zoomTo(next: Float, focusX: Float, focusY: Float) {
        val to = next.coerceIn(1f, 8f)
        val by = to / zoom
        val fx = focusX - width / 2f
        val fy = focusY - height / 2f
        x = fx - (fx - x) * by
        y = fy - (fy - y) * by
        zoom = to
        keepInside()
    }

    private fun keepInside() {
        val drawable = picture ?: return
        val (w, h, _) = fit(drawable)
        val roomX = maxOf(0f, (w * zoom - width) / 2)
        val roomY = maxOf(0f, (h * zoom - height) / 2)
        x = x.coerceIn(-roomX, roomX)
        y = y.coerceIn(-roomY, roomY)
        invalidate()
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomTo(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            performClick()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (zoom > 1.01f) 1f else 2.5f, e.x, e.y)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (zoom <= 1.01f) return false
            x -= dx; y -= dy
            keepInside()
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (zoom > 1.01f || e2.pointerCount > 1 || abs(vx) < abs(vy) * 1.5f) return false
            onSwipe(if (vx < 0) 1 else -1)
            return true
        }
    })

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }

    @Suppress("ClickableViewAccessibility") // performClick is called by the gesture detector
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        if (!pinch.isInProgress) gestures.onTouchEvent(event)
        return true
    }
}
