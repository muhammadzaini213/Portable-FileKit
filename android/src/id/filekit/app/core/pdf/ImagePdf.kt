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
import kotlin.math.ceil
import kotlin.math.max

/** An image for a PDF; [turns] are quarter turns to the right. */
class ImageSource(val file: File, val formatId: String, val turns: Int = 0) {
    /** In pixels, upright and turned. */
    val size: Size by lazy { ImageCodec.size(file, formatId).let { (w, h) -> Size(w.toDouble(), h.toDouble()).turned(turns) } }
}

/**
 * Images → PDF, written straight to disk. A JPEG goes in as it is, without its metadata: no
 * quality is lost, the file stays small and no pixels are held in memory.
 */
internal object ImagePdf {

    /** Almost small enough is not worth encoding again. */
    private const val TOLERANCE = 1.1

    /** What a JPEG's headers say; [components] 1 is grey, 3 is colour. */
    private class Jpeg(val width: Int, val height: Int, val components: Int, val icc: ByteArray?)

    /** An image object, its size before turning, and the EXIF orientation still to apply. */
    private class Placed(val id: Int, val width: Int, val height: Int, val orientation: Int = 1)

    fun write(out: File, images: List<ImageSource>, sheet: Sheet, onImage: (index: Int) -> Unit) {
        val plan = SheetLayout.plan(images.map { it.size }, sheet)
        PdfFile(out).use { pdf ->
            val profiles = HashMap<Int, Int>() // profile hash -> object; phones use one for all photos
            val pages = pdf.reserve()
            val kids = plan.map { page ->
                val draw = StringBuilder()
                val objects = LinkedHashMap<String, P>()
                page.cells.forEachIndexed { number, cell ->
                    onImage(cell.image)
                    val source = images[cell.image]
                    val image = place(pdf, source, cell, sheet, profiles)
                    val orientation = turned(image.orientation, source.turns)
                    val size = Size(image.width.toDouble(), image.height.toDouble()).turned(if (orientation >= 5) 1 else 0)
                    draw.append(draw("I$number", cell.shown(size, sheet.fill), cell, page.height, sheet.fill, orientation))
                    objects["I$number"] = P.Ref(image.id)
                }
                val content = pdf.add(P.Stream(P.Dict(emptyMap()), draw.toString().toByteArray()))
                pdf.add(P.Dict(mapOf(
                    "Type" to P.Name("Page"),
                    "Parent" to P.Ref(pages),
                    "MediaBox" to P.Arr(listOf(0, 0, page.width, page.height).map { number(it) }),
                    "Resources" to P.Dict(mapOf("XObject" to P.Dict(objects))),
                    "Contents" to P.Ref(content),
                )))
            }
            pdf.put(pages, P.Dict(mapOf(
                "Type" to P.Name("Pages"), "Kids" to P.Arr(kids.map { P.Ref(it) }), "Count" to number(kids.size),
            )))
            pdf.finish(pdf.add(P.Dict(mapOf("Type" to P.Name("Catalog"), "Pages" to P.Ref(pages)))))
        }
    }

    /** The EXIF orientation after [turns] more quarter turns to the right. */
    fun turned(orientation: Int, turns: Int): Int {
        var o = orientation
        repeat(turns % 4) {
            o = when (o) { 1 -> 6; 6 -> 3; 3 -> 8; 8 -> 1; 2 -> 7; 7 -> 4; 4 -> 5; 5 -> 2; else -> 6 }
        }
        return o
    }

    /** Draws the image [name] with the size [shown] in the middle of its cell. */
    fun draw(name: String, shown: Size, cell: SheetCell, pageHeight: Int, clip: Boolean, orientation: Int): String {
        fun numbers(vararg n: Double) = n.joinToString(" ") { String.format(java.util.Locale.ROOT, "%.4f", it) }
        val (w, h) = shown
        val bottom = pageHeight - cell.y - cell.height // here the y axis points up
        val x = cell.x + (cell.width - w) / 2
        val y = bottom + (cell.height - h) / 2
        // Where the image's unit square lands.
        val m = when (orientation) {
            2 -> numbers(-w, 0.0, 0.0, h, x + w, y)
            3 -> numbers(-w, 0.0, 0.0, -h, x + w, y + h)
            4 -> numbers(w, 0.0, 0.0, -h, x, y + h)
            5 -> numbers(0.0, -h, -w, 0.0, x + w, y + h)
            6 -> numbers(0.0, -h, w, 0.0, x, y + h)
            7 -> numbers(0.0, h, w, 0.0, x, y)
            8 -> numbers(0.0, h, -w, 0.0, x + w, y)
            else -> numbers(w, 0.0, 0.0, h, x, y)
        }
        val area = if (clip) "${numbers(cell.x, bottom, cell.width, cell.height)} re W n " else ""
        return "q $area$m cm /$name Do Q\n"
    }

    /** The image as it is in its file, or a smaller JPEG if it has more pixels than the quality needs. */
    private fun place(pdf: PdfFile, source: ImageSource, cell: SheetCell, sheet: Sheet, profiles: MutableMap<Int, Int>): Placed {
        val (file, formatId) = source.file to source.formatId
        if (sheet.quality != SheetQuality.ORIGINAL) {
            val shown = cell.shown(source.size, sheet.fill)
            val wanted = max(shown.width, shown.height) / 72 * sheet.quality.dpi
            if (max(source.size.width, source.size.height) > wanted * TOLERANCE) {
                val bitmap = ImageCodec.decode(file, formatId, max(1, ceil(wanted).toInt()))
                try {
                    return jpeg(pdf, bitmap, sheet.quality.jpeg, profiles)
                } finally {
                    bitmap.recycle()
                }
            }
        }
        if (formatId == "jpg") {
            val info = try { file.inputStream().use { read(it) } } catch (e: EOFException) { null }
            if (info != null) {
                ImageCodec.check(file) // a damaged photo must not end up as a blank page
                val id = embed(pdf, info, profiles) { MetadataStripper.strip("jpg", file, it) }
                return Placed(id, info.width, info.height, MetadataStripper.orientation(file))
            }
        }
        val bitmap = ImageCodec.decode(file, formatId)
        try {
            // Photos: as JPEG they stay near their size; pixel for pixel they would be 20 times larger.
            if (formatId == "heic" || formatId == "avif") return jpeg(pdf, bitmap, 95, profiles)
            return Placed(pixels(pdf, bitmap), bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun jpeg(pdf: PdfFile, bitmap: Bitmap, quality: Int, profiles: MutableMap<Int, Int>): Placed {
        val data = ByteArrayOutputStream().also { ImageCodec.encode(bitmap, "jpg", quality, it) }.toByteArray()
        val info = data.inputStream().use { read(it) } ?: return Placed(pixels(pdf, bitmap), bitmap.width, bitmap.height)
        return Placed(embed(pdf, info, profiles) { it.write(data) }, info.width, info.height)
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
