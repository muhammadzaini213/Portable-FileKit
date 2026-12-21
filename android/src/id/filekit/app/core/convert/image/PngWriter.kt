package id.filekit.app.core.convert.image

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.math.abs

/**
 * PNG encoder with control over size: truecolour with per-row adaptive filters and
 * maximum deflate, or a palette image (1/2/4/8-bit) from [Quantizer].
 */
internal object PngWriter {

    /** Lossless: RGB when the image is opaque, RGBA otherwise. */
    fun writeTruecolor(bitmap: Bitmap, out: OutputStream) {
        val alpha = ImageCodec.hasTransparency(bitmap)
        writeFile(out, bitmap.width, bitmap.height, if (alpha) 6 else 2, 8, null, null) { filteredRows(bitmap, alpha, it) }
    }

    /** Every row as a filter byte and filtered samples. Without [alpha], transparency becomes white. */
    fun filteredRows(bitmap: Bitmap, alpha: Boolean, out: OutputStream) {
        val w = bitmap.width
        val bpp = if (alpha) 4 else 3
        val row = IntArray(w)
        val prev = ByteArray(w * bpp)
        val line = ByteArray(w * bpp)
        val candidates = Array(5) { ByteArray(w * bpp) }
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                var p = row[x]
                val a = p ushr 24
                if (!alpha && a != 255) {
                    fun over(shift: Int) = (((p shr shift) and 0xFF) * a + 255 * (255 - a) + 127) / 255
                    p = (over(16) shl 16) or (over(8) shl 8) or over(0)
                }
                val o = x * bpp
                line[o] = (p shr 16).toByte(); line[o + 1] = (p shr 8).toByte(); line[o + 2] = p.toByte()
                if (alpha) line[o + 3] = a.toByte()
            }
            val filter = bestFilter(line, prev, bpp, candidates)
            out.write(filter)
            out.write(candidates[filter])
            System.arraycopy(line, 0, prev, 0, line.size)
        }
    }

    /** Palette image with at most [colors] entries (2–256). */
    fun writeIndexed(bitmap: Bitmap, colors: Int, out: OutputStream) {
        val w = bitmap.width
        val palette = Quantizer.palette(bitmap, colors)
        val n = palette.size
        val depth = when { n <= 2 -> 1; n <= 4 -> 2; n <= 16 -> 4; else -> 8 }
        val perByte = 8 / depth
        val plte = ByteArray(n * 3)
        palette.forEachIndexed { i, c ->
            plte[i * 3] = (c shr 16).toByte(); plte[i * 3 + 1] = (c shr 8).toByte(); plte[i * 3 + 2] = c.toByte()
        }
        // tRNS only up to the last non-opaque entry.
        val lastClear = palette.indexOfLast { (it ushr 24) != 0xFF }
        val trns = if (lastClear < 0) null else ByteArray(lastClear + 1) { (palette[it] ushr 24).toByte() }
        val line = ByteArray((w + perByte - 1) / perByte)
        writeFile(out, w, bitmap.height, 3, depth, plte, trns) { deflate ->
            Quantizer.map(bitmap, palette) { indices ->
                line.fill(0)
                for (x in 0 until w) {
                    val shift = 8 - depth * (x % perByte + 1)
                    line[x / perByte] = (line[x / perByte].toInt() or ((indices[x].toInt() and 0xFF) shl shift)).toByte()
                }
                deflate.write(0) // palette images compress best unfiltered
                deflate.write(line)
            }
        }
    }

    /** Picks the filter with the smallest sum of absolute values (the usual heuristic). */
    private fun bestFilter(line: ByteArray, prev: ByteArray, bpp: Int, out: Array<ByteArray>): Int {
        var best = 0
        var bestSum = Long.MAX_VALUE
        for (f in 0..4) {
            val dst = out[f]
            var sum = 0L
            for (i in line.indices) {
                val x = line[i].toInt() and 0xFF
                val a = if (i >= bpp) line[i - bpp].toInt() and 0xFF else 0
                val b = prev[i].toInt() and 0xFF
                val c = if (i >= bpp) prev[i - bpp].toInt() and 0xFF else 0
                val v = when (f) {
                    0 -> x
                    1 -> x - a
                    2 -> x - b
                    3 -> x - (a + b) / 2
                    else -> x - paeth(a, b, c)
                }
                dst[i] = v.toByte()
                sum += abs(v.toByte().toInt())
            }
            if (sum < bestSum) { bestSum = sum; best = f }
        }
        return best
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a); val pb = abs(p - b); val pc = abs(p - c)
        return if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
    }

    private fun writeFile(out: OutputStream, w: Int, h: Int, colorType: Int, depth: Int, plte: ByteArray?, trns: ByteArray?, rows: (OutputStream) -> Unit) {
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        val ihdr = ByteArrayOutputStream().apply {
            be32(w); be32(h); write(depth); write(colorType); write(0); write(0); write(0)
        }.toByteArray()
        chunk(out, "IHDR", ihdr)
        plte?.let { chunk(out, "PLTE", it) }
        trns?.let { chunk(out, "tRNS", it) }
        // The compressed data goes out in 64 KB chunks: a large picture never sits in memory twice.
        val idat = object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) = chunk(out, "IDAT", b.copyOfRange(off, off + len))
        }.buffered(1 shl 16)
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        val deflate = DeflaterOutputStream(idat, deflater, 1 shl 16)
        rows(deflate)
        deflate.finish()
        deflater.end()
        idat.flush()
        chunk(out, "IEND", ByteArray(0))
        out.flush()
    }

    private fun chunk(out: OutputStream, type: String, data: ByteArray) {
        val t = type.toByteArray(Charsets.US_ASCII)
        out.be32(data.size)
        out.write(t)
        out.write(data)
        out.be32(CRC32().apply { update(t); update(data) }.value.toInt())
    }

    private fun OutputStream.be32(v: Int) {
        write(v ushr 24); write(v ushr 16); write(v ushr 8); write(v)
    }
}
