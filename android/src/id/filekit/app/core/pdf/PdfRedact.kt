package id.filekit.app.core.pdf

import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Redaction that removes what is under the areas, not only covers it (#40): the letters of the
 * text, the pixels of pictures and the lines and shapes. Black boxes are drawn where the areas
 * were. The same rules as redact.rs in the desktop app (spec/REDACT.md).
 */

/** A box as parts (0 to 1) of the shown page from its top left corner; [page] from 1, 0 for every page. */
data class RedactBox(val page: Int, val x: Double, val y: Double, val width: Double, val height: Double)

data class Redaction(val boxes: List<RedactBox> = emptyList(), val words: List<String> = emptyList()) {
    /** The words that can be looked for: trimmed, with single spaces, and in small letters. */
    fun terms(): List<String> = words.map { normalize(it) }.filter { it.isNotEmpty() }.distinct().sorted()

    companion object {
        fun normalize(text: String) = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").lowercase()
    }
}

/** A JPEG as pixels: [components] is 1 or 3, eight bits each. */
class Raster(val width: Int, val height: Int, val components: Int, val data: ByteArray)

/** A rectangle in the space of the page. */
data class Rect(val x0: Double, val y0: Double, val x1: Double, val y1: Double) {
    fun overlaps(o: Rect) = x0 < o.x1 && o.x0 < x1 && y0 < o.y1 && o.y0 < y1
    fun inside(o: Rect) = x0 >= o.x0 && x1 <= o.x1 && y0 >= o.y0 && y1 <= o.y1
    fun holds(x: Double, y: Double) = x >= x0 && x <= x1 && y >= y0 && y <= y1
    fun grown(by: Double) = Rect(x0 - by, y0 - by, x1 + by, y1 + by)
    fun union(o: Rect) = Rect(minOf(x0, o.x0), minOf(y0, o.y0), maxOf(x1, o.x1), maxOf(y1, o.y1))

    /** Whether [area] covers enough of this letter box to take the letter away. */
    fun coveredBy(area: Rect): Boolean {
        val w = maxOf(minOf(x1, area.x1) - maxOf(x0, area.x0), 0.0)
        val h = maxOf(minOf(y1, area.y1) - maxOf(y0, area.y0), 0.0)
        return w > 0 && h > 0 && w >= maxOf(x1 - x0, 1e-9) * COVER && h >= maxOf(y1 - y0, 1e-9) * COVER
    }

    companion object {
        /** A letter goes when an area covers at least this part of its width and of its height. */
        const val COVER = 0.25

        fun of(points: List<Pair<Double, Double>>): Rect {
            var r = Rect(Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE)
            for ((x, y) in points) r = Rect(minOf(r.x0, x), minOf(r.y0, y), maxOf(r.x1, x), maxOf(r.y1, y))
            return r
        }
    }
}

/** A letter on the page, and where it starts and the next would start, on the base line. */
class Glyph(val text: String, val rect: Rect, val start: Pair<Double, Double>, val end: Pair<Double, Double>, val size: Double)

object PdfRedact {
    private const val MAX_PIXELS = 60_000_000L
    private const val MAX_DEPTH = 12
    private val IDENTITY = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

    /**
     * Writes [doc] redacted to [out]; the number of areas blacked out. Nothing is written for none.
     * [jpeg] turns a JPEG into pixels; without it, JPEG pictures under an area are taken away whole.
     */
    fun write(
        doc: PdfDoc,
        out: File,
        redaction: Redaction,
        jpeg: ((ByteArray) -> Raster?)? = null,
        checkCancelled: () -> Unit = {},
    ): Int {
        if (doc.encrypted) throw PdfEncrypted()
        val terms = redaction.terms()
        val added = ArrayList<P>()
        val edits = HashMap<Int, P>()
        val gone = HashSet<Int>()
        var total = 0
        for ((index, page) in doc.pages().withIndex()) {
            checkCancelled()
            val raw = doc.obj(page.objId) as? P.Dict ?: continue
            val areas = ArrayList(boxAreas(redaction.boxes, index, PdfStamp.view(doc, page.dict)))
            if (terms.isNotEmpty()) areas += find(readGlyphs(doc, page), terms)
            if (areas.isEmpty()) continue
            val content = TextLayer.contents(doc, page.dict)
            val walker = Walker(doc, areas, true, added, jpeg)
            val (body, resources) = walker.walk(content, doc.dict(page.dict["Resources"]) ?: P.Dict(emptyMap()), IDENTITY, 0)
            val all = ByteArrayOutputStream()
            all.write("q\n".toByteArray())
            all.write(body)
            all.write("\nQ\nq 0 g\n".toByteArray())
            for (a in areas) all.write("${num(a.x0)} ${num(a.y0)} ${num(a.x1 - a.x0)} ${num(a.y1 - a.y0)} re\n".toByteArray())
            all.write("f\nQ\n".toByteArray())
            added += P.Stream(P.Dict(mapOf("Filter" to P.Name("FlateDecode"))), TextLayer.deflate(all.toByteArray()))
            val map = LinkedHashMap(raw.map)
            map["Contents"] = P.Ref(-added.size)
            map["Resources"] = resources
            map.remove("Thumb")
            val annots = (doc.resolve(raw["Annots"]) as? P.Arr)?.items
            if (annots != null) {
                val kept = annots.filter { item ->
                    val rect = (doc.resolve(doc.dict(item)?.get("Rect")) as? P.Arr)?.items?.mapNotNull { doc.num(it) }
                    val hit = rect != null && rect.size == 4 &&
                        areas.any { Rect.of(listOf(rect[0] to rect[1], rect[2] to rect[3])).grown(0.01).overlaps(it) }
                    if (hit && item is P.Ref) gone += item.id
                    !hit
                }
                if (kept.size < annots.size) map["Annots"] = P.Arr(kept)
            }
            edits[page.objId] = P.Dict(map)
            total += areas.size
        }
        if (total == 0) return 0
        if (gone.isNotEmpty()) removeFields(doc, gone, edits)
        PdfRewrite.write(doc, out, edits = edits, added = added, checkCancelled = checkCancelled)
        return total
    }

    /** Takes form fields whose widget went away out of the form. */
    private fun removeFields(doc: PdfDoc, gone: Set<Int>, edits: MutableMap<Int, P>) {
        val rootRef = doc.rootRef ?: return
        val root = doc.dict(rootRef) ?: return
        fun cleaned(form: P.Dict): P.Dict {
            val fields = (doc.resolve(form["Fields"]) as? P.Arr)?.items ?: return form
            return P.Dict(form.map + ("Fields" to P.Arr(fields.filter { !(it is P.Ref && it.id in gone) })))
        }
        when (val form = root["AcroForm"]) {
            is P.Ref -> doc.dict(form)?.let { edits[form.id] = cleaned(it) }
            is P.Dict -> edits[rootRef.id] = P.Dict(root.map + ("AcroForm" to cleaned(form)))
            else -> {}
        }
    }

    /** The boxes of page [index] (from 0) in the space of the page. */
    fun boxAreas(boxes: List<RedactBox>, index: Int, view: PdfStamp.View): List<Rect> = boxes
        .filter { it.page == 0 || it.page == index + 1 }
        .mapNotNull { b ->
            val x0 = b.x.coerceIn(0.0, 1.0)
            val y0 = b.y.coerceIn(0.0, 1.0)
            val x1 = (b.x + b.width).coerceIn(0.0, 1.0)
            val y1 = (b.y + b.height).coerceIn(0.0, 1.0)
            if (x1 <= x0 || y1 <= y0) null
            else rectThrough(view.matrix, Rect(x0 * view.width, (1 - y1) * view.height, x1 * view.width, (1 - y0) * view.height))
        }

    /** The letters a page shows, in the order it draws them. */
    fun readGlyphs(doc: PdfDoc, page: PdfDoc.Page): List<Glyph> {
        val walker = Walker(doc, emptyList(), false, ArrayList(), null)
        walker.walk(TextLayer.contents(doc, page.dict), doc.dict(page.dict["Resources"]) ?: P.Dict(emptyMap()), IDENTITY, 0)
        return walker.glyphs
    }

    // --- Finding words ----------------------------------------------------------------

    /** Whether there is a space or a new line between two letters that follow each other. */
    fun gap(a: Glyph, b: Glyph): Boolean {
        val dx = a.end.first - a.start.first
        val dy = a.end.second - a.start.second
        val length = sqrt(dx * dx + dy * dy)
        val (ux, uy) = if (length > 1e-9) (dx / length) to (dy / length) else 1.0 to 0.0
        val along = (b.start.first - a.end.first) * ux + (b.start.second - a.end.second) * uy
        val across = (b.start.first - a.start.first) * -uy + (b.start.second - a.start.second) * ux
        val size = maxOf(a.size, b.size, 1e-9)
        return Math.abs(across) > size * 0.5 || along > size * 0.25 || along < -size
    }

    /** The text of the page in small letters, each character with the letter it came from. */
    fun pageText(glyphs: List<Glyph>): Pair<String, List<Int?>> {
        val sb = StringBuilder()
        val owner = ArrayList<Int?>()
        for ((i, g) in glyphs.withIndex()) {
            if (i > 0 && gap(glyphs[i - 1], g)) { sb.append(' '); owner += null }
            for (c in g.text) {
                for (l in c.lowercase()) {
                    sb.append(if (l.isWhitespace()) ' ' else l)
                    owner += i
                }
            }
        }
        return sb.toString() to owner
    }

    /** Where the terms are found: one area for each letter, or for a row of letters on a level line. */
    fun find(glyphs: List<Glyph>, terms: List<String>): List<Rect> {
        val (chars, owner) = pageText(glyphs)
        val text = StringBuilder()
        val from = ArrayList<Int?>()
        for ((k, c) in chars.withIndex()) {
            if (c == ' ' && text.isNotEmpty() && text.last() == ' ') continue
            text.append(c)
            from += owner[k]
        }
        val hit = BooleanArray(glyphs.size)
        for (term in terms) {
            var i = 0
            while (i + term.length <= text.length) {
                if (text.regionMatches(i, term, 0, term.length)) {
                    for (o in from.subList(i, i + term.length)) if (o != null) hit[o] = true
                    i += term.length
                } else i++
            }
        }
        val areas = ArrayList<Rect>()
        var last: Int? = null
        for ((i, g) in glyphs.withIndex()) {
            if (!hit[i]) { last = null; continue }
            val level = Math.abs(g.end.second - g.start.second) < 1e-6
            val p = last
            if (p != null && p + 1 == i && level && areas.isNotEmpty() && !gap(glyphs[p], g)) areas[areas.lastIndex] = areas.last().union(g.rect)
            else areas += g.rect
            last = if (level) i else null
        }
        return areas
    }

    // --- Matrices and numbers -----------------------------------------------------------

    /** [m] then [n]: a point goes through [m] first. */
    fun mul(m: DoubleArray, n: DoubleArray) = doubleArrayOf(
        m[0] * n[0] + m[1] * n[2], m[0] * n[1] + m[1] * n[3],
        m[2] * n[0] + m[3] * n[2], m[2] * n[1] + m[3] * n[3],
        m[4] * n[0] + m[5] * n[2] + n[4], m[4] * n[1] + m[5] * n[3] + n[5],
    )

    fun apply(m: DoubleArray, x: Double, y: Double) = (m[0] * x + m[2] * y + m[4]) to (m[1] * x + m[3] * y + m[5])

    fun invert(m: DoubleArray): DoubleArray? {
        val det = m[0] * m[3] - m[1] * m[2]
        if (Math.abs(det) < 1e-12) return null
        val a = m[3] / det; val b = -m[1] / det; val c = -m[2] / det; val d = m[0] / det
        return doubleArrayOf(a, b, c, d, -(m[4] * a + m[5] * c), -(m[4] * b + m[5] * d))
    }

    fun rectThrough(m: DoubleArray, r: Rect) =
        Rect.of(listOf(apply(m, r.x0, r.y0), apply(m, r.x1, r.y0), apply(m, r.x1, r.y1), apply(m, r.x0, r.y1)))

    private fun num(v: Double) = PdfStamp.num(v)

    // --- Fonts ------------------------------------------------------------------------

    /** What the walker needs of a font: how wide each letter is and what it says. */
    class Font(
        val twoBytes: Boolean,
        val widths: Map<Int, Double>,
        val missing: Double,
        /** For a standard font without widths: true for Courier. */
        val standardFixed: Boolean?,
        val ascent: Double,
        val descent: Double,
        val unicode: Map<Int, String>,
        val differences: Map<Int, String>,
    ) {
        fun width(code: Int): Double = widths[code] ?: when (standardFixed) {
            true -> 0.6
            false -> PdfStamp.helveticaWidth(code and 0xFF) / 1000.0
            null -> missing
        }

        fun text(code: Int): String {
            unicode[code]?.let { return it }
            if (twoBytes) return ""
            differences[code]?.let { return it }
            return winAnsiChar(code)?.toString() ?: ""
        }
    }

    private fun winAnsiChar(b: Int): Char? = when (b) {
        in 0x20..0x7E, in 0xA0..0xFF -> b.toChar()
        else -> PdfStamp.winAnsiChars[b]
    }

    fun readFont(doc: PdfDoc, dict: P.Dict): Font {
        fun nums(v: P?) = (doc.resolve(v) as? P.Arr)?.items?.map { doc.resolve(it) }.orEmpty()
        val subtype = doc.name(dict["Subtype"]) ?: ""
        val twoBytes = subtype == "Type0"
        val widths = HashMap<Int, Double>()
        var missing = 0.0
        var standardFixed: Boolean? = null
        var ascent = 0.8
        var descent = -0.2
        val unicode = (doc.resolve(dict["ToUnicode"]) as? P.Stream)
            ?.let { runCatching { toUnicode(doc.decodeStream(it)) }.getOrNull() }.orEmpty()
        val differences = HashMap<Int, String>()
        var descriptor = doc.dict(dict["FontDescriptor"])
        if (twoBytes) {
            val cid = (doc.resolve(dict["DescendantFonts"]) as? P.Arr)?.items?.firstOrNull()?.let { doc.dict(it) }
            if (cid != null) {
                missing = (doc.num(cid["DW"]) ?: 1000.0) / 1000.0
                val w = nums(cid["W"])
                var i = 0
                while (i < w.size) {
                    val first = (w[i] as? P.Num)?.value?.toInt() ?: break
                    val next = w.getOrNull(i + 1)
                    if (next is P.Arr) {
                        next.items.forEachIndexed { k, v -> doc.num(v)?.let { widths[first + k] = it / 1000.0 } }
                        i += 2
                    } else {
                        val last = (next as? P.Num)?.value?.toInt() ?: break
                        val width = (w.getOrNull(i + 2) as? P.Num)?.value ?: break
                        for (code in first..minOf(last, first + 65535)) widths[code] = width / 1000.0
                        i += 3
                    }
                }
                descriptor = doc.dict(cid["FontDescriptor"])
            }
        } else {
            val matrix = nums(dict["FontMatrix"]).map { (it as? P.Num)?.value }
            val scale = if (subtype == "Type3") matrix.firstOrNull() ?: 0.001 else 0.001
            val first = doc.num(dict["FirstChar"])?.toInt() ?: 0
            val list = doc.resolve(dict["Widths"]) as? P.Arr
            if (list != null) list.items.forEachIndexed { k, v -> doc.num(v)?.let { widths[first + k] = it * scale } }
            else standardFixed = "Courier" in (doc.name(dict["BaseFont"]) ?: "")
            val encoding = doc.dict(dict["Encoding"])
            var code = 0
            for (item in nums(encoding?.get("Differences"))) {
                when (item) {
                    is P.Num -> code = item.value.toInt()
                    is P.Name -> { glyphText(item.v)?.let { differences[code] = it }; code++ }
                    else -> {}
                }
            }
            if (subtype == "Type3") {
                val box = nums(dict["FontBBox"]).map { (it as? P.Num)?.value }
                val d = matrix.getOrNull(3)
                val y0 = box.getOrNull(1)
                val y1 = box.getOrNull(3)
                if (d != null && y0 != null && y1 != null && y1 > y0 && d != 0.0) {
                    ascent = maxOf(y1 * d, y0 * d)
                    descent = minOf(y1 * d, y0 * d)
                }
                descriptor = null
            }
        }
        if (descriptor != null) {
            if (!twoBytes) doc.num(descriptor["MissingWidth"])?.let { missing = it / 1000.0 }
            doc.num(descriptor["Ascent"])?.div(1000.0)?.takeIf { it > 0 && it < 2 }?.let { ascent = it }
            doc.num(descriptor["Descent"])?.div(1000.0)?.takeIf { it < 0 && it > -2 }?.let { descent = it }
        }
        return Font(twoBytes, widths, missing, standardFixed, ascent, descent, unicode, differences)
    }

    private val GLYPH_NAMES = mapOf(
        "space" to " ", "zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5",
        "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "period" to ".", "comma" to ",", "colon" to ":",
        "semicolon" to ";", "hyphen" to "-", "minus" to "-", "exclam" to "!", "question" to "?", "quotesingle" to "'",
        "quotedbl" to "\"", "parenleft" to "(", "parenright" to ")", "bracketleft" to "[", "bracketright" to "]",
        "braceleft" to "{", "braceright" to "}", "slash" to "/", "backslash" to "\\", "at" to "@", "numbersign" to "#",
        "dollar" to "$", "percent" to "%", "ampersand" to "&", "asterisk" to "*", "plus" to "+", "equal" to "=",
        "less" to "<", "greater" to ">", "underscore" to "_", "bar" to "|", "quoteleft" to "‘", "quoteright" to "’",
        "quotedblleft" to "“", "quotedblright" to "”", "endash" to "–", "emdash" to "—", "fi" to "fi", "fl" to "fl",
        "ff" to "ff", "ffi" to "ffi", "ffl" to "ffl",
    )

    /** What a glyph name stands for: uniXXXX, uXXXX, a letter, a digit or a common sign. */
    fun glyphText(full: String): String? {
        val name = full.substringBefore('.')
        if (name.startsWith("uni") && name.length > 3 && (name.length - 3) % 4 == 0) {
            val units = (3 until name.length step 4).map { name.substring(it, it + 4).toIntOrNull(16) ?: return null }
            return String(units.map { it.toChar() }.toCharArray())
        }
        if (name.startsWith("u") && name.length in 5..7) {
            name.substring(1).toIntOrNull(16)?.takeIf { Character.isValidCodePoint(it) }?.let { return String(Character.toChars(it)) }
        }
        if (name.length == 1 && name[0] in 'a'..'z' || name.length == 1 && name[0] in 'A'..'Z') return name
        return GLYPH_NAMES[name]
    }

    /** The codes and texts of a ToUnicode CMap: bfchar and bfrange. */
    fun toUnicode(data: ByteArray): Map<Int, String> {
        val tokens = ArrayList<Any>() // ByteArray, "[", "]" or a word
        var i = 0
        fun ws(b: Int) = b == ' '.code || b in 9..13 || b == 0
        while (i < data.size) {
            val b = data[i].toInt() and 0xFF
            when {
                b == '<'.code -> {
                    var end = i + 1
                    while (end < data.size && data[end] != '>'.code.toByte()) end++
                    val digits = (i + 1 until minOf(end, data.size)).map { data[it].toInt().toChar() }.filter { Character.digit(it, 16) >= 0 }
                    tokens += digits.chunked(2).map { pair ->
                        val v = Character.digit(pair[0], 16)
                        (if (pair.size == 1) v shl 4 else v shl 4 or Character.digit(pair[1], 16)).toByte()
                    }.toByteArray()
                    i = end + 1
                }
                b == '['.code -> { tokens += "["; i++ }
                b == ']'.code -> { tokens += "]"; i++ }
                b == '%'.code -> while (i < data.size && data[i] != '\n'.code.toByte() && data[i] != '\r'.code.toByte()) i++
                ws(b) -> i++
                else -> {
                    val start = i
                    while (i < data.size && !ws(data[i].toInt() and 0xFF) && data[i].toInt().toChar() !in "<[]%") i++
                    tokens += String(data, start, i - start, Charsets.ISO_8859_1)
                }
            }
        }
        fun code(b: ByteArray) = b.fold(0) { v, x -> v shl 8 or (x.toInt() and 0xFF) }
        fun units(b: ByteArray) = (b.indices step 2).map { k ->
            if (k + 1 < b.size) ((b[k].toInt() and 0xFF) shl 8 or (b[k + 1].toInt() and 0xFF)) else (b[k].toInt() and 0xFF)
        }
        fun text(u: List<Int>) = String(u.map { it.toChar() }.toCharArray())
        val map = HashMap<Int, String>()
        var k = 0
        var mode = ""
        while (k < tokens.size) {
            val t = tokens[k]
            when {
                t == "beginbfchar" || t == "beginbfrange" -> { mode = if (t == "beginbfchar") "char" else "range"; k++ }
                t is String && t.startsWith("end") -> { mode = ""; k++ }
                t is ByteArray && mode == "char" -> {
                    (tokens.getOrNull(k + 1) as? ByteArray)?.let { map[code(t)] = text(units(it)) }
                    k += 2
                }
                t is ByteArray && mode == "range" -> {
                    val hiBytes = tokens.getOrNull(k + 1) as? ByteArray ?: break
                    val lo = code(t)
                    val hi = minOf(code(hiBytes), lo + 65535)
                    when (val dst = tokens.getOrNull(k + 2)) {
                        is ByteArray -> {
                            val u = units(dst).toMutableList()
                            for (c in lo..hi) {
                                map[c] = text(u)
                                if (u.isNotEmpty()) u[u.lastIndex] = (u.last() + 1) and 0xFFFF
                            }
                            k += 3
                        }
                        "[" -> {
                            var j = k + 3
                            var c = lo
                            while (true) {
                                val d = tokens.getOrNull(j) as? ByteArray ?: break
                                if (c <= hi) map[c] = text(units(d))
                                c++
                                j++
                            }
                            k = j + 1
                        }
                        else -> k += 2
                    }
                }
                else -> k++
            }
        }
        return map
    }

    // --- Content streams ----------------------------------------------------------------

    /** An operator with its operands; [image] holds an inline picture's dictionary and data for BI. */
    class Op(val operator: String, val operands: List<P>, val image: Pair<P.Dict, ByteArray>? = null)

    /** Splits a content stream into operators. */
    fun parse(data: ByteArray): List<Op> {
        val s = String(data, Charsets.ISO_8859_1)
        val lx = Lexer(s, 0)
        val ops = ArrayList<Op>()
        var operands = ArrayList<P>()
        fun regular(c: Char) = !(c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000c' || c == '\u0000' ||
            c in "()<>[]{}/%")
        while (true) {
            lx.skipWs()
            if (lx.pos >= s.length) break
            val c = s[lx.pos]
            if (c in "/([<" || c.isDigit() || c == '+' || c == '-' || c == '.') {
                operands += lx.parseValue()
                continue
            }
            if (!regular(c)) { lx.pos++; continue } // a stray delimiter
            val start = lx.pos
            while (lx.pos < s.length && regular(s[lx.pos])) lx.pos++
            when (val word = s.substring(start, lx.pos)) {
                "true" -> operands += P.Bool(true)
                "false" -> operands += P.Bool(false)
                "null" -> operands += P.Null
                "BI" -> {
                    val dict = LinkedHashMap<String, P>()
                    while (true) {
                        lx.skipWs()
                        if (lx.pos >= s.length) throw PdfUnreadable("unclosed inline image")
                        if (s.startsWith("ID", lx.pos) && (lx.pos + 2 >= s.length || !regular(s[lx.pos + 2]))) { lx.pos += 2; break }
                        val key = lx.parseValue() as? P.Name ?: throw PdfUnreadable("bad inline image")
                        dict[key.v] = lx.parseValue()
                    }
                    if (lx.pos < s.length) lx.pos++ // one white space after ID
                    val begin = lx.pos
                    val end = inlineEnd(s, begin, P.Dict(dict))
                    ops += Op("BI", emptyList(), P.Dict(dict) to data.copyOfRange(begin, end))
                    lx.pos = end
                    lx.skipWs()
                    if (s.startsWith("EI", lx.pos)) lx.pos += 2
                    operands = ArrayList()
                }
                else -> { ops += Op(word, operands); operands = ArrayList() }
            }
        }
        return ops
    }

    /** Where the data of an inline picture ends: from its size if it is not packed, else at "EI". */
    private fun inlineEnd(s: String, begin: Int, dict: P.Dict): Int {
        fun get(long: String, short: String) = dict[long] ?: dict[short]
        val packed = get("Filter", "F") != null
        if (!packed) {
            val w = (get("Width", "W") as? P.Num)?.int
            val h = (get("Height", "H") as? P.Num)?.int
            val mask = (get("ImageMask", "IM") as? P.Bool)?.v == true
            val bits = if (mask) 1 else (get("BitsPerComponent", "BPC") as? P.Num)?.int ?: 8
            val comps = if (mask) 1 else when (val cs = get("ColorSpace", "CS")) {
                is P.Name -> when (cs.v) { "RGB", "DeviceRGB" -> 3; "CMYK", "DeviceCMYK" -> 4; else -> 1 }
                else -> 1
            }
            if (w != null && h != null && w > 0 && h > 0) {
                val end = begin + (w.toLong() * comps * bits + 7).div(8).toInt() * h
                if (end <= s.length) return end
            }
        }
        var at = begin
        while (true) {
            at = s.indexOf("EI", at)
            if (at < 0) return s.length
            val before = at == begin || s[at - 1].isWhitespace()
            val after = at + 2 >= s.length || s[at + 2].isWhitespace()
            if (before && after) return if (at > begin && s[at - 1].isWhitespace()) at - 1 else at
            at += 2
        }
    }

    /** Operators back to a content stream. */
    fun encode(ops: List<Op>): ByteArray {
        val out = ByteArrayOutputStream()
        for (op in ops) {
            val image = op.image
            if (image != null) {
                out.write("BI".toByteArray())
                for ((k, v) in image.first.map) {
                    out.write(" ".toByteArray())
                    PdfSerializer.writeValue(P.Name(k), out)
                    out.write(" ".toByteArray())
                    PdfSerializer.writeValue(v, out)
                }
                out.write(" ID ".toByteArray())
                out.write(image.second)
                out.write("\nEI\n".toByteArray())
                continue
            }
            for (v in op.operands) {
                PdfSerializer.writeValue(v, out)
                out.write(' '.code)
            }
            out.write(op.operator.toByteArray(Charsets.ISO_8859_1))
            out.write('\n'.code)
        }
        return out.toByteArray()
    }

    // --- Walking the drawing ------------------------------------------------------------

    private class State(
        var ctm: DoubleArray,
        var font: Font? = null,
        var size: Double = 0.0,
        var charSpacing: Double = 0.0,
        var wordSpacing: Double = 0.0,
        var scale: Double = 1.0,
        var leading: Double = 0.0,
        var rise: Double = 0.0,
        var lineWidth: Double = 1.0,
    ) {
        fun copy() = State(ctm, font, size, charSpacing, wordSpacing, scale, leading, rise, lineWidth)
    }

    /** A part of a path from one move to the next, with its points in the space of the page. */
    private class Subpath(val ops: MutableList<Op>, val points: MutableList<Pair<Double, Double>>)

    private sealed class Edited {
        object Same : Edited()
        object Removed : Edited()
        class Changed(val value: P.Stream) : Edited()
    }

    /** Reads letters ([redact] false) or takes away what is under the areas ([redact] true). */
    private class Walker(
        val doc: PdfDoc,
        val areas: List<Rect>,
        val redact: Boolean,
        val added: MutableList<P>,
        val jpeg: ((ByteArray) -> Raster?)?,
    ) {
        val glyphs = ArrayList<Glyph>()
        val fonts = HashMap<Int, Font>()

        fun add(value: P): P.Ref { added += value; return P.Ref(-added.size) }
        fun hits(r: Rect) = areas.any { r.overlaps(it) }
        fun subDict(resources: P.Dict, kind: String) = doc.dict(resources[kind]) ?: P.Dict(emptyMap())

        fun font(resources: P.Dict, name: String): Font? {
            val entry = subDict(resources, "Font")[name] ?: return null
            if (entry is P.Ref) fonts[entry.id]?.let { return it }
            val font = readFont(doc, doc.dict(entry) ?: return null)
            if (entry is P.Ref) fonts[entry.id] = font
            return font
        }

        fun walk(content: ByteArray, startResources: P.Dict, ctm: DoubleArray, depth: Int): Pair<ByteArray, P.Dict> {
            val ops = parse(content)
            var resources = startResources
            val out = ArrayList<Op>(ops.size)
            val stack = ArrayList<State>()
            var gs = State(ctm)
            var tm = IDENTITY
            var tlm = IDENTITY
            var path = ArrayList<Subpath>()
            var clip = false
            var start = 0.0 to 0.0
            var names = 0
            val replaced = ArrayList<String>()
            val used = ArrayList<String>()
            fun translate(x: Double, y: Double, m: DoubleArray) = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, x, y), m)
            for (op in ops) {
                val o = op.operands
                val n = o.map { (it as? P.Num)?.value ?: 0.0 }
                when (op.operator) {
                    "q" -> stack += gs.copy()
                    "Q" -> gs = if (stack.isEmpty()) State(ctm) else stack.removeAt(stack.lastIndex)
                    "cm" -> if (n.size == 6) gs.ctm = mul(n.toDoubleArray(), gs.ctm)
                    "w" -> if (n.isNotEmpty()) gs.lineWidth = n[0]
                    "BT" -> { tm = IDENTITY; tlm = IDENTITY }
                    "Tf" -> if (o.size == 2) {
                        gs.font = (o[0] as? P.Name)?.let { font(resources, it.v) }
                        gs.size = n[1]
                    }
                    "Tc" -> if (n.isNotEmpty()) gs.charSpacing = n[0]
                    "Tw" -> if (n.isNotEmpty()) gs.wordSpacing = n[0]
                    "Tz" -> if (n.isNotEmpty()) gs.scale = n[0] / 100
                    "TL" -> if (n.isNotEmpty()) gs.leading = n[0]
                    "Ts" -> if (n.isNotEmpty()) gs.rise = n[0]
                    "Td" -> if (n.size == 2) { tlm = translate(n[0], n[1], tlm); tm = tlm }
                    "TD" -> if (n.size == 2) { gs.leading = -n[1]; tlm = translate(n[0], n[1], tlm); tm = tlm }
                    "Tm" -> if (n.size == 6) { tlm = n.toDoubleArray(); tm = tlm }
                    "T*" -> { tlm = translate(0.0, -gs.leading, tlm); tm = tlm }
                    "Tj", "'", "\"", "TJ" -> {
                        val prefix = ArrayList<Op>()
                        if (op.operator == "'" || op.operator == "\"") {
                            if (op.operator == "\"" && n.size >= 2) {
                                gs.wordSpacing = n[0]
                                gs.charSpacing = n[1]
                                prefix += Op("Tw", listOf(o[0]))
                                prefix += Op("Tc", listOf(o[1]))
                            }
                            tlm = translate(0.0, -gs.leading, tlm)
                            tm = tlm
                            prefix += Op("T*", emptyList())
                        }
                        val items = if (op.operator == "TJ") (o.firstOrNull() as? P.Arr)?.items.orEmpty() else listOfNotNull(o.lastOrNull())
                        val (array, moved) = show(gs, tm, items)
                        tm = moved
                        if (array != null && redact) {
                            out += prefix
                            out += Op("TJ", listOf(P.Arr(array)))
                        } else out += op
                        continue
                    }
                    "m" -> if (n.size == 2) {
                        start = apply(gs.ctm, n[0], n[1])
                        path.add(Subpath(mutableListOf(op), mutableListOf(start)))
                        continue
                    }
                    "re" -> if (n.size == 4) {
                        val corners = listOf(n[0] to n[1], n[0] + n[2] to n[1], n[0] + n[2] to n[1] + n[3], n[0] to n[1] + n[3])
                        start = apply(gs.ctm, n[0], n[1])
                        path.add(Subpath(mutableListOf(op), corners.map { apply(gs.ctm, it.first, it.second) }.toMutableList()))
                        continue
                    }
                    "l", "c", "v", "y", "h" -> {
                        val points = n.chunked(2).filter { it.size == 2 }.map { apply(gs.ctm, it[0], it[1]) }
                        val last = path.lastOrNull()?.ops?.lastOrNull()?.operator
                        if (path.isEmpty() || last == "h" || last == "re") {
                            // A path that goes on after it was closed starts again where it was closed.
                            val back = invert(gs.ctm)?.let { apply(it, start.first, start.second) } ?: (0.0 to 0.0)
                            path.add(Subpath(mutableListOf(Op("m", listOf(P.Num(num(back.first)), P.Num(num(back.second))))), mutableListOf(start)))
                        }
                        path.last().points.addAll(points)
                        path.last().ops.add(op)
                        continue
                    }
                    "W", "W*" -> {
                        clip = true
                        if (redact) path.add(Subpath(mutableListOf(op), mutableListOf()))
                        continue
                    }
                    "S", "s", "f", "F", "f*", "B", "B*", "b", "b*", "n" -> {
                        val subpaths = path
                        path = ArrayList()
                        if (redact) paint(gs, subpaths, op, clip, out)
                        clip = false
                        continue
                    }
                    "Do" -> {
                        val name = (o.firstOrNull() as? P.Name)?.v
                        if (name != null) {
                            val (drawn, other, newResources) = drawObject(gs, resources, name, depth, names)
                            resources = newResources
                            if (other != null) names++
                            when (drawn) {
                                Edited.Same -> { used += name; out += op }
                                Edited.Removed -> replaced += name
                                is Edited.Changed -> { replaced += name; out += Op("Do", listOf(P.Name(other!!))) }
                            }
                        }
                        continue
                    }
                    "BI" -> {
                        val image = op.image ?: continue
                        when (val e = inlineImage(gs, resources, image)) {
                            Edited.Same -> out += op
                            Edited.Removed -> {}
                            is Edited.Changed -> out += Op("BI", emptyList(), e.value.dict to e.value.data)
                        }
                        continue
                    }
                    "BDC", "DP" -> if (redact) {
                        // Text for screen readers could say what was taken away.
                        val props = o.getOrNull(1)
                        out += if (props is P.Dict) Op(op.operator, listOf(o[0], P.Dict(props.map - "ActualText" - "Alt" - "E"))) else op
                        continue
                    }
                }
                if (redact) out += op
            }
            val body = if (redact) encode(out) else ByteArray(0)
            val gone = replaced.filter { it !in used }
            if (gone.isNotEmpty()) {
                val objects = subDict(resources, "XObject")
                resources = P.Dict(resources.map + ("XObject" to P.Dict(objects.map - gone.toSet())))
            }
            return body to resources
        }

        /** Shows text; with areas over some of its letters, also what TJ shows instead. */
        fun show(gs: State, startTm: DoubleArray, items: List<P>): Pair<List<P>?, DoubleArray> {
            var tm = startTm
            val font = gs.font ?: return null to tm
            val size = gs.size
            val th = gs.scale
            val array = ArrayList<P>()
            var removed = false
            var pendingShift = 0.0
            var hasShift = false
            fun flushShift() {
                if (hasShift) array += P.Num(num(pendingShift))
                pendingShift = 0.0
                hasShift = false
            }
            for (item in items) {
                if (item is P.Str) {
                    val bytes = pdfStringBytes(item.raw)
                    val kept = ByteArrayOutputStream()
                    var at = 0
                    while (at < bytes.size) {
                        val len = if (font.twoBytes) minOf(2, bytes.size - at) else 1
                        var code = 0
                        for (k in 0 until len) code = code shl 8 or (bytes[at + k].toInt() and 0xFF)
                        val space = len == 1 && code == 32
                        val w0 = font.width(code)
                        val tx = (w0 * size + gs.charSpacing + if (space) gs.wordSpacing else 0.0) * th
                        val trm = mul(doubleArrayOf(size * th, 0.0, 0.0, size, 0.0, gs.rise), mul(tm, gs.ctm))
                        val rect = Rect.of(listOf(apply(trm, 0.0, font.descent), apply(trm, w0, font.descent), apply(trm, w0, font.ascent), apply(trm, 0.0, font.ascent)))
                        val origin = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, gs.rise), mul(tm, gs.ctm))
                        val gone = size != 0.0 && areas.any { rect.coveredBy(it) }
                        if (redact && gone) {
                            removed = true
                            if (kept.size() > 0) { flushShift(); array += pdfHexString(kept.toByteArray()); kept.reset() }
                            pendingShift += -(tx / th) * 1000 / size
                            hasShift = true
                        } else {
                            if (hasShift && kept.size() == 0) flushShift()
                            kept.write(bytes, at, len)
                            if (!redact) glyphs += Glyph(font.text(code), rect, apply(origin, 0.0, 0.0), apply(origin, tx, 0.0), sqrt(trm[2] * trm[2] + trm[3] * trm[3]))
                        }
                        tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, tx, 0.0), tm)
                        at += len
                    }
                    if (kept.size() > 0) { flushShift(); array += pdfHexString(kept.toByteArray()) }
                } else {
                    val adjust = (item as? P.Num)?.value ?: 0.0
                    tm = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, -adjust / 1000 * size * th, 0.0), tm)
                    pendingShift += adjust
                    hasShift = true
                }
            }
            flushShift()
            return (if (removed) array else null) to tm
        }

        /** Paints a path: parts wholly in an area go; the rest is kept out of the areas by a clipping path. */
        fun paint(gs: State, subpaths: List<Subpath>, op: Op, clip: Boolean, out: MutableList<Op>) {
            if (clip || op.operator == "n") {
                for (s in subpaths) out += s.ops
                out += op
                return
            }
            val m = gs.ctm
            val scale = (sqrt(m[0] * m[0] + m[1] * m[1]) + sqrt(m[2] * m[2] + m[3] * m[3])) / 2
            val reach = maxOf(gs.lineWidth, 1.0) * scale / 2
            val kept = ArrayList<Subpath>()
            var crossing = false
            for (s in subpaths) {
                if (s.points.isEmpty()) { kept += s; continue }
                val bounds = Rect.of(s.points)
                if (areas.any { bounds.inside(it) }) continue
                crossing = crossing || hits(bounds.grown(reach))
                kept += s
            }
            if (kept.all { it.points.isEmpty() }) return
            val inverse = invert(m)
            fun numbers(values: DoubleArray) = values.map { P.Num(java.math.BigDecimal(it).setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString()) }
            if (crossing && inverse != null) {
                out += Op("q", emptyList())
                out += Op("cm", numbers(inverse))
                for (a in areas) {
                    val big = 1.0e5
                    out += Op("re", numbers(doubleArrayOf(-big, -big, 2 * big, 2 * big)))
                    out += Op("re", numbers(doubleArrayOf(a.x0, a.y0, a.x1 - a.x0, a.y1 - a.y0)))
                    out += Op("W*", emptyList())
                    out += Op("n", emptyList())
                }
                out += Op("cm", numbers(m))
                for (s in kept) out += s.ops
                out += op
                out += Op("Q", emptyList())
            } else {
                for (s in kept) out += s.ops
                out += op
            }
        }

        /** Draws the picture or form [name]: what happens to it, its new name and the resources. */
        fun drawObject(gs: State, resources: P.Dict, name: String, depth: Int, names: Int): Triple<Edited, String?, P.Dict> {
            val objects = subDict(resources, "XObject")
            val stream = doc.resolve(objects[name]) as? P.Stream ?: return Triple(Edited.Same, null, resources)
            val replacement: P.Stream = when (doc.name(stream.dict["Subtype"])) {
                "Image" -> {
                    if (!redact) return Triple(Edited.Same, null, resources)
                    when (val e = image(gs.ctm, stream)) {
                        is Edited.Changed -> e.value
                        else -> return Triple(e, null, resources)
                    }
                }
                "Form" -> {
                    if (depth >= MAX_DEPTH) return Triple(if (redact) Edited.Removed else Edited.Same, null, resources)
                    fun numbers(key: String) = (doc.resolve(stream.dict[key]) as? P.Arr)?.items?.mapNotNull { doc.num(it) }
                    val matrix = numbers("Matrix")?.takeIf { it.size == 6 }?.toDoubleArray() ?: IDENTITY
                    val ctm = mul(matrix, gs.ctm)
                    if (redact) {
                        val b = numbers("BBox")?.takeIf { it.size == 4 }
                        if (b != null && !hits(rectThrough(ctm, Rect.of(listOf(b[0] to b[1], b[2] to b[3]))))) return Triple(Edited.Same, null, resources)
                    }
                    val own = doc.dict(stream.dict["Resources"])
                    val content = try { doc.decodeStream(stream) } catch (e: PdfUnreadable) { throw e }
                    val (body, newResources) = walk(content, own ?: resources, ctm, depth + 1)
                    if (!redact) return Triple(Edited.Same, null, resources)
                    val dict = LinkedHashMap(stream.dict.map)
                    dict.remove("DecodeParms"); dict.remove("Length")
                    dict["Filter"] = P.Name("FlateDecode")
                    dict["Resources"] = newResources
                    P.Stream(P.Dict(dict), TextLayer.deflate(body))
                }
                else -> return Triple(Edited.Same, null, resources)
            }
            val ref = add(replacement)
            var k = names
            var newName: String
            do { newName = "FKRedact$k"; k++ } while (newName in objects.map)
            val newObjects = P.Dict(objects.map + (newName to ref))
            return Triple(Edited.Changed(replacement), newName, P.Dict(resources.map + ("XObject" to newObjects)))
        }

        /** A picture drawn in the unit square of [place]. */
        fun image(place: DoubleArray, stream: P.Stream): Edited {
            if (!hits(rectThrough(place, Rect(0.0, 0.0, 1.0, 1.0)))) return Edited.Same
            val pixels = Pixels.of(doc, stream.dict, stream, null, jpeg) ?: return Edited.Removed
            if (!pixels.redact(place, areas)) return Edited.Same
            for (key in listOf("SMask", "Mask")) {
                val ref = stream.dict[key] as? P.Ref ?: continue
                val mask = doc.resolve(ref) as? P.Stream
                val maskPixels = mask?.let { Pixels.of(doc, it.dict, it, null, jpeg) }
                if (maskPixels == null) { pixels.dict.remove(key); continue }
                maskPixels.redact(place, areas)
                pixels.dict[key] = add(maskPixels.toStream(false))
            }
            return Edited.Changed(pixels.toStream(false))
        }

        fun inlineImage(gs: State, resources: P.Dict, image: Pair<P.Dict, ByteArray>): Edited {
            if (!redact) return Edited.Same
            if (!hits(rectThrough(gs.ctm, Rect(0.0, 0.0, 1.0, 1.0)))) return Edited.Same
            val pixels = Pixels.of(doc, image.first, P.Stream(image.first, image.second), subDict(resources, "ColorSpace"), jpeg)
                ?: return Edited.Removed
            if (!pixels.redact(gs.ctm, areas)) return Edited.Same
            return Edited.Changed(pixels.toStream(true))
        }
    }

    // --- Pictures ---------------------------------------------------------------------

    /** The samples of a picture, unpacked to read and change. */
    private class Pixels(
        val dict: LinkedHashMap<String, P>,
        val width: Int,
        val height: Int,
        val components: Int,
        val bits: Int,
        val data: ByteArray,
        val blank: Int,
    ) {
        /** Sets the samples whose middles are in an area; whether any were. */
        fun redact(place: DoubleArray, areas: List<Rect>): Boolean {
            val inverse = invert(place) ?: return false
            val w = width.toDouble()
            val h = height.toDouble()
            val row = (width.toLong() * components * bits + 7).div(8).toInt()
            var changed = false
            for (area in areas) {
                val unit = rectThrough(inverse, area)
                val i0 = floor(unit.x0 * w).coerceIn(0.0, w).toInt()
                val i1 = ceil(unit.x1 * w).coerceIn(0.0, w).toInt()
                val j0 = floor((1 - unit.y1) * h).coerceIn(0.0, h).toInt()
                val j1 = ceil((1 - unit.y0) * h).coerceIn(0.0, h).toInt()
                for (j in j0 until j1) for (i in i0 until i1) {
                    val (x, y) = apply(place, (i + 0.5) / w, 1 - (j + 0.5) / h)
                    if (!area.holds(x, y)) continue
                    changed = true
                    for (c in 0 until components) setSample(data, j * row, i * components + c, bits, blank)
                }
            }
            return changed
        }

        fun toStream(inline: Boolean): P.Stream {
            dict.remove("Length")
            if (inline) return P.Stream(P.Dict(dict), data)
            dict["Filter"] = P.Name("FlateDecode")
            return P.Stream(P.Dict(dict), TextLayer.deflate(data))
        }

        companion object {
            fun of(doc: PdfDoc, d: P.Dict, stream: P.Stream, inlineSpaces: P.Dict?, jpeg: ((ByteArray) -> Raster?)?): Pixels? {
                val inline = inlineSpaces != null
                fun key(long: String, short: String) = doc.resolve(d[long] ?: if (inline) d[short] else null)
                val width = (key("Width", "W") as? P.Num)?.int ?: return null
                val height = (key("Height", "H") as? P.Num)?.int ?: return null
                if (width <= 0 || height <= 0 || width.toLong() * height > MAX_PIXELS) return null
                val mask = (key("ImageMask", "IM") as? P.Bool)?.v == true
                var bits = if (mask) 1 else (key("BitsPerComponent", "BPC") as? P.Num)?.int ?: 8
                val filters = when (val f = key("Filter", "F")) {
                    is P.Name -> listOf(f.v)
                    is P.Arr -> f.items.mapNotNull { doc.name(it) }
                    else -> emptyList()
                }
                val dict = LinkedHashMap(d.map)
                var components = if (mask) 1 else components(doc, key("ColorSpace", "CS") ?: return null, inlineSpaces) ?: return null
                val data: ByteArray
                if (filters.lastOrNull() in listOf("DCTDecode", "DCT")) {
                    val bytes = if (inline) {
                        if (filters.size > 1) return null
                        stream.data
                    } else doc.jpegData(stream) ?: return null
                    val raster = jpeg?.invoke(bytes) ?: return null
                    if (raster.width != width || raster.height != height) return null
                    if (raster.components != components) {
                        // A CMYK photo comes out as RGB.
                        for (k in listOf("ColorSpace", "CS", "Decode", "D")) dict.remove(k)
                        dict[if (inline) "CS" else "ColorSpace"] = P.Name(if (raster.components == 1) "DeviceGray" else "DeviceRGB")
                        components = raster.components
                    }
                    bits = 8
                    data = raster.data
                } else {
                    val long = mapOf("Fl" to "FlateDecode", "A85" to "ASCII85Decode", "AHx" to "ASCIIHexDecode")
                    val names = filters.map { long[it] ?: it }
                    if (names.any { it !in listOf("FlateDecode", "ASCII85Decode", "ASCIIHexDecode") }) return null
                    data = if (names.isEmpty()) stream.data else try {
                        val plain = LinkedHashMap<String, P>()
                        plain["Filter"] = if (names.size == 1) P.Name(names[0]) else P.Arr(names.map { P.Name(it) })
                        key("DecodeParms", "DP")?.let { plain["DecodeParms"] = it }
                        doc.decodeStream(P.Stream(P.Dict(plain), stream.data))
                    } catch (e: PdfUnreadable) {
                        return null
                    }
                }
                if (bits !in listOf(1, 2, 4, 8, 16)) return null
                val row = (width.toLong() * components * bits + 7).div(8).toInt()
                if (data.size < row.toLong() * height) return null
                val blank = if (mask) {
                    // A mask sample of 1 leaves the page as it is, unless Decode turns that round.
                    val first = (key("Decode", "D") as? P.Arr)?.items?.firstOrNull()?.let { doc.num(it) }
                    if (first == 1.0) 0 else 1
                } else 0
                for (k in listOf("Filter", "DecodeParms", "F", "DP", "Length")) dict.remove(k)
                return Pixels(dict, width, height, components, bits, data.copyOf(row * height), blank)
            }
        }
    }

    fun setSample(data: ByteArray, rowStart: Int, index: Int, bits: Int, value: Int) {
        when (bits) {
            8 -> data[rowStart + index] = value.toByte()
            16 -> { data[rowStart + index * 2] = (value shr 8).toByte(); data[rowStart + index * 2 + 1] = value.toByte() }
            else -> {
                val bit = index * bits
                val byte = rowStart + bit / 8
                val shift = 8 - bits - bit % 8
                val mask = ((1 shl bits) - 1) shl shift
                data[byte] = ((data[byte].toInt() and mask.inv()) or ((value shl shift) and mask)).toByte()
            }
        }
    }

    /** How many numbers make one colour of a colour space. */
    private fun components(doc: PdfDoc, space: P, inlineSpaces: P.Dict?): Int? = when (space) {
        is P.Name -> when (space.v) {
            "DeviceGray", "G", "CalGray", "Indexed", "I", "Pattern" -> 1
            "DeviceRGB", "RGB", "CalRGB", "Lab" -> 3
            "DeviceCMYK", "CMYK" -> 4
            else -> inlineSpaces?.get(space.v)?.let { doc.resolve(it) }?.let { components(doc, it, null) }
        }
        is P.Arr -> when (doc.name(space.items.firstOrNull())) {
            "ICCBased" -> (doc.resolve(space.items.getOrNull(1)) as? P.Stream)?.let { doc.num(it.dict["N"])?.toInt() }?.takeIf { it in 1..4 }
            "Indexed", "I", "Separation", "CalGray" -> 1
            "DeviceN" -> (doc.resolve(space.items.getOrNull(1)) as? P.Arr)?.items?.size
            "CalRGB", "Lab" -> 3
            else -> null
        }
        is P.Ref -> doc.resolve(space)?.let { components(doc, it, inlineSpaces) }
        else -> null
    }
}
