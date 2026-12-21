package id.filekit.app.core.convert.image

import android.graphics.Bitmap
import java.io.OutputStream

/**
 * Still GIF: median-cut palette of up to 255 colours (+1 transparent when needed),
 * nearest-colour mapping through a 15-bit cache, and GIF LZW.
 */
internal object GifWriter {

    fun write(bitmap: Bitmap, out: OutputStream) {
        val w = bitmap.width
        val h = bitmap.height
        val transparent = hasClear(bitmap)
        val maxColors = if (transparent) 255 else 256
        val palette = medianCut(sample(bitmap), maxColors)
        val transparentIndex = if (transparent) palette.size else -1
        val table = if (transparent) palette + 0 else palette

        var bits = 1
        while ((1 shl bits) < table.size) bits++
        val tableSize = 1 shl bits

        val buf = out.buffered(1 shl 16)
        buf.write("GIF89a".toByteArray())
        buf.le16(w); buf.le16(h)
        buf.write(0x80 or ((bits - 1) shl 4) or (bits - 1)); buf.write(0); buf.write(0)
        for (i in 0 until tableSize) {
            val c = table.getOrElse(i) { 0 }
            buf.write((c shr 16) and 0xFF); buf.write((c shr 8) and 0xFF); buf.write(c and 0xFF)
        }
        if (transparent) {
            buf.write(0x21); buf.write(0xF9); buf.write(4); buf.write(0x01); buf.le16(0); buf.write(transparentIndex); buf.write(0)
        }
        buf.write(0x2C); buf.le16(0); buf.le16(0); buf.le16(w); buf.le16(h); buf.write(0)
        val minCode = maxOf(2, bits)
        buf.write(minCode)
        // 15-bit cache: 32 levels per channel is plenty for picking the nearest palette entry.
        val cache = IntArray(1 shl 15) { -1 }
        val row = IntArray(w)
        val indices = ByteArray(w)
        val lzw = Lzw(minCode, buf)
        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                if (transparent && (p ushr 24) < 128) { indices[x] = transparentIndex.toByte(); continue }
                val key = ((p shr 9) and 0x7C00) or ((p shr 6) and 0x3E0) or ((p shr 3) and 0x1F)
                var idx = cache[key]
                if (idx < 0) { idx = nearest(palette, p); cache[key] = idx }
                indices[x] = idx.toByte()
            }
            lzw.write(indices)
        }
        lzw.finish()
        buf.write(0)
        buf.write(0x3B)
        buf.flush()
    }

    private fun nearest(palette: IntArray, p: Int): Int {
        val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
        var best = 0
        var bestD = Int.MAX_VALUE
        for (i in palette.indices) {
            val c = palette[i]
            val dr = r - ((c shr 16) and 0xFF); val dg = g - ((c shr 8) and 0xFF); val db = b - (c and 0xFF)
            val d = 2 * dr * dr + 4 * dg * dg + 3 * db * db
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    private fun hasClear(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            if (row.any { (it ushr 24) < 128 }) return true
        }
        return false
    }

    /** About 200,000 opaque pixels from all over the picture, as RGB. */
    private fun sample(bitmap: Bitmap): List<Int> {
        val w = bitmap.width
        val total = w.toLong() * bitmap.height
        val step = maxOf(1L, total / 200_000)
        val out = ArrayList<Int>((total / step + 1).toInt())
        val row = IntArray(w)
        var at = 0L
        for (y in 0 until bitmap.height) {
            if (at >= (y + 1L) * w) continue
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            while (at < (y + 1L) * w) {
                val p = row[(at - y.toLong() * w).toInt()]
                if ((p ushr 24) >= 128) out += p and 0xFFFFFF
                at += step
            }
        }
        return out
    }

    /** Median cut; returns RGB colours. */
    private fun medianCut(sample: List<Int>, maxColors: Int): IntArray {
        if (sample.isEmpty()) return intArrayOf(0)
        val boxes = mutableListOf(sample.toIntArray())
        while (boxes.size < maxColors) {
            val (index, channel) = boxes.withIndex()
                .filter { it.value.size > 1 }
                .map { (k, box) -> val (ch, range) = widest(box); Triple(k, ch, range) }
                .maxByOrNull { it.third }
                ?.takeIf { it.third > 0 }
                ?.let { it.first to it.second } ?: break
            val box = boxes.removeAt(index)
            val shift = 16 - 8 * channel
            val sorted = box.sortedBy { (it shr shift) and 0xFF }
            val mid = sorted.size / 2
            boxes += sorted.subList(0, mid).toIntArray()
            boxes += sorted.subList(mid, sorted.size).toIntArray()
        }
        return IntArray(boxes.size) { k ->
            val box = boxes[k]
            var r = 0L; var g = 0L; var b = 0L
            for (c in box) { r += (c shr 16) and 0xFF; g += (c shr 8) and 0xFF; b += c and 0xFF }
            val n = box.size
            ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (b / n).toInt()
        }
    }

    private fun widest(box: IntArray): Pair<Int, Int> {
        val min = intArrayOf(255, 255, 255); val max = intArrayOf(0, 0, 0)
        for (c in box) for (ch in 0..2) {
            val v = (c shr (16 - 8 * ch)) and 0xFF
            if (v < min[ch]) min[ch] = v
            if (v > max[ch]) max[ch] = v
        }
        val ranges = IntArray(3) { max[it] - min[it] }
        val ch = ranges.indices.maxByOrNull { ranges[it] }!!
        return ch to ranges[ch]
    }

    /** GIF LZW: LSB-first codes packed into sub-blocks of at most 255 bytes. */
    private class Lzw(private val minCode: Int, private val out: OutputStream) {
        private val clear = 1 shl minCode
        private val end = clear + 1
        private var width = minCode + 1
        private var next = end + 1
        // Open hashing: (prefix code, byte) + 1 -> new code. Twice the 4,096 codes, so it never fills up.
        private val keys = IntArray(SIZE)
        private val codes = IntArray(SIZE)
        private val block = ByteArray(255)
        private var blockLen = 0
        private var acc = 0
        private var accBits = 0
        private var prefix = -1

        init { emit(clear) }

        private fun flushByte(b: Int) {
            block[blockLen++] = b.toByte()
            if (blockLen == 255) { out.write(255); out.write(block, 0, 255); blockLen = 0 }
        }

        private fun emit(code: Int) {
            acc = acc or (code shl accBits)
            accBits += width
            while (accBits >= 8) { flushByte(acc and 0xFF); acc = acc ushr 8; accBits -= 8 }
        }

        fun write(data: ByteArray) {
            for (d in data) {
                val c = d.toInt() and 0xFF
                if (prefix < 0) { prefix = c; continue }
                val key = ((prefix shl 8) or c) + 1
                var slot = (key * -0x61c88647) ushr SHIFT
                while (keys[slot] != 0 && keys[slot] != key) slot = (slot + 1) and (SIZE - 1)
                if (keys[slot] == key) { prefix = codes[slot]; continue }
                emit(prefix)
                if (next < 4096) {
                    keys[slot] = key
                    codes[slot] = next++
                    if (next > (1 shl width) && width < 12) width++
                } else {
                    emit(clear)
                    keys.fill(0); next = end + 1; width = minCode + 1
                }
                prefix = c
            }
        }

        fun finish() {
            if (prefix >= 0) emit(prefix)
            emit(end)
            if (accBits > 0) flushByte(acc and 0xFF)
            if (blockLen > 0) { out.write(blockLen); out.write(block, 0, blockLen) }
        }

        private companion object {
            const val SHIFT = 19 // 32 - 13 bits
            const val SIZE = 1 shl 13
        }
    }
}
