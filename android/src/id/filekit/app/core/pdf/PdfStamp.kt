package id.filekit.app.core.pdf

import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/** Where page numbers go on a page. */
enum class StampVertical { TOP, BOTTOM }
enum class StampHorizontal { LEFT, CENTRE, RIGHT }

/** Page numbers, a watermark of text or a picture, or a drawn signature on the pages of a PDF (#40). */
sealed class Stamp {
    abstract val suffix: String

    /** [format] has {n} for the number and {total} for the last number; [size] and [margin] are in points. */
    data class Numbers(
        val vertical: StampVertical = StampVertical.BOTTOM,
        val horizontal: StampHorizontal = StampHorizontal.CENTRE,
        val format: String = "{n}",
        val start: Long = 1,
        val size: Double = 11.0,
        val margin: Double = 10 * 72 / 25.4,
        val skipFirst: Boolean = false,
    ) : Stamp() {
        override val suffix get() = "numbered"
    }

    /** [size] in points, smaller if the text would not fit; [opacity] 0 to 1; [angle] in degrees
     * anticlockwise; [color] red, green and blue; [pages] such as "1-3,5", empty for all. */
    data class Watermark(
        val text: String,
        val size: Double = 60.0,
        val opacity: Double = 0.3,
        val angle: Double = 45.0,
        val color: Int = 0x808080,
        val pages: String = "",
    ) : Stamp() {
        override val suffix get() = "watermarked"
    }

    /** A picture in the middle of the pages: [pixels] are ARGB, [width] a part (0 to 1) of the page's width. */
    class Picture(
        val pixels: IntArray,
        val pixelWidth: Int,
        val pixelHeight: Int,
        val width: Double = 0.5,
        val opacity: Double = 0.3,
        val angle: Double = 45.0,
        val pages: String = "",
    ) : Stamp() {
        override val suffix get() = "watermarked"
    }

    /** A drawn signature: [strokes] are lines of points from the top left in any unit; [pages] empty for the last page. */
    data class Signature(
        val strokes: List<List<Pair<Double, Double>>>,
        val vertical: StampVertical = StampVertical.BOTTOM,
        val horizontal: StampHorizontal = StampHorizontal.RIGHT,
        val width: Double = 50 * 72 / 25.4,
        val margin: Double = 15 * 72 / 25.4,
        val color: Int = 0x000000,
        val pages: String = "",
    ) : Stamp() {
        override val suffix get() = "signed"
    }
}

class StampBadPages : RuntimeException("bad pages")

/**
 * Draws a [Stamp] with the rules of stamp.rs in the desktop app (spec/STAMPS.md): Helvetica in
 * WinAnsiEncoding, the page as it is shown (crop box and turn), and everything else of the file
 * as it was, written again by [PdfRewrite].
 */
object PdfStamp {
    /** The colours of a watermark, the same as in the desktop app. */
    val COLOURS = linkedMapOf("grey" to 0x808080, "red" to 0xD32F2F, "blue" to 0x1E5AA8, "green" to 0x2E7D32, "black" to 0x000000)

    private const val CAP_HEIGHT = 0.718
    private const val FIT = 0.9
    private val LETTER = doubleArrayOf(0.0, 0.0, 612.0, 792.0)

    /** Writes [doc] with [stamp] to [out]; the number of pages that got it. Nothing is written for none. */
    fun write(doc: PdfDoc, out: File, stamp: Stamp, checkCancelled: () -> Unit = {}): Int {
        if (doc.encrypted) throw PdfEncrypted()
        val pages = doc.pages()
        val texts = texts(stamp, pages.size)
        if (texts.all { it == null }) return 0
        val added = ArrayList<P>()
        fun add(value: P): P.Ref { added += value; return P.Ref(-added.size) }
        val font = if (stamp is Stamp.Numbers || stamp is Stamp.Watermark) add(P.Dict(linkedMapOf(
            "Type" to P.Name("Font"), "Subtype" to P.Name("Type1"),
            "BaseFont" to P.Name("Helvetica"), "Encoding" to P.Name("WinAnsiEncoding"),
        ))) else null
        val opacity = when (stamp) {
            is Stamp.Watermark -> stamp.opacity
            is Stamp.Picture -> stamp.opacity
            else -> null
        }
        val state = opacity?.let {
            val o = P.Num(num(it.coerceIn(0.0, 1.0)))
            add(P.Dict(linkedMapOf("Type" to P.Name("ExtGState"), "ca" to o, "CA" to o)))
        }
        val picture = (stamp as? Stamp.Picture)?.let { pictureObject(it, ::add) }
        // Whatever the page leaves changed (colour, position) must not move the stamp.
        val save = add(stream("q\n"))
        val edits = HashMap<Int, P>()
        for ((page, text) in pages.zip(texts)) {
            if (text == null) continue
            val raw = doc.obj(page.objId) as? P.Dict ?: continue
            val view = view(doc, page.dict)
            val (resources, names) = resources(doc, page.dict["Resources"], listOf("Font" to font, "ExtGState" to state, "XObject" to picture))
            val (fontName, stateName, pictureName) = names
            val body = when (stamp) {
                is Stamp.Numbers -> numbersBody(stamp, text, view, fontName!!)
                is Stamp.Watermark -> watermarkBody(stamp, view, fontName!!, stateName)
                is Stamp.Picture -> pictureBody(stamp, view, pictureName!!, stateName)
                is Stamp.Signature -> signatureBody(stamp, view)
            }
            val contents = listOf<P>(save) + contents(doc, raw["Contents"]) + add(stream(body))
            edits[page.objId] = P.Dict(raw.map + ("Contents" to P.Arr(contents)) + ("Resources" to resources))
        }
        PdfRewrite.write(doc, out, edits = edits, added = added, checkCancelled = checkCancelled)
        return edits.size
    }

    /** Page numbers such as "1-3,5" as indices, leaving out those past [count]. Null if the text is not like that. */
    fun chosenPages(text: String, count: Int): Set<Int>? {
        fun number(s: String) = s.trim().toIntOrNull()?.takeIf { it >= 1 }
        val pages = sortedSetOf<Int>()
        var any = false
        for (part in text.split(',').filter { it.isNotBlank() }) {
            val dash = part.indexOf('-')
            val a = number(if (dash < 0) part else part.substring(0, dash)) ?: return null
            val b = number(if (dash < 0) part else part.substring(dash + 1)) ?: return null
            any = true
            for (p in minOf(a, b) - 1 until minOf(maxOf(a, b), count)) pages += p
        }
        return if (any) pages else null
    }

    /** The text for each page, or null for a page that stays as it is. */
    fun texts(stamp: Stamp, count: Int): List<String?> = when (stamp) {
        is Stamp.Numbers -> {
            val skip = if (stamp.skipFirst) 1 else 0
            val total = (stamp.start + maxOf(count - skip, 0) - 1).toString()
            (0 until count).map { index ->
                if (index < skip) null
                else stamp.format.replace("{n}", (stamp.start + index - skip).toString()).replace("{total}", total)
            }
        }
        is Stamp.Watermark -> chosen(stamp.pages, count, all = true).let { c -> (0 until count).map { if (it in c) stamp.text else null } }
        is Stamp.Picture -> chosen(stamp.pages, count, all = true).let { c -> (0 until count).map { if (it in c) "" else null } }
        is Stamp.Signature -> chosen(stamp.pages, count, all = false).let { c -> (0 until count).map { if (it in c) "" else null } }
    }

    /** The pages in [pages]; empty means all of them, or the last one. */
    private fun chosen(pages: String, count: Int, all: Boolean): Set<Int> = when {
        pages.isNotBlank() -> chosenPages(pages, count) ?: throw StampBadPages()
        all -> (0 until count).toSet()
        else -> if (count > 0) setOf(count - 1) else emptySet()
    }

    /** A page as it is shown: its size, and the matrix from shown positions to those of the page. */
    class View(val width: Double, val height: Double, val matrix: DoubleArray)

    /** The shown page of a box from (x0, y0) to (x1, y1) that is turned [rotate] degrees clockwise. */
    fun layoutView(x0: Double, y0: Double, x1: Double, y1: Double, rotate: Double): View {
        val (w, h) = (x1 - x0) to (y1 - y0)
        return when (Math.floorMod((rotate / 90).roundToLong(), 4L)) {
            1L -> View(h, w, doubleArrayOf(0.0, 1.0, -1.0, 0.0, x1, y0))
            2L -> View(w, h, doubleArrayOf(-1.0, 0.0, 0.0, -1.0, x1, y1))
            3L -> View(h, w, doubleArrayOf(0.0, -1.0, 1.0, 0.0, x0, y1))
            else -> View(w, h, doubleArrayOf(1.0, 0.0, 0.0, 1.0, x0, y0))
        }
    }

    internal fun view(doc: PdfDoc, page: P.Dict): View {
        fun rect(key: String): DoubleArray? {
            val items = (doc.resolve(page[key]) as? P.Arr)?.items ?: return null
            val values = items.mapNotNull { doc.num(it) }
            return if (values.size == 4) values.toDoubleArray() else null
        }
        val (a, b, c, d) = (rect("CropBox") ?: rect("MediaBox") ?: LETTER).toList()
        return layoutView(minOf(a, c), minOf(b, d), maxOf(a, c), maxOf(b, d), doc.num(page["Rotate"]) ?: 0.0)
    }

    /** Where the first letter of a page number starts, in the shown page. */
    fun numberPosition(n: Stamp.Numbers, textWidth: Double, view: View): Pair<Double, Double> {
        val x = when (n.horizontal) {
            StampHorizontal.LEFT -> n.margin
            StampHorizontal.CENTRE -> (view.width - textWidth) / 2
            StampHorizontal.RIGHT -> view.width - n.margin - textWidth
        }
        val y = when (n.vertical) {
            StampVertical.BOTTOM -> n.margin
            StampVertical.TOP -> view.height - n.margin - n.size * CAP_HEIGHT
        }
        return x to y
    }

    /** The size of a watermark: as asked, or smaller so that it fits on the page. */
    fun watermarkSize(w: Stamp.Watermark, view: View): Double {
        val width = textWidth(w.text, 1.0)
        if (width <= 0) return w.size
        val angle = Math.toRadians(w.angle)
        val room = minOf(view.width / maxOf(abs(cos(angle)), 1e-9), view.height / maxOf(abs(sin(angle)), 1e-9))
        return minOf(w.size, room * FIT / width)
    }

    private fun numbersBody(n: Stamp.Numbers, text: String, view: View, font: String): String {
        val sized = n.copy(size = maxOf(n.size, 1.0))
        val (x, y) = numberPosition(sized, textWidth(text, sized.size), view)
        return "Q\nq ${matrix(view.matrix)} cm 0 g BT /$font ${num(sized.size)} Tf 1 0 0 1 ${num(x)} ${num(y)} Tm ${literal(text)} Tj ET Q\n"
    }

    private fun watermarkBody(w: Stamp.Watermark, view: View, font: String, state: String?): String {
        val size = maxOf(watermarkSize(w, view), 1.0)
        val angle = Math.toRadians(w.angle)
        val (s, c) = sin(angle) to cos(angle)
        val rgb = listOf(16, 8, 0).joinToString(" ") { num(((w.color shr it) and 0xFF) / 255.0) }
        val gs = state?.let { "/$it gs " } ?: ""
        val place = doubleArrayOf(c, s, -s, c, view.width / 2, view.height / 2)
        return "Q\nq ${matrix(view.matrix)} cm $gs$rgb rg BT /$font ${num(size)} Tf ${matrix(place)} Tm " +
            "${num(-textWidth(w.text, size) / 2)} ${num(-size * CAP_HEIGHT / 2)} Td ${literal(w.text)} Tj ET Q\n"
    }

    private fun stream(text: String) = P.Stream(P.Dict(emptyMap())) { text.toByteArray(Charsets.ISO_8859_1) }

    /** The content streams of a page. */
    private fun contents(doc: PdfDoc, value: P?): List<P> = when (value) {
        is P.Ref -> (doc.resolve(value) as? P.Arr)?.items ?: listOf(value)
        is P.Arr -> value.items
        else -> emptyList()
    }

    /** The resources of a page with those of the stamp (font, transparency, picture) added under names it does not use yet. */
    private fun resources(doc: PdfDoc, value: P?, added: List<Pair<String, P.Ref?>>): Pair<P.Dict, List<String?>> {
        val resources = LinkedHashMap(doc.dict(value)?.map ?: emptyMap())
        fun add(kind: String, ref: P.Ref): String {
            val group = LinkedHashMap(doc.dict(resources[kind])?.map ?: emptyMap())
            val name = generateSequence(0) { it + 1 }.map { if (it == 0) "FKStamp" else "FKStamp$it" }.first { it !in group }
            group[name] = ref
            resources[kind] = P.Dict(group)
            return name
        }
        val names = added.map { (kind, ref) -> ref?.let { add(kind, it) } }
        return P.Dict(resources) to names
    }

    /** The picture of a watermark as an image object, with its transparency as a soft mask. */
    private fun pictureObject(p: Stamp.Picture, add: (P) -> P.Ref): P.Ref {
        val rgb = ByteArray(p.pixels.size * 3)
        for ((i, c) in p.pixels.withIndex()) {
            rgb[i * 3] = (c shr 16).toByte(); rgb[i * 3 + 1] = (c shr 8).toByte(); rgb[i * 3 + 2] = c.toByte()
        }
        fun image(space: String, data: ByteArray, extra: Map<String, P> = emptyMap()) = P.Stream(P.Dict(linkedMapOf(
            "Type" to P.Name("XObject"), "Subtype" to P.Name("Image"), "Width" to P.Num(p.pixelWidth.toString()),
            "Height" to P.Num(p.pixelHeight.toString()), "ColorSpace" to P.Name(space), "BitsPerComponent" to P.Num("8"),
            "Filter" to P.Name("FlateDecode"),
        ) + extra), TextLayer.deflate(data))
        val extra = if (p.pixels.any { (it ushr 24) < 255 }) {
            val alpha = ByteArray(p.pixels.size) { (p.pixels[it] ushr 24).toByte() }
            mapOf("SMask" to add(image("DeviceGray", alpha)))
        } else emptyMap()
        return add(image("DeviceRGB", rgb, extra))
    }

    /** The size of a picture on a page: as asked, or smaller so that it fits when it is turned. */
    fun pictureSize(p: Stamp.Picture, view: View): Pair<Double, Double> {
        val w = p.width.coerceIn(0.0, 1.0) * view.width
        val h = w * maxOf(p.pixelHeight, 1) / maxOf(p.pixelWidth, 1)
        val angle = Math.toRadians(p.angle)
        val (s, c) = abs(sin(angle)) to abs(cos(angle))
        val bw = w * c + h * s
        val bh = w * s + h * c
        val fit = minOf(FIT * view.width / maxOf(bw, 1e-9), FIT * view.height / maxOf(bh, 1e-9), 1.0)
        return w * fit to h * fit
    }

    private fun pictureBody(p: Stamp.Picture, view: View, name: String, state: String?): String {
        val (w, h) = pictureSize(p, view)
        val angle = Math.toRadians(p.angle)
        val (s, c) = sin(angle) to cos(angle)
        val gs = state?.let { "/$it gs " } ?: ""
        val place = doubleArrayOf(c, s, -s, c, view.width / 2, view.height / 2)
        val size = doubleArrayOf(w, 0.0, 0.0, h, -w / 2, -h / 2)
        return "Q\nq ${matrix(view.matrix)} cm $gs${matrix(place)} cm ${matrix(size)} cm /$name Do Q\n"
    }

    /** The left, top, width and height of the points of a signature; null when it has no size. */
    fun signatureBounds(strokes: List<List<Pair<Double, Double>>>): DoubleArray? {
        val points = strokes.flatten().filter { it.first.isFinite() && it.second.isFinite() }
        if (points.isEmpty()) return null
        val x0 = points.minOf { it.first }; val x1 = points.maxOf { it.first }
        val y0 = points.minOf { it.second }; val y1 = points.maxOf { it.second }
        return if (x1 > x0 || y1 > y0) doubleArrayOf(x0, y0, x1 - x0, y1 - y0) else null
    }

    /** Where a signature starts (its bottom left) on the shown page, its scale and its height. */
    fun signaturePlace(s: Stamp.Signature, view: View): DoubleArray? {
        val (_, _, bw, bh) = signatureBounds(s.strokes)?.toList() ?: return null
        val scale = s.width / maxOf(bw, bh / 100, 1e-9)
        val w = bw * scale
        val h = bh * scale
        val x = when (s.horizontal) {
            StampHorizontal.LEFT -> s.margin
            StampHorizontal.CENTRE -> (view.width - w) / 2
            StampHorizontal.RIGHT -> view.width - s.margin - w
        }
        val y = when (s.vertical) {
            StampVertical.BOTTOM -> s.margin
            StampVertical.TOP -> view.height - s.margin - h
        }
        return doubleArrayOf(x, y, scale, h)
    }

    private fun signatureBody(s: Stamp.Signature, view: View): String {
        val (x, y, scale, h) = signaturePlace(s, view)?.toList() ?: return "Q\n"
        val bounds = signatureBounds(s.strokes)!!
        val rgb = listOf(16, 8, 0).joinToString(" ") { num(((s.color shr it) and 0xFF) / 255.0) }
        val sb = StringBuilder("Q\nq ${matrix(view.matrix)} cm $rgb RG ${num(maxOf(s.width / 80, 0.5))} w 1 J 1 j\n")
        for (stroke in s.strokes) {
            val points = stroke.filter { it.first.isFinite() && it.second.isFinite() }
                .map { "${num(x + (it.first - bounds[0]) * scale)} ${num(y + h - (it.second - bounds[1]) * scale)}" }
            if (points.isEmpty()) continue
            sb.append(points[0]).append(" m")
            // A dot is a line to where it starts; the round ends show it.
            for (p in if (points.size == 1) points else points.drop(1)) sb.append(' ').append(p).append(" l")
            sb.append('\n')
        }
        return sb.append("S Q\n").toString()
    }

    // --- Text -------------------------------------------------------------------------

    /** Widths of Helvetica for the characters from space to tilde, in thousandths of the size. */
    private val WIDTHS = intArrayOf(
        278, 278, 355, 556, 556, 889, 667, 191, 333, 333, 389, 584, 278, 333, 278, 278,
        556, 556, 556, 556, 556, 556, 556, 556, 556, 556, 278, 278, 584, 584, 584, 556,
        1015, 667, 667, 722, 722, 667, 611, 778, 722, 278, 500, 667, 556, 833, 722, 778,
        667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 278, 278, 278, 469, 556,
        333, 556, 556, 500, 556, 556, 278, 556, 556, 222, 222, 500, 222, 833, 556, 556,
        556, 556, 333, 500, 278, 556, 500, 722, 500, 500, 500, 334, 260, 334, 584,
    )
    private const val OTHER_WIDTH = 556

    /** The characters of WinAnsiEncoding from 128 to 159 that are not the same as in Unicode. */
    private val WIN_ANSI = "€\u0080‚\u0082ƒ\u0083„\u0084…\u0085†\u0086‡\u0087ˆ\u0088‰\u0089Š\u008A‹\u008BŒ\u008CŽ\u008E" +
        "‘\u0091’\u0092“\u0093”\u0094•\u0095–\u0096—\u0097˜\u0098™\u0099š\u009A›\u009Bœ\u009Cž\u009EŸ\u009F"
    private val winAnsiBytes: Map<Int, Int> = WIN_ANSI.chunked(2).associate { it[0].code to it[1].code }

    /** The text in the encoding of the font; a character it does not have becomes "?". */
    fun winAnsi(text: String): ByteArray {
        val out = ArrayList<Byte>()
        var i = 0
        while (i < text.length) {
            val code = text.codePointAt(i)
            i += Character.charCount(code)
            out += when (code) {
                in 0x20..0x7E, in 0xA0..0xFF -> code
                else -> winAnsiBytes[code] ?: '?'.code
            }.toByte()
        }
        return out.toByteArray()
    }

    /** How wide a character of WinAnsiEncoding is in Helvetica, in thousandths of the size. */
    fun helveticaWidth(c: Int): Int = if (c in 0x20..0x7E) WIDTHS[c - 0x20] else OTHER_WIDTH

    /** The characters of WinAnsiEncoding from 128 to 159, by their codes. */
    val winAnsiChars: Map<Int, Char> by lazy { winAnsiBytes.entries.associate { (char, code) -> code to char.toChar() } }

    fun textWidth(text: String, size: Double): Double {
        val units = winAnsi(text).sumOf { b -> helveticaWidth(b.toInt() and 0xFF) }
        return units * size / 1000
    }

    /** A PDF string of the text. */
    fun literal(text: String): String {
        val sb = StringBuilder("(")
        for (b in winAnsi(text)) {
            val c = b.toInt() and 0xFF
            when {
                c == '('.code || c == ')'.code || c == '\\'.code -> sb.append('\\').append(c.toChar())
                c in 0x20..0x7E -> sb.append(c.toChar())
                else -> sb.append('\\').append(Integer.toOctalString(c).padStart(3, '0'))
            }
        }
        return sb.append(')').toString()
    }

    /** A number for a content stream: at most three decimals and no exponent. */
    fun num(value: Double): String {
        val text = String.format(Locale.ROOT, "%.3f", value).trimEnd('0').trimEnd('.')
        return if (text == "-0") "0" else text
    }

    private fun matrix(values: DoubleArray) = values.joinToString(" ") { num(it) }
}
