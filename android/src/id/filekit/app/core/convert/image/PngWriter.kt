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
        val w = bitmap.width
        val h = bitmap.height
        val alpha = ImageCodec.hasTransparency(bitmap)
        val bpp = if (alpha) 4 else 3
        val row = IntArray(w)
        val prev = ByteArray(w * bpp)
        val line = ByteArray(w * bpp)
        val raw = ByteArrayOutputStream(w * h)
        val deflate = DeflaterOutputStream(raw, Deflater(Deflater.BEST_COMPRESSION), 1 shl 16)
        val candidates = Array(5) { ByteArray(w * bpp) }
        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val p = row[x]
                val o = x * bpp
                line[o] = (p shr 16).toByte(); line[o + 1] = (p shr 8).toByte(); line[o + 2] = p.toByte()
                if (alpha) line[o + 3] = (p ushr 24).toByte()
            }
            val filter = bestFilter(line, prev, bpp, candidates)
            deflate.write(filter)
            deflate.write(candidates[filter])
            System.arraycopy(line, 0, prev, 0, line.size)
        }
        deflate.finish()
        writeFile(out, w, h, if (alpha) 6 else 2, 8, null, null, raw.toByteArray())
    }

    /** Palette image with at most [colors] entries (2–256). */
    fun writeIndexed(bitmap: Bitmap, colors: Int, out: OutputStream) {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h).also { bitmap.getPixels(it, 0, w, 0, 0, w, h) }
        val q = Quantizer.quantize(pixels, w, h, colors)
        val n = q.palette.size
        val depth = when { n <= 2 -> 1; n <= 4 -> 2; n <= 16 -> 4; else -> 8 }
        val perByte = 8 / depth
        val stride = (w + perByte - 1) / perByte
        val raw = ByteArrayOutputStream(stride * h)
        val deflate = DeflaterOutputStream(raw, Deflater(Deflater.BEST_COMPRESSION), 1 shl 16)
        val line = ByteArray(stride)
        for (y in 0 until h) {
            line.fill(0)
            for (x in 0 until w) {
                val v = q.indices[y * w + x].toInt() and 0xFF
                val shift = 8 - depth * (x % perByte + 1)
                line[x / perByte] = (line[x / perByte].toInt() or (v shl shift)).toByte()
            }
            deflate.write(0) // palette images compress best unfiltered
            deflate.write(line)
        }
        deflate.finish()
        val plte = ByteArray(n * 3)
        q.palette.forEachIndexed { i, c ->
            plte[i * 3] = (c shr 16).toByte(); plte[i * 3 + 1] = (c shr 8).toByte(); plte[i * 3 + 2] = c.toByte()
        }
        // tRNS only up to the last non-opaque entry.
        val lastClear = q.palette.indexOfLast { (it ushr 24) != 0xFF }
        val trns = if (lastClear < 0) null else ByteArray(lastClear + 1) { (q.palette[it] ushr 24).toByte() }
        writeFile(out, w, h, 3, depth, plte, trns, raw.toByteArray())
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

    private fun writeFile(out: OutputStream, w: Int, h: Int, colorType: Int, depth: Int, plte: ByteArray?, trns: ByteArray?, idat: ByteArray) {
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        val ihdr = ByteArrayOutputStream().apply {
            be32(w); be32(h); write(depth); write(colorType); write(0); write(0); write(0)
        }.toByteArray()
        chunk(out, "IHDR", ihdr)
        plte?.let { chunk(out, "PLTE", it) }
        trns?.let { chunk(out, "tRNS", it) }
        chunk(out, "IDAT", idat)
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
