package id.filekit.app.core.image

import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Removes EXIF, GPS, XMP, IPTC and text comments without re-encoding the pixels.
 * The orientation survives as a minimal EXIF block so a photo does not turn sideways.
 */
object MetadataStripper {

    val SUPPORTED = setOf("jpg", "png", "webp")

    fun strip(formatId: String, input: File, out: OutputStream) {
        val orientation = orientation(input)
        when (formatId) {
            "jpg" -> jpeg(input, out, orientation)
            "png" -> png(input, out, orientation)
            "webp" -> webp(input, out, orientation)
            else -> throw IOException("cannot strip $formatId")
        }
    }

    /** EXIF orientation, 1 (upright) to 8. */
    fun orientation(input: File): Int = runCatching {
        android.media.ExifInterface(input.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
    }.getOrDefault(1).takeIf { it in 2..8 } ?: 1

    /** TIFF block with one IFD entry: Orientation (0x0112, SHORT). */
    private fun orientationTiff(orientation: Int) = byteArrayOf(
        'I'.code.toByte(), 'I'.code.toByte(), 42, 0, 8, 0, 0, 0, // little-endian header, IFD at 8
        1, 0, // one entry
        0x12, 0x01, 3, 0, 1, 0, 0, 0, orientation.toByte(), 0, 0, 0,
        0, 0, 0, 0, // no next IFD
    )

    // --- JPEG: drop APP1 (EXIF/XMP), APP3–APP13, APP15 and COM; keep JFIF, ICC (APP2), Adobe (APP14).

    private fun jpeg(input: File, out: OutputStream, orientation: Int) {
        DataInputStream(input.inputStream().buffered()).use { inp ->
            if (inp.readUnsignedShort() != 0xFFD8) throw IOException("not a JPEG")
            out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
            var wroteOrientation = false
            while (true) {
                var marker = inp.readUnsignedByte()
                if (marker != 0xFF) throw IOException("bad JPEG marker")
                while (marker == 0xFF) marker = inp.readUnsignedByte() // fill bytes
                if (marker == 0xD9) { out.write(0xFF); out.write(0xD9); return }
                val length = inp.readUnsignedShort()
                if (length < 2) throw IOException("bad JPEG segment")
                val body = ByteArray(length - 2).also { inp.readFully(it) }
                val drop = marker == 0xE1 || marker in 0xE3..0xED || marker == 0xEF || marker == 0xFE
                // The orientation block goes right after JFIF (APP0), before anything else.
                if (!wroteOrientation && marker != 0xE0 && orientation != 1) {
                    writeOrientation(out, orientation)
                    wroteOrientation = true
                }
                if (!drop) {
                    out.write(0xFF); out.write(marker)
                    out.write(length shr 8); out.write(length and 0xFF)
                    out.write(body)
                }
                if (marker == 0xDA) { // start of scan: the rest is image data
                    copyScans(inp, out)
                    return
                }
            }
        }
    }

    /**
     * Copies the image data up to the end marker. What follows it is dropped: phones put more
     * there (a motion photo's video, preview pictures with their own EXIF).
     */
    private fun copyScans(inp: DataInputStream, out: OutputStream) {
        val buf = ByteArray(64 * 1024)
        var marker = false // the last byte was 0xFF
        var skip = 0 // bytes left of a segment between two scans
        var high = -1 // first length byte of such a segment
        var needLength = 0
        while (true) {
            val n = inp.read(buf)
            if (n < 0) return
            var i = 0
            while (i < n) {
                val b = buf[i++].toInt() and 0xFF
                when {
                    skip > 0 -> { val k = minOf(skip - 1, n - i); i += k; skip -= k + 1 }
                    needLength == 2 -> { high = b; needLength = 1 }
                    needLength == 1 -> { needLength = 0; skip = ((high shl 8) or b) - 2 }
                    !marker -> marker = b == 0xFF
                    b == 0xD9 -> { out.write(buf, 0, i); return }
                    b == 0xFF -> Unit // fill byte
                    else -> { marker = false; if (b != 0 && b !in 0xD0..0xD7 && b != 0x01) needLength = 2 }
                }
            }
            out.write(buf, 0, n)
        }
    }

    /** APP1 "Exif" holding only the orientation. */
    private fun writeOrientation(out: OutputStream, orientation: Int) {
        val payload = "Exif".toByteArray() + byteArrayOf(0, 0) + orientationTiff(orientation)
        val length = payload.size + 2
        out.write(0xFF); out.write(0xE1)
        out.write(length shr 8); out.write(length and 0xFF)
        out.write(payload)
    }

    // --- PNG: drop eXIf, tEXt, zTXt, iTXt and tIME chunks.

    private val PNG_DROP = setOf("eXIf", "tEXt", "zTXt", "iTXt", "tIME")

    private fun png(input: File, out: OutputStream, orientation: Int) {
        DataInputStream(input.inputStream().buffered()).use { inp ->
            val sig = ByteArray(8).also { inp.readFully(it) }
            if (sig[1] != 'P'.code.toByte() || sig[2] != 'N'.code.toByte()) throw IOException("not a PNG")
            out.write(sig)
            val buf = ByteArray(64 * 1024)
            while (true) {
                val length = try { inp.readInt() } catch (e: EOFException) { return }
                val type = ByteArray(4).also { inp.readFully(it) }
                val name = String(type, Charsets.US_ASCII)
                if (length < 0 || length > input.length()) throw IOException("bad PNG chunk")
                val keep = name !in PNG_DROP
                if (keep) {
                    out.write(length ushr 24); out.write(length ushr 16); out.write(length ushr 8); out.write(length)
                    out.write(type)
                }
                var left = length + 4L // data + CRC
                while (left > 0) {
                    val n = inp.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
                    if (n < 0) throw EOFException()
                    if (keep) out.write(buf, 0, n)
                    left -= n
                }
                // eXIf must come before the image data; right after the header is safe.
                if (name == "IHDR" && orientation != 1) writePngChunk(out, "eXIf", orientationTiff(orientation))
                if (name == "IEND") return
            }
        }
    }

    private fun writePngChunk(out: OutputStream, type: String, data: ByteArray) {
        val t = type.toByteArray(Charsets.US_ASCII)
        val crc = java.util.zip.CRC32().apply { update(t); update(data) }.value.toInt()
        for (v in intArrayOf(data.size)) { out.write(v ushr 24); out.write(v ushr 16); out.write(v ushr 8); out.write(v) }
        out.write(t); out.write(data)
        out.write(crc ushr 24); out.write(crc ushr 16); out.write(crc ushr 8); out.write(crc)
    }

    // --- WebP: drop XMP, replace EXIF by the orientation alone (or drop it), fix VP8X flags.

    private fun webp(input: File, out: OutputStream, orientation: Int) {
        val bytes = input.readBytes()
        if (bytes.size < 12 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WEBP") throw IOException("not a WebP")
        val kept = java.io.ByteArrayOutputStream(bytes.size)
        var pos = 12
        while (pos + 8 <= bytes.size) {
            val name = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = (bytes[pos + 4].toInt() and 0xFF) or ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 6].toInt() and 0xFF) shl 16) or ((bytes[pos + 7].toInt() and 0xFF) shl 24)
            val total = 8 + size + (size and 1)
            if (size < 0 || size > bytes.size - pos - 8) throw IOException("truncated WebP")
            when (name) {
                "XMP " -> Unit
                "EXIF" -> if (orientation != 1) {
                    val tiff = orientationTiff(orientation) // 26 bytes: even, no padding
                    kept.write("EXIF".toByteArray())
                    kept.write(byteArrayOf(tiff.size.toByte(), 0, 0, 0))
                    kept.write(tiff)
                }
                "VP8X" -> {
                    val chunk = bytes.copyOfRange(pos, minOf(pos + total, bytes.size))
                    val exifFlag = if (orientation != 1) 0x08 else 0
                    chunk[8] = ((chunk[8].toInt() and 0x08.inv() and 0x04.inv()) or exifFlag).toByte()
                    kept.write(chunk)
                }
                else -> kept.write(bytes, pos, minOf(total, bytes.size - pos))
            }
            pos += total
        }
        val body = kept.toByteArray()
        val riffSize = body.size + 4
        out.write("RIFF".toByteArray())
        out.write(riffSize and 0xFF); out.write(riffSize shr 8); out.write(riffSize shr 16); out.write(riffSize shr 24)
        out.write("WEBP".toByteArray())
        out.write(body)
    }
}
