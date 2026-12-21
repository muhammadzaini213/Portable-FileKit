package id.filekit.app.core.convert.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.os.Build
import id.filekit.app.core.compress.ImageCompression
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * The "bitmap" hub on Android: decode any readable image into a Bitmap, encode a Bitmap
 * into any writable format. Android decodes JPG, PNG, WEBP, GIF, BMP, ICO, HEIC (API 28+)
 * and AVIF (API 31+); TIFF read/write, BMP, ICO and GIF writing are our own code.
 */
object ImageCodec {

    /**
     * Images above this are decoded at a smaller size so a phone does not run out of memory:
     * 48 MP, or more with more than 2.3 GB of RAM (4 bytes per pixel, and edits need two copies).
     */
    internal val MAX_PIXELS: Long = runCatching {
        File("/proc/meminfo").useLines { l -> l.first { it.startsWith("MemTotal") } }.filter { it.isDigit() }.toLong() * 1024 / 48
    }.getOrDefault(0L).coerceIn(48_000_000L, 120_000_000L)

    /** Thrown when the platform codec cannot open a file (damaged, or a variant such as 12-bit AVIF). */
    class UnreadableImage(cause: Throwable) : IOException(cause.message, cause)

    /** With [longestSide] the result is not larger than that; most pixels are then never held in memory. */
    fun decode(file: File, formatId: String, longestSide: Int = 0): Bitmap = try {
        if (formatId == "tiff") shrink(TiffCodec.read(file), longestSide)
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) decodeModern(file, longestSide)
        else shrink(decodeLegacy(file, longestSide), longestSide)
    } catch (e: IOException) {
        throw UnreadableImage(e)
    } catch (e: IllegalArgumentException) {
        throw UnreadableImage(e)
    }

    /** The width and height as [decode] gives them for an image of a usual size, without its pixels. */
    fun size(file: File, formatId: String): Pair<Int, Int> {
        if (formatId == "tiff") return decode(file, formatId).run { (width to height).also { recycle() } }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            class Found(val width: Int, val height: Int) : RuntimeException()
            return try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { _, info, _ -> throw Found(info.size.width, info.size.height) }
                throw UnreadableImage(IOException("cannot decode"))
            } catch (e: Found) {
                e.width to e.height
            } catch (e: UnreadableImage) {
                throw e
            } catch (e: IOException) {
                throw UnreadableImage(e)
            } catch (e: IllegalArgumentException) {
                throw UnreadableImage(e)
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw UnreadableImage(IOException("cannot decode"))
        val sideways = runCatching { ExifInterface(file.path).rotationDegrees }.getOrDefault(0) % 180 != 0
        return if (sideways) bounds.outHeight to bounds.outWidth else bounds.outWidth to bounds.outHeight
    }

    /** Decodes small, only to find out whether the file is intact. */
    fun check(file: File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSampleSize(8)
                }.recycle()
            } else {
                (BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 8 })
                    ?: throw IOException("cannot decode")).recycle()
            }
        } catch (e: IOException) {
            throw UnreadableImage(e)
        } catch (e: IllegalArgumentException) {
            throw UnreadableImage(e)
        }
    }

    private fun shrink(bitmap: Bitmap, longestSide: Int): Bitmap =
        ImageCompression.scale(bitmap, longestSide).also { if (it !== bitmap) bitmap.recycle() }

    private fun decodeModern(file: File, longestSide: Int): Bitmap {
        val source = ImageDecoder.createSource(file)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            var sample = 1
            while (info.size.width.toLong() * info.size.height / (sample.toLong() * sample) > MAX_PIXELS) sample *= 2
            val longest = maxOf(info.size.width, info.size.height)
            if (longestSide in 1 until longest / sample) {
                fun side(n: Int) = maxOf(1, (n.toLong() * longestSide / longest).toInt())
                decoder.setTargetSize(side(info.size.width), side(info.size.height))
            } else if (sample > 1) decoder.setTargetSampleSize(sample)
        }
    }

    private fun decodeLegacy(file: File, longestSide: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (bounds.outWidth.toLong() * bounds.outHeight / (sample.toLong() * sample) > MAX_PIXELS) sample *= 2
        while (longestSide > 0 && maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= longestSide) sample *= 2
        val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("cannot decode")
        // ImageDecoder applies EXIF rotation itself; BitmapFactory does not.
        val degrees = runCatching { ExifInterface(file.path).rotationDegrees }.getOrDefault(0)
        if (degrees == 0) return bitmap
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, m, true)
    }

    /** Like [encode] into a file; also HEIC and AVIF, whose writer needs a real file. */
    fun encodeTo(bitmap: Bitmap, formatId: String, quality: Int, file: File, checkCancelled: () -> Unit = {}) {
        if (HeifWriter.isHeif(formatId)) HeifWriter.write(bitmap, formatId, quality, file, checkCancelled)
        else file.outputStream().use { encode(bitmap, formatId, quality, it) }
    }

    /** Encodes [bitmap] as [formatId]. [quality] 0..100 is used by lossy formats. */
    fun encode(bitmap: Bitmap, formatId: String, quality: Int, out: OutputStream) {
        when (formatId) {
            "jpg" -> flatten(bitmap).compress(Bitmap.CompressFormat.JPEG, quality, out)
            "png" -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            "webp" -> bitmap.compress(webp(quality), quality, out)
            "bmp" -> BmpWriter.write(bitmap, out)
            "ico" -> IcoWriter.write(bitmap, out)
            "tiff" -> TiffCodec.write(bitmap, out)
            "gif" -> GifWriter.write(bitmap, out)
            else -> throw IOException("no encoder for $formatId")
        }
    }

    @Suppress("DEPRECATION")
    private fun webp(quality: Int): Bitmap.CompressFormat = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> Bitmap.CompressFormat.WEBP
        quality >= 100 -> Bitmap.CompressFormat.WEBP_LOSSLESS
        else -> Bitmap.CompressFormat.WEBP_LOSSY
    }

    /** JPEG has no alpha: transparent areas become white, not black. */
    fun flatten(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
        Canvas(out).apply {
            drawColor(Color.WHITE)
            drawBitmap(bitmap, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return out
    }

    private val ExifInterface.rotationDegrees: Int
        get() = when (getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }

    /** True when any pixel is not fully opaque (hasAlpha() only says the format could have it). */
    fun hasTransparency(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            if (row.any { (it ushr 24) != 0xFF }) return true
        }
        return false
    }
}

/** Little-endian writer helpers for BMP and ICO headers. */
internal fun OutputStream.le16(v: Int) { write(v and 0xFF); write((v shr 8) and 0xFF) }
internal fun OutputStream.le32(v: Int) { le16(v and 0xFFFF); le16((v ushr 16) and 0xFFFF) }

/** BMP: 24-bit when opaque; 32-bit BGRA with a V4 header (alpha mask) otherwise. Bottom-up rows. */
internal object BmpWriter {
    fun write(bitmap: Bitmap, out: OutputStream) {
        val w = bitmap.width
        val h = bitmap.height
        val alpha = ImageCodec.hasTransparency(bitmap)
        val bpp = if (alpha) 32 else 24
        val rowSize = ((bpp * w + 31) / 32) * 4
        val headerSize = if (alpha) 108 else 40
        val dataOffset = 14 + headerSize
        val buf = out.buffered(1 shl 16)
        buf.write('B'.code); buf.write('M'.code)
        buf.le32(dataOffset + rowSize * h); buf.le32(0); buf.le32(dataOffset)
        buf.le32(headerSize); buf.le32(w); buf.le32(h); buf.le16(1); buf.le16(bpp)
        buf.le32(if (alpha) 3 else 0) // BI_BITFIELDS : BI_RGB
        buf.le32(rowSize * h); buf.le32(2835); buf.le32(2835); buf.le32(0); buf.le32(0)
        if (alpha) {
            buf.le32(0x00FF0000); buf.le32(0x0000FF00); buf.le32(0x000000FF); buf.le32(0xFF000000.toInt())
            buf.le32(0x73524742) // 'sRGB'
            repeat(12) { buf.le32(0) } // endpoints + gamma
        }
        val row = IntArray(w)
        val pad = rowSize - w * (bpp / 8)
        for (y in h - 1 downTo 0) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (p in row) {
                buf.write(p and 0xFF); buf.write((p shr 8) and 0xFF); buf.write((p shr 16) and 0xFF)
                if (alpha) buf.write((p ushr 24) and 0xFF)
            }
            repeat(pad) { buf.write(0) }
        }
        buf.flush()
    }
}

/** ICO with one PNG-encoded image, scaled to fit 256 × 256 (the ICO maximum). */
internal object IcoWriter {
    fun write(bitmap: Bitmap, out: OutputStream) {
        val scale = minOf(1f, 256f / maxOf(bitmap.width, bitmap.height))
        val icon = if (scale < 1f) {
            Bitmap.createScaledBitmap(bitmap, maxOf(1, (bitmap.width * scale).toInt()), maxOf(1, (bitmap.height * scale).toInt()), true)
        } else bitmap
        val png = java.io.ByteArrayOutputStream().also { icon.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        out.le16(0); out.le16(1); out.le16(1)
        out.write(icon.width and 0xFF) // 256 is written as 0
        out.write(icon.height and 0xFF)
        out.write(0); out.write(0); out.le16(1); out.le16(32)
        out.le32(png.size); out.le32(6 + 16)
        out.write(png)
        out.flush()
    }
}
