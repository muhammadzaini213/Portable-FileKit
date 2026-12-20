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
        val pixels = IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
        val transparent = pixels.any { (it ushr 24) < 128 }
        val maxColors = if (transparent) 255 else 256
        val palette = medianCut(pixels, maxColors)
        val transparentIndex = if (transparent) palette.size else -1
        val table = if (transparent) palette + 0 else palette

        // 15-bit cache: 32 levels per channel is plenty for picking the nearest palette entry.
        val cache = IntArray(1 shl 15) { -1 }
        val indices = ByteArray(pixels.size)
        for (i in pixels.indices) {
            val p = pixels[i]
            if (transparent && (p ushr 24) < 128) { indices[i] = transparentIndex.toByte(); continue }
            val key = ((p shr 9) and 0x7C00) or ((p shr 6) and 0x3E0) or ((p shr 3) and 0x1F)
            var idx = cache[key]
            if (idx < 0) { idx = nearest(palette, p); cache[key] = idx }
            indices[i] = idx.toByte()
        }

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
        lzw(indices, minCode, buf)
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

    /** Median cut on a sample of opaque pixels; returns RGB colours. */
    private fun medianCut(pixels: IntArray, maxColors: Int): IntArray {
        val step = maxOf(1, pixels.size / 200_000)
        val sample = ArrayList<Int>(pixels.size / step + 1)
        var i = 0
        while (i < pixels.size) { val p = pixels[i]; if ((p ushr 24) >= 128) sample += p and 0xFFFFFF; i += step }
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
    private fun lzw(data: ByteArray, minCode: Int, out: OutputStream) {
        val clear = 1 shl minCode
        val end = clear + 1
        var width = minCode + 1
        var next = end + 1
        val dict = HashMap<Long, Int>(8192)
        val block = ByteArray(255)
        var blockLen = 0
        var acc = 0L
        var accBits = 0
        fun flushByte(b: Int) {
            block[blockLen++] = b.toByte()
            if (blockLen == 255) { out.write(255); out.write(block, 0, 255); blockLen = 0 }
        }
        fun emit(code: Int) {
            acc = acc or (code.toLong() shl accBits)
            accBits += width
            while (accBits >= 8) { flushByte((acc and 0xFF).toInt()); acc = acc ushr 8; accBits -= 8 }
        }
        emit(clear)
        if (data.isEmpty()) { emit(end) } else {
            var prefix = data[0].toInt() and 0xFF
            for (k in 1 until data.size) {
                val c = data[k].toInt() and 0xFF
                val key = (prefix.toLong() shl 8) or c.toLong()
                val found = dict[key]
                if (found != null) { prefix = found; continue }
                emit(prefix)
                if (next < 4096) {
                    dict[key] = next++
                    if (next > (1 shl width) && width < 12) width++
                } else {
                    emit(clear)
                    dict.clear(); next = end + 1; width = minCode + 1
                }
                prefix = c
            }
            emit(prefix)
            emit(end)
        }
        if (accBits > 0) flushByte((acc and 0xFF).toInt())
        if (blockLen > 0) { out.write(blockLen); out.write(block, 0, blockLen) }
    }
}
