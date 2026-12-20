package id.filekit.app.core.image

import android.graphics.Bitmap
import android.graphics.Matrix
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Edits applied to every image of a job, in this order: rotate/flip, centre crop to
 * [aspectW]:[aspectH], then resize. Resizing by longest side never enlarges.
 */
data class ImageEdit(
    val resize: Resize = Resize.NONE,
    val resizeValue: Int = 0,
    val aspectW: Int = 0,
    val aspectH: Int = 0,
    val rotate: Int = 0,
    val flipH: Boolean = false,
    val flipV: Boolean = false,
    val stripMetadata: Boolean = true,
) {
    enum class Resize { NONE, LONGEST_SIDE, PERCENT }

    val changesPixels: Boolean
        get() = resize != Resize.NONE || (aspectW > 0 && aspectH > 0) || rotate % 360 != 0 || flipH || flipV

    fun toOptions(): Map<String, String> = buildMap {
        if (resize != Resize.NONE) put("resize", "${resize.name.lowercase()}:$resizeValue")
        if (aspectW > 0 && aspectH > 0) put("crop", "$aspectW:$aspectH")
        if (rotate % 360 != 0) put("rotate", rotate.toString())
        if (flipH) put("flip_h", "true")
        if (flipV) put("flip_v", "true")
        put("strip_metadata", stripMetadata.toString())
    }

    /** Returns the edited bitmap; [source] is recycled when a new bitmap replaces it. */
    fun apply(source: Bitmap): Bitmap {
        var b = source
        b = replace(b, orient(b))
        b = replace(b, crop(b))
        b = replace(b, scale(b))
        return b
    }

    private fun replace(old: Bitmap, new: Bitmap): Bitmap {
        if (new !== old) old.recycle()
        return new
    }

    private fun orient(b: Bitmap): Bitmap {
        val degrees = ((rotate % 360) + 360) % 360
        if (degrees == 0 && !flipH && !flipV) return b
        val m = Matrix().apply {
            postRotate(degrees.toFloat())
            postScale(if (flipH) -1f else 1f, if (flipV) -1f else 1f)
        }
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    private fun crop(b: Bitmap): Bitmap {
        if (aspectW <= 0 || aspectH <= 0) return b
        val ratio = aspectW.toDouble() / aspectH
        val w = b.width
        val h = b.height
        return if (w.toDouble() / h > ratio) {
            val nw = (h * ratio).roundToInt().coerceIn(1, w)
            if (nw == w) b else Bitmap.createBitmap(b, (w - nw) / 2, 0, nw, h)
        } else {
            val nh = (w / ratio).roundToInt().coerceIn(1, h)
            if (nh == h) b else Bitmap.createBitmap(b, 0, (h - nh) / 2, w, nh)
        }
    }

    private fun scale(b: Bitmap): Bitmap {
        val factor = when (resize) {
            Resize.NONE -> return b
            Resize.LONGEST_SIDE -> minOf(1.0, resizeValue.toDouble() / max(b.width, b.height))
            Resize.PERCENT -> resizeValue / 100.0
        }
        val tw = max(1, (b.width * factor).roundToInt())
        val th = max(1, (b.height * factor).roundToInt())
        if (tw == b.width && th == b.height) return b
        // Halve first so a big reduction does not alias (bilinear only looks at 2×2 pixels).
        var cur = b
        while (cur.width / 2 >= tw && cur.height / 2 >= th) {
            cur = replace(cur, Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true))
        }
        return if (cur.width == tw && cur.height == th) cur
        else replace(cur, Bitmap.createScaledBitmap(cur, tw, th, true))
    }

    companion object {
        val ASPECTS = listOf(0 to 0, 1 to 1, 4 to 3, 3 to 4, 3 to 2, 2 to 3, 16 to 9, 9 to 16)

    }
}
