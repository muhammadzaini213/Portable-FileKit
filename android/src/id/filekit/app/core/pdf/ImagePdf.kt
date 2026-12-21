package id.filekit.app.core.pdf

import android.graphics.Bitmap
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.convert.image.PngWriter
import id.filekit.app.core.image.MetadataStripper
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Images → PDF, one page each, written straight to disk. A JPEG goes in as it is, without its
 * metadata: no quality is lost, the file stays small and no pixels are held in memory.
 */
internal object ImagePdf {

    /** What a JPEG's headers say; [components] 1 is grey, 3 is colour. */
    private class Jpeg(val width: Int, val height: Int, val components: Int, val icc: ByteArray?)

    /** An image object, its size as shown, and the EXIF orientation still to apply. */
    private class Placed(val id: Int, val width: Int, val height: Int, val orientation: Int = 1)

    fun write(out: File, images: List<Pair<File, String>>, pageSize: PdfPageSize, onImage: (index: Int) -> Unit) {
        PdfFile(out).use { pdf ->
            val profiles = HashMap<Int, Int>() // profile hash -> object; phones use one for all photos
            val pages = pdf.reserve()
            val kids = images.mapIndexed { index, (file, formatId) ->
                onImage(index)
                page(pdf, pages, place(pdf, file, formatId, profiles), pageSize)
            }
            pdf.put(pages, P.Dict(mapOf(
                "Type" to P.Name("Pages"), "Kids" to P.Arr(kids.map { P.Ref(it) }), "Count" to number(kids.size),
            )))
            pdf.finish(pdf.add(P.Dict(mapOf("Type" to P.Name("Catalog"), "Pages" to P.Ref(pages)))))
        }
    }

    private fun page(pdf: PdfFile, pages: Int, image: Placed, size: PdfPageSize): Int {
        val (pw, ph) = when (size) {
            PdfPageSize.A4 -> 595 to 842
            PdfPageSize.LETTER -> 612 to 792
            PdfPageSize.FIT -> (image.width * 0.75).roundToInt().coerceIn(72, 14_400) to
                (image.height * 0.75).roundToInt().coerceIn(72, 14_400)
        }
        val scale = min(pw.toDouble() / image.width, ph.toDouble() / image.height)
        val w = image.width * scale
        val h = image.height * scale
        val x = (pw - w) / 2
        val y = (ph - h) / 2
        // Where the image's unit square lands; PDF's y axis points up.
        val m = when (image.orientation) {
            2 -> doubleArrayOf(-w, 0.0, 0.0, h, x + w, y)
            3 -> doubleArrayOf(-w, 0.0, 0.0, -h, x + w, y + h)
            4 -> doubleArrayOf(w, 0.0, 0.0, -h, x, y + h)
            5 -> doubleArrayOf(0.0, -h, -w, 0.0, x + w, y + h)
            6 -> doubleArrayOf(0.0, -h, w, 0.0, x, y + h)
            7 -> doubleArrayOf(0.0, h, w, 0.0, x, y)
            8 -> doubleArrayOf(0.0, h, -w, 0.0, x + w, y)
            else -> doubleArrayOf(w, 0.0, 0.0, h, x, y)
        }
        val draw = "q ${m.joinToString(" ") { String.format(java.util.Locale.ROOT, "%.4f", it) }} cm /I Do Q"
        val content = pdf.add(P.Stream(P.Dict(emptyMap()), draw.toByteArray()))
        return pdf.add(P.Dict(mapOf(
            "Type" to P.Name("Page"),
            "Parent" to P.Ref(pages),
            "MediaBox" to P.Arr(listOf(0, 0, pw, ph).map { number(it) }),
            "Resources" to P.Dict(mapOf("XObject" to P.Dict(mapOf("I" to P.Ref(image.id))))),
            "Contents" to P.Ref(content),
        )))
    }

    private fun place(pdf: PdfFile, file: File, formatId: String, profiles: MutableMap<Int, Int>): Placed {
        if (formatId == "jpg") {
            val info = try { file.inputStream().use { read(it) } } catch (e: EOFException) { null }
            if (info != null) {
                ImageCodec.check(file) // a damaged photo must not end up as a blank page
                val id = embed(pdf, info, profiles) { MetadataStripper.strip("jpg", file, it) }
                val o = MetadataStripper.orientation(file)
                return if (o >= 5) Placed(id, info.height, info.width, o) else Placed(id, info.width, info.height, o)
            }
        }
        val bitmap = ImageCodec.decode(file, formatId)
        try {
            if (formatId == "heic" || formatId == "avif") {
                // Photos: as JPEG they stay near their size; pixel for pixel they would be 20 times larger.
                val data = ByteArrayOutputStream().also { ImageCodec.encode(bitmap, "jpg", 95, it) }.toByteArray()
                val info = data.inputStream().use { read(it) }
                if (info != null) return Placed(embed(pdf, info, profiles) { it.write(data) }, info.width, info.height)
            }
            return Placed(pixels(pdf, bitmap), bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun image(w: Int, h: Int, colorSpace: P, filter: String) = mapOf(
        "Type" to P.Name("XObject"), "Subtype" to P.Name("Image"), "Width" to number(w), "Height" to number(h),
        "ColorSpace" to colorSpace, "BitsPerComponent" to number(8), "Filter" to P.Name(filter),
    )

    private fun number(v: Int) = P.Num(v.toString())

    private fun embed(pdf: PdfFile, jpeg: Jpeg, profiles: MutableMap<Int, Int>, data: (OutputStream) -> Unit): Int {
        val device = P.Name(if (jpeg.components == 1) "DeviceGray" else "DeviceRGB")
        val space = if (jpeg.icc == null) device else P.Arr(listOf(P.Name("ICCBased"), P.Ref(
            profiles.getOrPut(jpeg.icc.contentHashCode()) {
                pdf.addStream(mapOf("N" to number(jpeg.components), "Alternate" to device, "Filter" to P.Name("FlateDecode"))) { o ->
                    DeflaterOutputStream(o).run { write(jpeg.icc); finish() }
                }
            },
        )))
        return pdf.addStream(image(jpeg.width, jpeg.height, space, "DCTDecode"), data)
    }

    /** Lossless RGB, transparent areas on white. */
    private fun pixels(pdf: PdfFile, bitmap: Bitmap): Int {
        val w = bitmap.width
        val parms = P.Dict(mapOf("Predictor" to number(15), "Colors" to number(3), "Columns" to number(w)))
        return pdf.addStream(image(w, bitmap.height, P.Name("DeviceRGB"), "FlateDecode") + ("DecodeParms" to parms)) { o ->
            val deflater = Deflater()
            val deflate = DeflaterOutputStream(o, deflater, 1 shl 16)
            PngWriter.filteredRows(bitmap, alpha = false, deflate)
            deflate.finish()
            deflater.end()
        }
    }

    /** Reads the headers; null when PDF cannot hold this kind (CMYK, 12-bit, arithmetic coding). */
    private fun read(input: InputStream): Jpeg? {
        val inp = DataInputStream(input.buffered())
        if (inp.readUnsignedShort() != 0xFFD8) return null
        val icc = java.util.TreeMap<Int, ByteArray>()
        while (true) {
            var marker = inp.readUnsignedByte()
            if (marker != 0xFF) return null
            while (marker == 0xFF) marker = inp.readUnsignedByte()
            val length = inp.readUnsignedShort() - 2
            if (length < 0) return null
            val body = ByteArray(length).also { inp.readFully(it) }
            when (marker) {
                0xE2 -> if (length > 14 && String(body, 0, 11, Charsets.US_ASCII) == "ICC_PROFILE") {
                    icc[body[12].toInt() and 0xFF] = body.copyOfRange(14, length)
                }
                0xC0, 0xC1, 0xC2 -> {
                    if (length < 6) return null
                    fun u16(i: Int) = (body[i].toInt() and 0xFF shl 8) or (body[i + 1].toInt() and 0xFF)
                    val components = body[5].toInt()
                    if (body[0].toInt() != 8 || (components != 1 && components != 3) || u16(1) == 0 || u16(3) == 0) return null
                    val profile = ByteArrayOutputStream().also { o -> icc.values.forEach(o::write) }.toByteArray()
                    val fits = profile.size > 128 && String(profile, 16, 4, Charsets.US_ASCII) == if (components == 1) "GRAY" else "RGB "
                    return Jpeg(u16(3), u16(1), components, profile.takeIf { fits })
                }
                0xC3, in 0xC5..0xC7, in 0xC9..0xCB, in 0xCD..0xCF, 0xD9, 0xDA -> return null
            }
        }
    }
}
