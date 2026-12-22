package id.filekit.app.core.scan

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A point; as a corner, x and y are fractions of the picture's width and height. */
data class Pt(val x: Double, val y: Double)

/** How a scanned page is coloured (spec/SCANNER.md, step 3). */
enum class ScanColour(val code: String) {
    COLOUR("colour"), GREY("grey"), BLACK_WHITE("bw");

    companion object {
        fun of(code: String?) = entries.firstOrNull { it.code == code } ?: COLOUR
    }
}

/**
 * The parts of the scanner that do not need Android: finding the page, its size and black and
 * white. The same rules as scan.rs in the desktop app (spec/SCANNER.md).
 */
object DocScan {
    /** The longest side of the picture that the page is looked for in. */
    const val SMALL = 256
    const val MAX_SIDE = 4000
    const val JPEG_QUALITY = 90

    /** The corners of the whole picture: top left, top right, bottom right, bottom left. */
    val WHOLE = listOf(Pt(0.0, 0.0), Pt(1.0, 0.0), Pt(1.0, 1.0), Pt(0.0, 1.0))

    /** The size of the small picture for one of [width] × [height]. */
    fun smallSize(width: Int, height: Int): Pair<Int, Int> {
        val longest = max(width, height)
        if (longest <= SMALL) return width to height
        return max(1, (width.toLong() * SMALL / longest).toInt()) to max(1, (height.toLong() * SMALL / longest).toInt())
    }

    /** The small picture: the colour at the centre of each block of [argb]. */
    fun shrink(argb: IntArray, width: Int, height: Int): Triple<IntArray, Int, Int> {
        val (w, h) = smallSize(width, height)
        if (w == width && h == height) return Triple(argb, w, h)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val sy = min(height - 1, ((2L * y + 1) * height / (2L * h)).toInt())
            for (x in 0 until w) {
                val sx = min(width - 1, ((2L * x + 1) * width / (2L * w)).toInt())
                out[y * w + x] = argb[sy * width + sx]
            }
        }
        return Triple(out, w, h)
    }

    fun grey(rgb: Int): Int = (299 * (rgb shr 16 and 0xFF) + 587 * (rgb shr 8 and 0xFF) + 114 * (rgb and 0xFF)) / 1000

    /** Otsu's threshold: values above it are one class, the others the second. */
    fun otsu(grey: IntArray): Int {
        val hist = IntArray(256)
        for (g in grey) hist[g]++
        val total = grey.size.toDouble()
        var sum = 0.0
        for (i in 0..255) sum += i.toDouble() * hist[i]
        var sumBack = 0.0
        var weightBack = 0.0
        var best = 0.0
        var threshold = 0
        for (t in 0..255) {
            weightBack += hist[t]
            if (weightBack == 0.0) continue
            val weightFore = total - weightBack
            if (weightFore == 0.0) break
            sumBack += t.toDouble() * hist[t]
            val meanBack = sumBack / weightBack
            val meanFore = (sum - sumBack) / weightFore
            val between = weightBack * weightFore * (meanBack - meanFore) * (meanBack - meanFore)
            if (between > best) {
                best = between
                threshold = t
            }
        }
        return threshold
    }

    /**
     * The corners of the page in a small picture ([argb] is already small: see [shrink]), or
     * [WHOLE] when no page stands out.
     */
    fun corners(argb: IntArray, width: Int, height: Int): List<Pt> {
        val n = width * height
        if (n == 0) return WHOLE
        val grey = IntArray(n) { grey(argb[it]) }
        val threshold = otsu(grey)
        val paper = BooleanArray(n) { grey[it] > threshold }
        // The largest group of paper pixels that touch side by side.
        val group = IntArray(n) { -1 }
        val queue = IntArray(n)
        var bestGroup = -1
        var bestSize = 0
        var groups = 0
        for (start in 0 until n) {
            if (!paper[start] || group[start] >= 0) continue
            val id = groups++
            var head = 0
            var tail = 0
            queue[tail++] = start
            group[start] = id
            while (head < tail) {
                val p = queue[head++]
                val x = p % width
                val y = p / width
                if (x > 0 && paper[p - 1] && group[p - 1] < 0) { group[p - 1] = id; queue[tail++] = p - 1 }
                if (x < width - 1 && paper[p + 1] && group[p + 1] < 0) { group[p + 1] = id; queue[tail++] = p + 1 }
                if (y > 0 && paper[p - width] && group[p - width] < 0) { group[p - width] = id; queue[tail++] = p - width }
                if (y < height - 1 && paper[p + width] && group[p + width] < 0) { group[p + width] = id; queue[tail++] = p + width }
            }
            if (tail > bestSize) {
                bestSize = tail
                bestGroup = id
            }
        }
        if (bestGroup < 0 || bestSize < 0.15 * n || bestSize > 0.98 * n) return WHOLE
        var tl = 0; var tr = 0; var br = 0; var bl = 0
        var tlV = Int.MAX_VALUE; var trV = Int.MIN_VALUE; var brV = Int.MIN_VALUE; var blV = Int.MAX_VALUE
        for (p in 0 until n) {
            if (group[p] != bestGroup) continue
            val x = p % width
            val y = p / width
            if (x + y < tlV) { tlV = x + y; tl = p }
            if (x - y > trV) { trV = x - y; tr = p }
            if (x + y > brV) { brV = x + y; br = p }
            if (x - y < blV) { blV = x - y; bl = p }
        }
        val quad = listOf(tl, tr, br, bl).map { p -> Pt((p % width + 0.5) / width, (p / width + 0.5) / height) }
        if (!convex(quad) || area(quad) < 0.15) return WHOLE
        return quad
    }

    /** The area of a shape with corners in order (in the units of its points). */
    fun area(quad: List<Pt>): Double {
        var twice = 0.0
        for (i in quad.indices) {
            val a = quad[i]
            val b = quad[(i + 1) % quad.size]
            twice += a.x * b.y - b.x * a.y
        }
        return abs(twice) / 2
    }

    /** Whether the corners, in order, turn the same way at every corner. */
    fun convex(quad: List<Pt>): Boolean {
        var sign = 0
        for (i in quad.indices) {
            val a = quad[i]
            val b = quad[(i + 1) % quad.size]
            val c = quad[(i + 2) % quad.size]
            val cross = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (cross == 0.0) return false
            val s = if (cross > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return true
    }

    /** The straightened page's width and height for [corners] (fractions) of a [width] × [height] picture. */
    fun pageSize(corners: List<Pt>, width: Int, height: Int): Pair<Int, Int> {
        val px = corners.map { Pt(it.x * width, it.y * height) }
        fun dist(a: Pt, b: Pt) = hypot(a.x - b.x, a.y - b.y)
        var w = max(dist(px[0], px[1]), dist(px[3], px[2]))
        var h = max(dist(px[0], px[3]), dist(px[1], px[2]))
        val longest = max(w, h)
        if (longest > MAX_SIDE) {
            w = w * MAX_SIDE / longest
            h = h * MAX_SIDE / longest
        }
        return max(1, w.roundToInt()) to max(1, h.roundToInt())
    }

    /** The radius of the square that black and white compares each pixel with. */
    fun radius(width: Int, height: Int) = max(8, max(width, height) / 32)

    /** Black and white from grey values: 0 or 255 for each pixel. */
    fun blackWhite(grey: IntArray, width: Int, height: Int): IntArray = grey.copyOf().also { blackWhiteInPlace(it, width, height) }

    /**
     * [blackWhite] that writes over [grey], with one more array of the same size: the sums of each
     * row's part of the square, then a sum that slides down each column.
     */
    fun blackWhiteInPlace(grey: IntArray, width: Int, height: Int) {
        val r = radius(width, height)
        val rows = IntArray(grey.size)
        for (y in 0 until height) {
            val base = y * width
            var sum = 0
            for (x in 0 until min(width, r + 1)) sum += grey[base + x]
            for (x in 0 until width) {
                rows[base + x] = sum
                if (x + r + 1 < width) sum += grey[base + x + r + 1]
                if (x - r >= 0) sum -= grey[base + x - r]
            }
        }
        for (x in 0 until width) {
            val wide = (min(width, x + r + 1) - max(0, x - r)).toLong()
            var sum = 0L
            for (y in 0 until min(height, r + 1)) sum += rows[y * width + x]
            for (y in 0 until height) {
                val count = wide * (min(height, y + r + 1) - max(0, y - r))
                val p = y * width + x
                // grey < 0.9 × mean, in whole numbers
                grey[p] = if (grey[p] * count * 10 < sum * 9) 0 else 255
                if (y + r + 1 < height) sum += rows[(y + r + 1) * width + x]
                if (y - r >= 0) sum -= rows[(y - r) * width + x]
            }
        }
    }

    /** "Scan 2026-12-22 14.03" for a scan from the camera. */
    fun cameraName(at: java.util.Calendar): String = String.format(
        java.util.Locale.ROOT, "Scan %04d-%02d-%02d %02d.%02d",
        at.get(java.util.Calendar.YEAR), at.get(java.util.Calendar.MONTH) + 1, at.get(java.util.Calendar.DAY_OF_MONTH),
        at.get(java.util.Calendar.HOUR_OF_DAY), at.get(java.util.Calendar.MINUTE),
    )

    /** "<name> (scan)" for a scan of pictures. */
    fun picturesName(first: java.io.File) = "${first.name.substringBeforeLast('.', first.name)} (scan)"
}
