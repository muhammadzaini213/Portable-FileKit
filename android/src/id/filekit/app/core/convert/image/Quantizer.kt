package id.filekit.app.core.convert.image

/**
 * Colour reduction for palette PNGs: median cut over RGBA, then Floyd–Steinberg
 * dithering into the palette. Fully transparent pixels share one palette entry.
 */
internal object Quantizer {

    class Result(val palette: IntArray, val indices: ByteArray)

    fun quantize(pixels: IntArray, width: Int, height: Int, maxColors: Int, dither: Boolean = true): Result {
        val palette = palette(pixels, maxColors.coerceIn(2, 256))
        return Result(palette, map(pixels, width, height, palette, dither))
    }

    /** Number of distinct ARGB colours, stopping once it passes [limit]. */
    fun countColors(pixels: IntArray, limit: Int): Int {
        val seen = HashSet<Int>()
        for (p in pixels) {
            seen += if ((p ushr 24) == 0) 0 else p
            if (seen.size > limit) break
        }
        return seen.size
    }

    private fun palette(pixels: IntArray, maxColors: Int): IntArray {
        // Few colours already: use them as they are (lossless).
        val exact = LinkedHashSet<Int>()
        for (p in pixels) {
            exact += if ((p ushr 24) == 0) 0 else p
            if (exact.size > maxColors) break
        }
        if (exact.size <= maxColors) return exact.toIntArray()

        val hasClear = pixels.any { (it ushr 24) == 0 }
        val budget = if (hasClear) maxColors - 1 else maxColors
        val step = maxOf(1, pixels.size / 250_000)
        val sample = ArrayList<Int>(pixels.size / step + 1)
        var i = 0
        while (i < pixels.size) { val p = pixels[i]; if ((p ushr 24) != 0) sample += p; i += step }
        if (sample.isEmpty()) return intArrayOf(0)

        val boxes = mutableListOf(sample.toIntArray())
        while (boxes.size < budget) {
            var best = -1; var bestChannel = 0; var bestRange = 0
            for ((k, box) in boxes.withIndex()) {
                if (box.size < 2) continue
                for (ch in 0..3) {
                    val shift = 24 - 8 * ch
                    var lo = 255; var hi = 0
                    for (c in box) { val v = (c ushr shift) and 0xFF; if (v < lo) lo = v; if (v > hi) hi = v }
                    // Weight like the eye: green most, then red, alpha, blue.
                    val range = (hi - lo) * WEIGHTS[ch]
                    if (range > bestRange) { bestRange = range; best = k; bestChannel = ch }
                }
            }
            if (best < 0) break
            val shift = 24 - 8 * bestChannel
            val sorted = boxes.removeAt(best).sortedBy { (it ushr shift) and 0xFF }
            val mid = sorted.size / 2
            boxes += sorted.subList(0, mid).toIntArray()
            boxes += sorted.subList(mid, sorted.size).toIntArray()
        }
        val colors = boxes.map { box ->
            var a = 0L; var r = 0L; var g = 0L; var b = 0L
            for (c in box) { a += c ushr 24; r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF }
            val n = box.size
            ((a / n).toInt() shl 24) or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
        }
        return (if (hasClear) listOf(0) + colors else colors).toIntArray()
    }

    private fun map(pixels: IntArray, w: Int, h: Int, palette: IntArray, dither: Boolean): ByteArray {
        val out = ByteArray(pixels.size)
        val cache = IntArray(1 shl 20) { -1 }
        val clear = palette.indexOf(0)
        // Error rows for Floyd–Steinberg: current and next, per channel (a, r, g, b).
        var cur = Array(4) { IntArray(w + 2) }
        var next = Array(4) { IntArray(w + 2) }
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = pixels[y * w + x]
                var a = p ushr 24
                if (a == 0 && clear >= 0) { out[y * w + x] = clear.toByte(); continue }
                var r = (p shr 16) and 0xFF; var g = (p shr 8) and 0xFF; var b = p and 0xFF
                if (dither) {
                    a = (a + cur[0][x + 1] / 16).coerceIn(0, 255)
                    r = (r + cur[1][x + 1] / 16).coerceIn(0, 255)
                    g = (g + cur[2][x + 1] / 16).coerceIn(0, 255)
                    b = (b + cur[3][x + 1] / 16).coerceIn(0, 255)
                }
                val key = ((a shr 4) shl 16) or ((r shr 3) shl 10) or ((g shr 3) shl 5) or (b shr 3)
                var idx = cache[key]
                if (idx < 0) { idx = nearest(palette, a, r, g, b); cache[key] = idx }
                out[y * w + x] = idx.toByte()
                if (dither) {
                    val c = palette[idx]
                    val err = intArrayOf(a - (c ushr 24), r - ((c shr 16) and 0xFF), g - ((c shr 8) and 0xFF), b - (c and 0xFF))
                    for (ch in 0..3) {
                        val e = err[ch]
                        cur[ch][x + 2] += e * 7
                        next[ch][x] += e * 3
                        next[ch][x + 1] += e * 5
                        next[ch][x + 2] += e
                    }
                }
            }
            val t = cur; cur = next; next = t
            for (ch in 0..3) next[ch].fill(0)
        }
        return out
    }

    private fun nearest(palette: IntArray, a: Int, r: Int, g: Int, b: Int): Int {
        var best = 0
        var bestD = Int.MAX_VALUE
        for (i in palette.indices) {
            val c = palette[i]
            val da = a - (c ushr 24); val dr = r - ((c shr 16) and 0xFF)
            val dg = g - ((c shr 8) and 0xFF); val db = b - (c and 0xFF)
            val d = 3 * da * da + 2 * dr * dr + 4 * dg * dg + 3 * db * db
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    private val WEIGHTS = intArrayOf(3, 2, 4, 1) // a, r, g, b
}
