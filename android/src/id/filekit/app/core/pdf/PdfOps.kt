package id.filekit.app.core.pdf

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import id.filekit.app.core.compress.ImageCompression
import id.filekit.app.core.compress.Level
import java.io.ByteArrayOutputStream
import java.io.File

/** One source page in the output, with extra rotation in degrees (clockwise). */
data class PagePick(val doc: PdfDoc, val index: Int, val rotation: Int = 0)

data class PdfWriteOptions(
    /** Recompress images and drop unused objects; null copies pages without touching images. */
    val compress: Level? = null,
    val greyscale: Boolean = false,
    val keepMetadata: Boolean = false,
)

/**
 * Writes pages from one or more PDFs into a new PDF. Pages keep their vectors, fonts and text;
 * only the objects each page needs are copied, so unused objects, old revisions and the original
 * metadata are dropped. Classic xref table output, no object streams.
 */
object PdfOps {

    fun write(out: File, picks: List<PagePick>, options: PdfWriteOptions = PdfWriteOptions()) {
        if (picks.isEmpty()) throw PdfUnreadable("no pages")
        val data = build(picks, options)
        out.writeBytes(data)
    }

    fun build(picks: List<PagePick>, options: PdfWriteOptions): ByteArray = Writer(options).write(picks)

    private class Writer(private val opts: PdfWriteOptions) {
        private val objects = ArrayList<P?>(1).apply { add(null) } // id 1 is index 1
        private val maps = HashMap<PdfDoc, HashMap<Int, Int>>()
        private val pageMaps = HashMap<PdfDoc, HashMap<Int, Int>>()
        private val firstPageOf = HashMap<PdfDoc, Int>()

        private fun reserve(): Int {
            objects.add(null)
            return objects.size - 1
        }

        private fun set(id: Int, v: P?) {
            objects[id] = v
        }

        fun write(picks: List<PagePick>): ByteArray {
            val resolved = picks.map { pick ->
                val pages = pick.doc.pages()
                if (pick.index !in pages.indices) throw PdfUnreadable("page ${pick.index + 1} is missing")
                Triple(pick, pages[pick.index], pages)
            }
            // Reserve all page objects first so references between pages stay valid.
            val pageIds = ArrayList<Int>()
            for ((pick, page, _) in resolved) {
                val id = reserve()
                pageIds += id
                pageMaps.getOrPut(pick.doc) { HashMap() }[page.objId] = id
                if (pick.doc !in firstPageOf) firstPageOf[pick.doc] = id
            }
            val pagesId = reserve()
            for ((i, item) in resolved.withIndex()) {
                val (pick, page, _) = item
                val src = page.doc
                val dict = LinkedHashMap<String, P>()
                dict["Type"] = P.Name("Page")
                dict["Parent"] = P.Ref(pagesId)
                val media = src.resolve(page.dict["MediaBox"]) as? P.Arr
                    ?: P.Arr(listOf(P.Num("0"), P.Num("0"), P.Num("612"), P.Num("792")))
                dict["MediaBox"] = copyValue(src, media)
                (src.resolve(page.dict["CropBox"]) as? P.Arr)?.let { dict["CropBox"] = copyValue(src, it) }
                val resources = page.dict["Resources"]
                if (resources != null) dict["Resources"] = copyValue(src, resources)
                val contents = page.dict["Contents"]
                if (contents != null) dict["Contents"] = copyValue(src, contents)
                val baseRot = (src.resolve(page.dict["Rotate"]) as? P.Num)?.int ?: 0
                val rot = ((baseRot + pick.rotation) % 360 + 360) % 360
                if (rot != 0) dict["Rotate"] = P.Num(rot.toString())
                (src.resolve(page.dict["UserUnit"]) as? P.Num)?.let { dict["UserUnit"] = P.Num(it.raw) }
                set(pageIds[i], P.Dict(dict))
            }
            set(pagesId, P.Dict(mapOf(
                "Type" to P.Name("Pages"),
                "Kids" to P.Arr(pageIds.map { P.Ref(it) }),
                "Count" to P.Num(pageIds.size.toString()),
            )))
            val catalog = LinkedHashMap<String, P>()
            catalog["Type"] = P.Name("Catalog")
            catalog["Pages"] = P.Ref(pagesId)
            if (opts.keepMetadata) {
                val src = resolved.first().first.doc
                val (info, metadata) = src.metadata()
                if (info != null) {
                    infoId = reserve()
                    set(infoId!!, copyValue(src, info)) // re-set below with real id
                }
                if (metadata != null) catalog["Metadata"] = copyValue(src, metadata)
            }
            val catalogId = reserve()
            set(catalogId, P.Dict(catalog))
            return serialize(catalogId)
        }

        private var infoId: Int? = null

        private fun copyValue(doc: PdfDoc, v: P): P = when (v) {
            is P.Ref -> P.Ref(copyRef(doc, v.id))
            is P.Arr -> P.Arr(v.items.map { copyValue(doc, it) })
            is P.Dict -> P.Dict(LinkedHashMap<String, P>().also { m ->
                for ((k, x) in v.map) if (keep(k)) m[k] = copyValue(doc, x)
            })
            is P.Stream -> copyStream(doc, v)
            else -> v
        }

        /** Without "keep metadata", XMP and app data inside pages and images go too. */
        private fun keep(key: String) = opts.keepMetadata || (key != "Metadata" && key != "PieceInfo")

        private fun copyRef(doc: PdfDoc, oldId: Int): Int {
            pageMaps[doc]?.get(oldId)?.let { return it }
            val map = maps.getOrPut(doc) { HashMap() }
            map[oldId]?.let { return it }
            val value = doc.obj(oldId)
            // A reference to a page we did not select (a link destination): point it at the
            // first selected page instead of copying the whole old page.
            if (value is P.Dict && doc.name(value["Type"]) == "Page") {
                return firstPageOf[doc] ?: (pageMaps[doc]?.values?.firstOrNull() ?: 1)
            }
            val id = reserve()
            map[oldId] = id
            set(id, if (value == null) P.Null else copyValue(doc, value))
            return id
        }

        private fun copyStream(doc: PdfDoc, s: P.Stream): P.Stream {
            val level = opts.compress
            val replaced = if (level != null) PdfImages.recompress(doc, s, level, opts.greyscale) else null
            val src = replaced ?: s
            val dict = LinkedHashMap<String, P>()
            for ((k, v) in src.dict.map) {
                if (k == "Length" || !keep(k)) continue
                dict[k] = copyValue(doc, v)
            }
            return P.Stream(P.Dict(dict), src.data)
        }

        // --- Serialization ------------------------------------------------------

        private fun serialize(rootId: Int): ByteArray {
            val out = ByteArrayOutputStream()
            fun write(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
            write("%PDF-1.7\n")
            out.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))
            val offsets = IntArray(objects.size)
            for (id in 1 until objects.size) {
                offsets[id] = out.size()
                write("$id 0 obj\n")
                writeValue(objects[id] ?: P.Null, out)
                write("\nendobj\n")
            }
            val xref = out.size()
            write("xref\n0 ${objects.size}\n")
            write("0000000000 65535 f \n")
            for (id in 1 until objects.size) {
                write(String.format("%010d 00000 n \n", offsets[id]))
            }
            write("trailer\n<< /Size ${objects.size} /Root $rootId 0 R")
            infoId?.let { write(" /Info $it 0 R") }
            write(" >>\nstartxref\n$xref\n%%EOF\n")
            return out.toByteArray()
        }

        private fun writeValue(v: P, out: ByteArrayOutputStream) {
            when (v) {
                is P.Null -> out.write("null".toByteArray())
                is P.Bool -> out.write((if (v.v) "true" else "false").toByteArray())
                is P.Num -> out.write(v.raw.toByteArray(Charsets.ISO_8859_1))
                is P.Name -> out.write(escapeName(v.v).toByteArray(Charsets.ISO_8859_1))
                is P.Str -> out.write(v.raw.toByteArray(Charsets.ISO_8859_1))
                is P.Ref -> out.write("${v.id} 0 R".toByteArray())
                is P.Arr -> {
                    out.write("[".toByteArray())
                    v.items.forEachIndexed { i, item ->
                        if (i > 0) out.write(" ".toByteArray())
                        writeValue(item, out)
                    }
                    out.write("]".toByteArray())
                }
                is P.Dict -> writeDict(v, out)
                is P.Stream -> {
                    val dict = LinkedHashMap(v.dict.map)
                    dict["Length"] = P.Num(v.data.size.toString())
                    writeDict(P.Dict(dict), out)
                    out.write("\nstream\n".toByteArray())
                    out.write(v.data)
                    out.write("\nendstream".toByteArray())
                }
            }
        }

        private fun writeDict(d: P.Dict, out: ByteArrayOutputStream) {
            out.write("<<".toByteArray())
            for ((k, v) in d.map) {
                out.write(" ".toByteArray())
                out.write(escapeName(k).toByteArray(Charsets.ISO_8859_1))
                out.write(" ".toByteArray())
                writeValue(v, out)
            }
            out.write(" >>".toByteArray())
        }

        private fun escapeName(name: String): String {
            val sb = StringBuilder("/")
            for (c in name) {
                val code = c.code
                if (code in 33..126 && c !in "#()<>[]{}/%") sb.append(c)
                else sb.append(String.format("#%02X", code and 0xFF))
            }
            return sb.toString()
        }
    }

    /** Recompresses image XObjects for the PDF compression presets. */
    private object PdfImages {

        private val MAX_SIDE = mapOf(Level.HIGH to 2200, Level.MEDIUM to 1600, Level.LOW to 1200)
        private val QUALITY = mapOf(Level.HIGH to 85, Level.MEDIUM to 70, Level.LOW to 50)

        fun recompress(doc: PdfDoc, s: P.Stream, level: Level, greyscale: Boolean): P.Stream? {
            if (doc.name(s.dict["Subtype"]) != "Image") return null
            if (s.dict["SMask"] != null || s.dict["Mask"] != null || s.dict["Decode"] != null) return null
            if ((doc.resolve(s.dict["ImageMask"]) as? P.Bool)?.v == true) return null
            val w = doc.num(s.dict["Width"])?.toInt() ?: return null
            val h = doc.num(s.dict["Height"])?.toInt() ?: return null
            if (w <= 0 || h <= 0 || w.toLong() * h > 60_000_000L) return null
            if ((doc.num(s.dict["BitsPerComponent"]) ?: 8.0).toInt() != 8) return null
            val filter = when (val f = doc.resolve(s.dict["Filter"])) {
                is P.Name -> f.v
                is P.Arr -> if (f.items.size == 1) doc.name(f.items[0]) else null
                else -> null
            }
            val decoded: Bitmap = when (filter) {
                "DCTDecode", "DCT" -> BitmapFactory.decodeByteArray(s.data, 0, s.data.size)
                "FlateDecode", "Fl" -> {
                    if (s.dict["DecodeParms"] != null) null
                    else decodeRaw(doc, s, w, h)
                }
                else -> null
            } ?: return null
            val maxSide = MAX_SIDE.getValue(level)
            val scaled = ImageCompression.scale(decoded, maxSide)
            if (scaled !== decoded) decoded.recycle()
            var bitmap: Bitmap = scaled
            if (greyscale) {
                val matrix = ColorMatrix().apply { setSaturation(0f) }
                val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(matrix) }
                val grey = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
                android.graphics.Canvas(grey).apply {
                    drawColor(android.graphics.Color.WHITE)
                    drawBitmap(bitmap, 0f, 0f, paint)
                }
                bitmap.recycle()
                bitmap = grey
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY.getValue(level), out)
            val data = out.toByteArray()
            val bw = bitmap.width
            val bh = bitmap.height
            bitmap.recycle()
            if (data.size >= s.data.size) return null
            val dict = LinkedHashMap<String, P>()
            dict["Type"] = P.Name("XObject")
            dict["Subtype"] = P.Name("Image")
            dict["Width"] = P.Num(bw.toString())
            dict["Height"] = P.Num(bh.toString())
            dict["ColorSpace"] = P.Name("DeviceRGB")
            dict["BitsPerComponent"] = P.Num("8")
            dict["Filter"] = P.Name("DCTDecode")
            return P.Stream(P.Dict(dict), data)
        }

        private fun decodeRaw(doc: PdfDoc, s: P.Stream, w: Int, h: Int): Bitmap? {
            val cs = doc.name(s.dict["ColorSpace"]) ?: return null
            val channels = when (cs) {
                "DeviceRGB" -> 3
                "DeviceGray" -> 1
                else -> return null
            }
            val raw = doc.decodeStream(s)
            if (raw.size < w * h * channels) return null
            val pixels = IntArray(w * h)
            if (channels == 3) {
                for (i in pixels.indices) {
                    val r = raw[i * 3].toInt() and 0xFF
                    val g = raw[i * 3 + 1].toInt() and 0xFF
                    val b = raw[i * 3 + 2].toInt() and 0xFF
                    pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            } else {
                for (i in pixels.indices) {
                    val v = raw[i].toInt() and 0xFF
                    pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
            }
            return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
        }
    }
}
