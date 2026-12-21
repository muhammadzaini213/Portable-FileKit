package id.filekit.app.core.convert.image

import android.graphics.Bitmap

/**
 * Colour reduction for palette PNGs: median cut over RGBA, then Floyd–Steinberg
 * dithering into the palette. Fully transparent pixels share one palette entry.
 */
internal object Quantizer {

    /** At most [maxColors] colours (2–256) that stand for [bitmap]. */
    fun palette(bitmap: Bitmap, maxColors: Int): IntArray {
        val w = bitmap.width
        val total = w.toLong() * bitmap.height
        val step = maxOf(1L, total / 250_000).toInt()
        val sample = ArrayList<Int>((total / step + 1).toInt())
        // Few colours already: use them as they are (lossless).
        val exact = LinkedHashSet<Int>()
        var hasClear = false
        var toNext = 0
        val row = IntArray(w)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (p in row) {
                val clear = (p ushr 24) == 0
                if (clear) hasClear = true
                if (exact.size <= maxColors) exact += if (clear) 0 else p
                if (toNext-- == 0) { toNext = step - 1; if (!clear) sample += p }
            }
        }
        if (exact.size <= maxColors) return exact.toIntArray()
        val budget = if (hasClear) maxColors - 1 else maxColors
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

    /** The palette index of every pixel, dithered, one row at a time ([onRow] must not keep the array). */
    fun map(bitmap: Bitmap, palette: IntArray, onRow: (indices: ByteArray) -> Unit) {
        val w = bitmap.width
        val row = IntArray(w)
        val out = ByteArray(w)
        val cache = IntArray(1 shl 20) { -1 }
        val clear = palette.indexOf(0)
        // Error rows for Floyd–Steinberg: current and next, per channel (a, r, g, b).
        var cur = Array(4) { IntArray(w + 2) }
        var next = Array(4) { IntArray(w + 2) }
        val err = IntArray(4)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                var a = p ushr 24
                if (a == 0 && clear >= 0) { out[x] = clear.toByte(); continue }
                var r = (p shr 16) and 0xFF; var g = (p shr 8) and 0xFF; var b = p and 0xFF
                a = (a + cur[0][x + 1] / 16).coerceIn(0, 255)
                r = (r + cur[1][x + 1] / 16).coerceIn(0, 255)
                g = (g + cur[2][x + 1] / 16).coerceIn(0, 255)
                b = (b + cur[3][x + 1] / 16).coerceIn(0, 255)
                val key = ((a shr 4) shl 16) or ((r shr 3) shl 10) or ((g shr 3) shl 5) or (b shr 3)
                var idx = cache[key]
                if (idx < 0) { idx = nearest(palette, a, r, g, b); cache[key] = idx }
                out[x] = idx.toByte()
                val c = palette[idx]
                err[0] = a - (c ushr 24); err[1] = r - ((c shr 16) and 0xFF); err[2] = g - ((c shr 8) and 0xFF); err[3] = b - (c and 0xFF)
                for (ch in 0..3) {
                    val e = err[ch]
                    cur[ch][x + 2] += e * 7
                    next[ch][x] += e * 3
                    next[ch][x + 1] += e * 5
                    next[ch][x + 2] += e
                }
            }
            onRow(out)
            val t = cur; cur = next; next = t
            for (ch in 0..3) next[ch].fill(0)
        }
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
