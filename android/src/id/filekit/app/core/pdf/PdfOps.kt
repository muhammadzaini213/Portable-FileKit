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

/**
 * One source page in the output, with extra rotation in degrees (clockwise). [overlay] is a page
 * drawn over it, stretched to the part of the page that shows, as it shows (the OCR text layer:
 * a page of [TextLayer] made from a picture of this page).
 */
data class PagePick(val doc: PdfDoc, val index: Int, val rotation: Int = 0, val overlay: PdfDoc.Page? = null)

/** Classic xref table output, no object streams. */
object PdfOps {

    /**
     * Writes pages from one or more PDFs into a new PDF. Pages keep their vectors, fonts, text,
     * links and comments; only the objects each page needs are copied, so unused objects, old
     * revisions and the original metadata are dropped. Form fields keep their look and value,
     * but there is no form around them any more.
     */
    fun write(out: File, picks: List<PagePick>) {
        if (picks.isEmpty()) throw PdfUnreadable("no pages")
        PdfFile(out).use { Writer(it).write(picks) }
    }

    /**
     * Makes the images smaller and drops unused objects. Everything else stays: text, links,
     * comments, bookmarks and forms.
     */
    fun compress(
        doc: PdfDoc,
        out: File,
        level: Level,
        greyscale: Boolean = false,
        keepMetadata: Boolean = false,
        checkCancelled: () -> Unit = {},
    ) {
        val masks = doc.maskIds() // they have to stay grey and exact
        PdfRewrite.write(doc, out, dropMetadata = !keepMetadata, cleanComments = false, checkCancelled = checkCancelled, replace = { id, stream ->
            if (id in masks) null else PdfImages.recompress(doc, stream, level, greyscale)
        })
    }

    private class Writer(private val file: PdfFile) {
        private val maps = HashMap<PdfDoc, HashMap<Int, Int>>()
        private val pageMaps = HashMap<PdfDoc, HashMap<Int, Int>>()
        private val firstPageOf = HashMap<PdfDoc, Int>()
        /** Objects that have an id but are not copied yet. A queue, because chains can be very long. */
        private val pending = ArrayDeque<Triple<PdfDoc, P?, Int>>()

        private fun reserve(): Int = file.reserve()

        /** Written to disk at once, so only the object at hand is in memory. */
        private fun set(id: Int, v: P) = file.put(id, v)

        fun write(picks: List<PagePick>) {
            val pagesOf = HashMap<PdfDoc, List<PdfDoc.Page>>()
            val resolved = picks.map { pick ->
                val pages = pagesOf.getOrPut(pick.doc) { pick.doc.pages() }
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
                if (resources != null && pick.overlay == null) dict["Resources"] = copyValue(src, resources)
                val contents = page.dict["Contents"]
                if (contents != null) dict["Contents"] = copyValue(src, contents)
                pick.overlay?.let { overlay(src, page, it, dict) }
                page.dict["Group"]?.let { dict["Group"] = copyValue(src, it) }
                copyAnnots(src, page, pageIds[i])?.let { dict["Annots"] = it }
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
            while (pending.isNotEmpty()) {
                val (doc, value, id) = pending.removeFirst()
                set(id, if (value == null) P.Null else copyValue(doc, value))
            }
            val catalogId = reserve()
            set(catalogId, P.Dict(catalog))
            file.finish(catalogId)
        }

        /**
         * Draws [over] on top of [page] as a form XObject. The page's own drawing is wrapped in
         * q/Q, so whatever state it leaves behind cannot move the overlay.
         */
        private fun overlay(src: PdfDoc, page: PdfDoc.Page, over: PdfDoc.Page, dict: LinkedHashMap<String, P>) {
            val od = over.doc
            val obox = TextLayer.box(od, over.dict)
            val data = TextLayer.contents(od, over.dict)
            val form = LinkedHashMap<String, P>()
            form["Type"] = P.Name("XObject")
            form["Subtype"] = P.Name("Form")
            form["BBox"] = P.Arr(obox.map { P.Num(TextLayer.num(it)) })
            form["Matrix"] = P.Arr(listOf(1.0, 0.0, 0.0, 1.0, -obox[0], -obox[1]).map { P.Num(TextLayer.num(it)) })
            over.dict["Resources"]?.let { form["Resources"] = copyValue(od, it) }
            form["Filter"] = P.Name("FlateDecode")
            val formId = file.add(P.Stream(P.Dict(form), TextLayer.deflate(data)))

            // The page's resources with one more XObject, as a dictionary of this page alone: the
            // original may be shared with other pages.
            val base = LinkedHashMap<String, P>()
            src.dict(page.dict["Resources"])?.map?.forEach { (k, v) -> if (k != "XObject") base[k] = copyValue(src, v) }
            val xobjects = LinkedHashMap<String, P>()
            src.dict(src.dict(page.dict["Resources"])?.get("XObject"))?.map?.forEach { (k, v) -> xobjects[k] = copyValue(src, v) }
            var name = "FkText"
            while (name in xobjects) name += "x"
            xobjects[name] = P.Ref(formId)
            base["XObject"] = P.Dict(xobjects)
            dict["Resources"] = P.Dict(base)

            val rotation = ((((src.resolve(page.dict["Rotate"]) as? P.Num)?.int ?: 0) % 360) + 360) % 360
            val m = TextLayer.matrix(TextLayer.box(src, page.dict), rotation, obox[2] - obox[0], obox[3] - obox[1])
            val before = file.add(P.Stream(P.Dict(emptyMap()), "q\n".toByteArray()))
            val after = file.add(P.Stream(P.Dict(emptyMap()),
                "\nQ\nq ${m.joinToString(" ") { TextLayer.num(it) }} cm /$name Do Q\n".toByteArray()))
            val own = when (val c = dict["Contents"]) {
                null -> emptyList()
                is P.Arr -> c.items
                else -> listOf(c)
            }
            dict["Contents"] = P.Arr(listOf(P.Ref(before)) + own + P.Ref(after))
        }

        /** Links, comments and form fields of one page, as new objects that belong to page [pageId]. */
        private fun copyAnnots(doc: PdfDoc, page: PdfDoc.Page, pageId: Int): P.Arr? {
            val items = (doc.resolve(page.dict["Annots"]) as? P.Arr)?.items ?: return null
            val annots = items.mapNotNull { item -> doc.dict(item)?.let { item to it } }
            // All ids first: a comment and its pop-up refer to each other. A page that is taken
            // twice gets its own copies.
            val map = maps.getOrPut(doc) { HashMap() }
            val ids = annots.map { (item, _) -> reserve().also { if (item is P.Ref) map[item.id] = it } }
            for ((i, annot) in annots.withIndex()) {
                val copy = copyValue(doc, standalone(doc, annot.second)) as P.Dict
                set(ids[i], P.Dict(copy.map + ("P" to P.Ref(pageId))))
            }
            return P.Arr(ids.map { P.Ref(it) })
        }

        /** An annotation without what only works inside its old document. */
        private fun standalone(doc: PdfDoc, annot: P.Dict): P.Dict {
            val out = LinkedHashMap(annot.map)
            // Names of destinations are kept in the old catalog.
            annot["Dest"]?.let { out["Dest"] = doc.destination(it) ?: P.Null }
            val action = doc.dict(annot["A"])
            val kind = doc.name(action?.get("S"))
            if (action != null && kind == "GoTo") {
                out["A"] = P.Dict(action.map - "SD" + ("D" to (doc.destination(action["D"]) ?: P.Null)))
            }
            if (doc.name(annot["Subtype"]) == "Widget") {
                // The parent field leads to the fields of all other pages: take what it says instead.
                var field = doc.dict(annot["Parent"])
                var depth = 0
                while (field != null && depth++ < 32) {
                    for (key in FIELD_KEYS) if (key !in out) field[key]?.let { out[key] = it }
                    field = doc.dict(field["Parent"])
                }
                if (kind in FORM_ACTIONS) out.remove("A")
                out.remove("AA")
            }
            return P.Dict(out)
        }

        private fun copyValue(doc: PdfDoc, v: P): P = when (v) {
            is P.Ref -> P.Ref(copyRef(doc, v.id))
            is P.Arr -> P.Arr(v.items.map { copyValue(doc, it) })
            is P.Dict -> P.Dict(LinkedHashMap<String, P>().also { m ->
                for ((k, x) in v.map) if (keep(doc, v, k)) m[k] = copyValue(doc, x)
            })
            is P.Stream -> copyStream(doc, v)
            else -> v
        }

        /** XMP and app data inside pages and images go too, and the way from one form field to all others. */
        private fun keep(doc: PdfDoc, dict: P.Dict, key: String) = when (key) {
            "Metadata", "PieceInfo" -> false
            "Parent", "Kids" -> doc.name(dict["Subtype"]) != "Widget"
            else -> true
        }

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
            pending.addLast(Triple(doc, value, id))
            return id
        }

        private fun copyStream(doc: PdfDoc, s: P.Stream): P.Stream {
            val dict = copyValue(doc, P.Dict(s.dict.map - "Length")) as P.Dict
            return P.Stream(dict) { s.data }
        }

        private companion object {
            /** What a form field may take over from the fields above it. */
            val FIELD_KEYS = listOf("FT", "Ff", "V", "DV", "DA", "Q", "MaxLen", "Opt")
            val FORM_ACTIONS = listOf("SubmitForm", "ResetForm", "Hide", "JavaScript")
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
            val filters = doc.filters(s)
            // For a JPEG wrapped once more this is the JPEG itself.
            val original = try { doc.jpegData(s) ?: s.data } catch (e: PdfUnreadable) { return null }
            val maxSide = MAX_SIDE.getValue(level)
            val decoded: Bitmap = when (filters.lastOrNull()) {
                "DCTDecode", "DCT" -> BitmapFactory.decodeByteArray(original, 0, original.size, BitmapFactory.Options().apply {
                    // A photo far above the limit is read at half size, a quarter …
                    while (maxOf(w, h) / (inSampleSize.coerceAtLeast(1) * 2) >= maxSide) inSampleSize = inSampleSize.coerceAtLeast(1) * 2
                })
                "FlateDecode", "Fl" -> decodeRaw(doc, s, w, h)
                else -> null
            } ?: return null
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
            if (data.size >= original.size) {
                if (filters.size == 1 || original === s.data) return null
                // Recompressing does not pay, but dropping the wrapping does.
                val kept = LinkedHashMap(s.dict.map)
                kept["Filter"] = P.Name("DCTDecode")
                kept.remove("DecodeParms")
                return P.Stream(P.Dict(kept), original)
            }
            // The rest stays: the layer it is on, its place in the document structure, …
            val dict = LinkedHashMap(s.dict.map - "DecodeParms" - "Alternates")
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
            val raw = try { doc.decodeStream(s, w * h * channels + h + 1024) /* PNG predictor: one more byte per row */ } catch (e: PdfUnreadable) { return null }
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
