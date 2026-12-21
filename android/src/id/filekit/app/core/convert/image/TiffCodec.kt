package id.filekit.app.core.convert.image

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Baseline TIFF, which Android cannot decode. Reads 8- and 16-bit grey, RGB, RGBA and palette images
 * in strips, uncompressed, PackBits, LZW or Deflate, with the horizontal predictor.
 * Writes one uncompressed RGB or RGBA strip. Tiled TIFFs are refused with a clear error.
 */
object TiffCodec {

    /** Larger pictures are read at a half, a third … of their size. */
    private const val MAX_PIXELS = 48_000_000L

    fun read(file: File): Bitmap = try {
        RandomAccessFile(file, "r").use { raf ->
            if (raf.length() > Int.MAX_VALUE) throw IOException("TIFF too large")
            // Mapped, not loaded: only the strip in use takes memory.
            decode(raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length()))
        }
    } catch (e: RuntimeException) { // an offset or a size that points outside the file
        throw IOException("damaged TIFF", e)
    } catch (e: DataFormatException) {
        throw IOException("damaged TIFF", e)
    }

    private fun decode(bb: ByteBuffer): Bitmap {
        bb.order(
            when (bb.getShort(0).toInt()) {
                0x4949 -> ByteOrder.LITTLE_ENDIAN
                0x4D4D -> ByteOrder.BIG_ENDIAN
                else -> throw IOException("not a TIFF")
            },
        )
        if (bb.getShort(2).toInt() != 42) throw IOException("BigTIFF is not supported")
        val tags = readTags(bb, bb.getInt(4))

        fun one(tag: Int, default: Int? = null) = tags[tag]?.firstOrNull() ?: default ?: throw IOException("TIFF tag $tag missing")
        if (tags.containsKey(322)) throw IOException("tiled TIFF is not supported")
        val width = one(256)
        val height = one(257)
        if (width <= 0 || height <= 0) throw IOException("bad TIFF size")
        val bits = tags[258] ?: listOf(1)
        val compression = one(259, 1)
        val photometric = one(262)
        val samples = one(277, 1)
        val predictor = one(317, 1)
        val bps = bits.first()
        if (bits.any { it != bps } || (bps != 8 && bps != 16)) throw IOException("only 8- and 16-bit TIFF is supported")
        val bytesPerSample = bps / 8
        val bigEndian = bb.order() == ByteOrder.BIG_ENDIAN
        if (samples !in 1..64) throw IOException("bad TIFF sample count")
        if (one(284, 1) != 1) throw IOException("planar TIFF is not supported")
        val offsets = tags[273] ?: throw IOException("TIFF has no strips")
        val counts = tags[279] ?: throw IOException("TIFF has no strip sizes")
        // -1 (2^32 - 1) is the standard's default: the whole picture in one strip.
        val rowsPerStrip = one(278, height).let { if (it < 0) height else it }
        if (rowsPerStrip == 0) throw IOException("bad TIFF strips")
        val palette = tags[320]

        var step = 1
        while (width.toLong() / step * (height / step) > MAX_PIXELS) step++
        val outWidth = maxOf(1, width / step)
        val outHeight = maxOf(1, height / step)
        var bitmap: Bitmap? = null // made when the first strip turns out to hold real data

        val perRow = Math.multiplyExact(width, samples)
        val rowBytes = Math.multiplyExact(perRow, bytesPerSample)
        val values = IntArray(perRow)
        val line = IntArray(outWidth)
        val mask = if (bytesPerSample == 1) 0xFF else 0xFFFF
        var y = 0
        for (s in offsets.indices) {
            if (y >= height) break
            val rows = minOf(rowsPerStrip, height - y)
            val size = rows.toLong() * rowBytes
            val at = offsets[s]
            if (at < 0 || counts[s] < 0 || counts[s] > bb.limit() - at) throw IOException("TIFF is cut off")
            val raw = ByteArray(counts[s])
            (bb.duplicate().position(at) as ByteBuffer).get(raw)
            // No compression used here shrinks more than this: the size is a lie.
            if (size > Int.MAX_VALUE || size > raw.size * 1500L + 4096) throw IOException("TIFF strip too small for its size")
            val strip = decompress(raw, compression, size.toInt())
            val target = bitmap ?: Bitmap.createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888).also { bitmap = it }
            for (r in 0 until rows) {
                val row = y + r
                if (row % step != 0 || row / step >= outHeight) continue
                // One value per sample; 16-bit samples keep their high byte below.
                val base = r * rowBytes
                for (v in 0 until perRow) {
                    val o = base + v * bytesPerSample
                    values[v] = when {
                        bytesPerSample == 1 -> strip.getOrElse(o) { 0 }.toInt() and 0xFF
                        bigEndian -> ((strip.getOrElse(o) { 0 }.toInt() and 0xFF) shl 8) or (strip.getOrElse(o + 1) { 0 }.toInt() and 0xFF)
                        else -> ((strip.getOrElse(o + 1) { 0 }.toInt() and 0xFF) shl 8) or (strip.getOrElse(o) { 0 }.toInt() and 0xFF)
                    }
                }
                if (predictor == 2) for (v in samples until perRow) values[v] = (values[v] + values[v - samples]) and mask
                if (bytesPerSample == 2) for (v in values.indices) values[v] = values[v] ushr 8
                for (x in 0 until outWidth) {
                    val i = x * step * samples
                    val a = values[i]
                    line[x] = when {
                        photometric == 3 && palette != null -> {
                            val n = palette.size / 3
                            argb(255, palette[a] shr 8, palette[n + a] shr 8, palette[2 * n + a] shr 8)
                        }
                        photometric == 0 -> argb(255, 255 - a, 255 - a, 255 - a)
                        photometric == 1 && samples >= 2 -> argb(values[i + 1], a, a, a)
                        photometric == 1 || samples < 3 -> argb(255, a, a, a)
                        else -> argb(if (samples >= 4) values[i + 3] else 255, a, values[i + 1], values[i + 2])
                    }
                }
                target.setPixels(line, 0, outWidth, 0, row / step, outWidth, 1)
            }
            y += rows
        }
        return bitmap ?: throw IOException("TIFF has no strips")
    }

    private fun argb(a: Int, r: Int, g: Int, b: Int) = (a shl 24) or (r shl 16) or (g shl 8) or b

    /** The tags [decode] uses; others (previews, metadata) can be large. */
    private val TAGS = setOf(256, 257, 258, 259, 262, 273, 277, 278, 279, 284, 317, 320, 322)
    private const val MAX_VALUES = 1 shl 20

    private fun readTags(bb: ByteBuffer, ifd: Int): Map<Int, List<Int>> {
        val count = bb.getShort(ifd).toInt() and 0xFFFF
        val tags = HashMap<Int, List<Int>>()
        for (i in 0 until count) {
            val e = ifd + 2 + i * 12
            val tag = bb.getShort(e).toInt() and 0xFFFF
            val type = bb.getShort(e + 2).toInt() and 0xFFFF
            if (tag !in TAGS) continue
            val n = bb.getInt(e + 4)
            val size = when (type) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9 -> 4; else -> continue }
            if (n < 0 || n > MAX_VALUES) throw IOException("bad TIFF tag $tag")
            val at = if (n * size <= 4) e + 8 else bb.getInt(e + 8)
            tags[tag] = List(n) { k ->
                when (size) {
                    1 -> bb.get(at + k).toInt() and 0xFF
                    2 -> bb.getShort(at + 2 * k).toInt() and 0xFFFF
                    else -> bb.getInt(at + 4 * k)
                }
            }
        }
        return tags
    }

    private fun decompress(raw: ByteArray, compression: Int, expected: Int): ByteArray = when (compression) {
        1 -> raw
        32773 -> packBits(raw, expected)
        5 -> lzw(raw, expected)
        8, 32946 -> Inflater().run {
            setInput(raw)
            val out = ByteArray(expected)
            var n = 0
            while (n < expected && !finished()) { val r = inflate(out, n, expected - n); if (r == 0 && (needsInput() || needsDictionary())) break; n += r }
            end()
            out
        }
        else -> throw IOException("TIFF compression $compression is not supported")
    }

    private fun packBits(src: ByteArray, expected: Int): ByteArray {
        val out = ByteArrayOutputStream(expected)
        var i = 0
        while (i < src.size && out.size() < expected) {
            val n = src[i++].toInt()
            when {
                n >= 0 -> { out.write(src, i, minOf(n + 1, src.size - i)); i += n + 1 }
                n != -128 -> { val b = src.getOrElse(i++) { 0 }.toInt(); repeat(1 - n) { out.write(b) } }
            }
        }
        return out.toByteArray()
    }

    /** TIFF LZW: MSB-first codes, 258 = clear, 257 = end, early code-width change. */
    private fun lzw(src: ByteArray, expected: Int): ByteArray {
        val out = ByteArrayOutputStream(expected)
        val table = ArrayList<ByteArray>(4096)
        fun reset() { table.clear(); for (i in 0 until 256) table += byteArrayOf(i.toByte()); table += ByteArray(0); table += ByteArray(0) }
        reset()
        var bitPos = 0L
        var width = 9
        var prev: ByteArray? = null
        fun next(): Int {
            var code = 0
            for (k in 0 until width) {
                val byteIndex = (bitPos ushr 3).toInt()
                if (byteIndex >= src.size) return 257
                val bit = (src[byteIndex].toInt() shr (7 - (bitPos and 7).toInt())) and 1
                code = (code shl 1) or bit
                bitPos++
            }
            return code
        }
        while (true) {
            val code = next()
            if (code == 257) break
            if (code == 256) { reset(); width = 9; prev = null; continue }
            val entry = when { // 256 and 257 were handled, so no entry is empty
                code < table.size -> table[code]
                prev != null -> prev + prev[0]
                else -> throw IOException("bad TIFF LZW data")
            }
            out.write(entry)
            if (prev != null && table.size < 4096) table += prev + entry[0]
            prev = entry
            width = when { table.size + 1 >= 2048 -> 12; table.size + 1 >= 1024 -> 11; table.size + 1 >= 512 -> 10; else -> 9 }
            if (out.size() >= expected) break
        }
        return out.toByteArray()
    }

    /** One uncompressed strip, RGB or RGBA (unassociated alpha), little-endian. */
    fun write(bitmap: Bitmap, out: OutputStream) {
        val w = bitmap.width
        val h = bitmap.height
        val alpha = ImageCodec.hasTransparency(bitmap)
        val spp = if (alpha) 4 else 3
        val entries = if (alpha) 12 else 11
        val ifdOffset = 8
        val ifdSize = 2 + entries * 12 + 4
        val bitsOffset = ifdOffset + ifdSize
        val dataOffset = bitsOffset + spp * 2
        val dataSize = w * h * spp
        val buf = out.buffered(1 shl 16)
        buf.write('I'.code); buf.write('I'.code); buf.le16(42); buf.le32(ifdOffset)
        buf.le16(entries)
        fun entry(tag: Int, type: Int, count: Int, value: Int) {
            buf.le16(tag); buf.le16(type); buf.le32(count)
            if (type == 3 && count == 1) { buf.le16(value); buf.le16(0) } else buf.le32(value)
        }
        entry(256, 4, 1, w)
        entry(257, 4, 1, h)
        entry(258, 3, spp, bitsOffset)
        entry(259, 3, 1, 1)
        entry(262, 3, 1, 2)
        entry(273, 4, 1, dataOffset)
        entry(277, 3, 1, spp)
        entry(278, 4, 1, h)
        entry(279, 4, 1, dataSize)
        entry(284, 3, 1, 1)
        entry(296, 3, 1, 1)
        if (alpha) entry(338, 3, 1, 2) // tags must be in ascending order
        buf.le32(0)
        repeat(spp) { buf.le16(8) }
        val row = IntArray(w)
        for (y in 0 until h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (p in row) {
                buf.write((p shr 16) and 0xFF); buf.write((p shr 8) and 0xFF); buf.write(p and 0xFF)
                if (alpha) buf.write((p ushr 24) and 0xFF)
            }
        }
        buf.flush()
    }
}
