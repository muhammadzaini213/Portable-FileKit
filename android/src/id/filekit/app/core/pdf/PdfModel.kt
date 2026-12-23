package id.filekit.app.core.pdf

import id.filekit.app.core.FileBytes
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.Inflater

/** The PDF is password protected and no password was given. */
class PdfEncrypted : RuntimeException("pdf is password protected")

/** The file is damaged or not a PDF this code can read. */
class PdfUnreadable(message: String) : RuntimeException(message)

/** Minimal PDF object model, enough to copy pages between documents without rasterising them. */
sealed class P {
    object Null : P()
    data class Bool(val v: Boolean) : P()
    data class Num(val raw: String) : P() {
        val value: Double get() = raw.toDoubleOrNull() ?: 0.0
        val int: Int get() = raw.toDoubleOrNull()?.toInt() ?: 0
    }
    data class Name(val v: String) : P()
    /** Raw token text, e.g. "(hello)" or "<414243>", so it can be written back unchanged. */
    data class Str(val raw: String) : P()
    data class Arr(val items: List<P>) : P()
    data class Dict(val map: Map<String, P>) : P() {
        operator fun get(key: String): P? = map[key]
    }
    data class Ref(val id: Int) : P()
    /** The bytes are read (and decrypted) each time [data] is asked for, not kept. */
    class Stream(val dict: Dict, private val read: () -> ByteArray) : P() {
        constructor(dict: Dict, data: ByteArray) : this(dict, { data })
        val data: ByteArray get() = read()
    }
}

/**
 * Reads a PDF file: xref tables and streams, object streams, and pages with their inherited
 * attributes. Streams stay undecoded unless a filter is needed (object streams, xref streams,
 * Flate image compression).
 */
class PdfDoc(val file: File, password: String? = null) {

    private val text: FileBytes = try {
        FileBytes(file)
    } catch (e: IOException) {
        throw PdfUnreadable(e.message ?: "cannot read file")
    }

    private sealed class Spot {
        data class At(val pos: Int) : Spot()
        data class InStream(val streamId: Int, val index: Int) : Spot()
    }

    private val spots = HashMap<Int, Spot>()
    private val cache = HashMap<Int, P>()
    private var trailer: P.Dict = P.Dict(emptyMap())
    private val loadedStreams = HashMap<Int, Map<Int, P>>()
    /** Objects being read now: a damaged file can need an object to read that same object. */
    private val loading = HashSet<Int>()
    private var decryptor: PdfDecryptor? = null

    /** True when the file is protected (and [password] opened it). */
    val encrypted get() = decryptor != null
    val rootRef get() = trailer["Root"] as? P.Ref
    val infoRef get() = trailer["Info"] as? P.Ref

    init {
        if ("%PDF-" !in text.subSequence(0, minOf(text.length, 1 shl 16))) throw PdfUnreadable("not a PDF file")
        val start = text.lastIndexOf("startxref")
        if (start < 0) throw PdfUnreadable("missing xref")
        val offset = text.substring(start + 9, minOf(start + 100, text.length)).trim().lineSequence().first().trim().toIntOrNull()
            ?: throw PdfUnreadable("bad startxref")
        try {
            readXrefChain(offset)
        } catch (e: PdfEncrypted) {
            throw e
        } catch (e: Exception) {
            // Damaged xref: fall back to scanning for "n g obj".
            if (spots.isEmpty()) scanObjects()
            if (trailer.map.isEmpty()) scanTrailer()
        }
        if (trailer["Encrypt"] != null) {
            if (password == null) throw PdfEncrypted()
            val dict = resolve(trailer["Encrypt"]) as? P.Dict ?: throw PdfUnreadable("bad encryption")
            val id0 = ((resolve(trailer["ID"]) as? P.Arr)?.items?.firstOrNull() as? P.Str)?.let { pdfStringBytes(it.raw) }
            decryptor = PdfDecryptor(dict, id0 ?: ByteArray(0), password, ::resolve)
            cache.clear() // read before the key was known
            loadedStreams.clear()
        }
        if (spots.isEmpty()) throw PdfUnreadable("no objects found")
    }

    val pageCount: Int get() = pages().size

    // --- Xref ---------------------------------------------------------------

    private fun readXrefChain(offset: Int) {
        var current: Int? = offset
        val visited = HashSet<Int>()
        var first = true
        while (current != null && current in 0 until text.length && visited.add(current)) {
            val lx = Lexer(text, current)
            lx.skipWs()
            var dict: P.Dict
            if (text.startsWith("xref", lx.pos)) {
                lx.pos += 4
                dict = readClassicXref(lx)
                // Hybrid files list their compressed objects in an extra xref stream.
                (dict["XRefStm"] as? P.Num)?.int?.takeIf { it in 0 until text.length }?.let { at ->
                    (parseIndirectAt(at).second as? P.Stream)?.let(::readXrefStream)
                }
            } else {
                val obj = parseIndirectAt(current)
                val stream = (obj.second as? P.Stream) ?: throw PdfUnreadable("bad xref stream")
                dict = stream.dict
                readXrefStream(stream)
            }
            if (first) { trailer = dict; first = false }
            else trailer = P.Dict(dict.map + trailer.map) // newer already present; keep newer values
            current = (dict["Prev"] as? P.Num)?.int
        }
    }

    private fun readClassicXref(lx: Lexer): P.Dict {
        while (true) {
            lx.skipWs()
            if (text.startsWith("trailer", lx.pos)) {
                lx.pos += 7
                return lx.parseValue() as? P.Dict ?: throw PdfUnreadable("bad trailer")
            }
            val start = lx.readInt() ?: throw PdfUnreadable("bad xref")
            val count = lx.readInt() ?: throw PdfUnreadable("bad xref")
            for (i in 0 until count) {
                lx.skipWs()
                val off = lx.readIntToken()?.toIntOrNull() ?: throw PdfUnreadable("bad xref line")
                lx.skipWs()
                lx.readIntToken()
                lx.skipWs()
                val kind = if (lx.pos < text.length) text[lx.pos] else 'f'
                lx.pos++
                if (kind == 'n' && off > 0) spots.getOrPut(start + i) { Spot.At(off) }
            }
        }
    }

    private fun readXrefStream(stream: P.Stream) {
        val data = decodeStream(stream)
        val w = (stream.dict["W"] as? P.Arr)?.items?.map { (it as? P.Num)?.int ?: 0 } ?: throw PdfUnreadable("bad W")
        if (w.size != 3 || w.any { it < 0 }) throw PdfUnreadable("bad W")
        val size = (stream.dict["Size"] as? P.Num)?.int ?: 0
        val index: List<Int> = (stream.dict["Index"] as? P.Arr)?.items?.mapNotNull { (it as? P.Num)?.int }
            ?: listOf(0, size)
        val row = w[0] + w[1] + w[2]
        if (row <= 0) return
        var pos = 0
        var pair = 0
        while (pair + 1 < index.size) {
            val start = index[pair]
            val count = index[pair + 1]
            for (i in 0 until count) {
                if (pos + row > data.size) return
                val f1 = if (w[0] == 0) 1L else readBig(data, pos, w[0])
                val f2 = readBig(data, pos + w[0], w[1])
                val f3 = readBig(data, pos + w[0] + w[1], w[2])
                pos += row
                val id = start + i
                when (f1.toInt()) {
                    1 -> if (f2 > 0) spots.getOrPut(id) { Spot.At(f2.toInt()) }
                    2 -> spots.getOrPut(id) { Spot.InStream(f2.toInt(), f3.toInt()) }
                }
            }
            pair += 2
        }
    }

    private fun readBig(b: ByteArray, off: Int, len: Int): Long {
        var v = 0L
        for (i in 0 until len) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }

    /** Finds every "12 0 obj"; the last one with a number counts. */
    private fun scanObjects() {
        fun space(c: Char) = c == ' ' || c in '\t'..'\r' || c == '\u0000'
        var at = -1
        while (true) {
            at = text.indexOf("obj", at + 1)
            if (at < 0) return
            if (at + 3 < text.length && text[at + 3].isLetterOrDigit()) continue
            var i = at
            fun back(test: (Char) -> Boolean): Boolean {
                val from = i
                while (i > 0 && from - i < 20 && test(text[i - 1])) i--
                return i < from
            }
            if (!back(::space) || !back { it in '0'..'9' } || !back(::space)) continue
            val end = i
            if (!back { it in '0'..'9' } || (i > 0 && !space(text[i - 1]))) continue
            text.substring(i, end).toIntOrNull()?.let { spots[it] = Spot.At(i) }
        }
    }

    private fun scanTrailer() {
        val idx = text.lastIndexOf("trailer")
        if (idx < 0) return
        val lx = Lexer(text, idx + 7)
        (lx.parseValue() as? P.Dict)?.let { trailer = it }
    }

    // --- Objects --------------------------------------------------------------

    fun resolve(v: P?): P? {
        var cur = v
        var guard = 0
        while (cur is P.Ref && guard++ < 32) cur = obj(cur.id)
        return cur
    }

    fun dict(v: P?): P.Dict? = resolve(v) as? P.Dict

    fun name(v: P?): String? = (resolve(v) as? P.Name)?.v

    fun num(v: P?): Double? = (resolve(v) as? P.Num)?.value

    fun obj(id: Int): P? {
        cache[id]?.let { return it }
        if (loading.size > 64 || !loading.add(id)) return null
        val v = try { load(id) } finally { loading.remove(id) } ?: return null
        cache[id] = v
        return v
    }

    private fun load(id: Int): P? {
        return when (val spot = spots[id]) {
            is Spot.At -> {
                val (num, value) = parseIndirectAt(spot.pos)
                if (num != id) null else value
            }
            is Spot.InStream -> fromObjectStream(spot.streamId)[id]
            null -> null
        }
    }

    private fun parseIndirectAt(offset: Int): Pair<Int, P> {
        val lx = Lexer(text, offset)
        lx.skipWs()
        val num = lx.readInt() ?: throw PdfUnreadable("bad object offset")
        val gen = lx.readInt() ?: 0
        if (!lx.keyword("obj")) throw PdfUnreadable("bad object header")
        var value = lx.parseValue()
        lx.skipWs()
        if (value is P.Dict && lx.keyword("stream")) {
            // "stream" is followed by CRLF or LF only.
            if (lx.pos < text.length && text[lx.pos] == '\r') lx.pos++
            if (lx.pos < text.length && text[lx.pos] == '\n') lx.pos++
            val start = lx.pos
            val lenVal = resolve(value["Length"])
            var len = (lenVal as? P.Num)?.int
            if (len == null || len < 0 || len > text.length - start) {
                val end = text.indexOf("endstream", start)
                len = if (end >= 0) end - start else text.length - start
            }
            val count = len
            value = P.Stream(value) { text.copy(start, count) }
        }
        return num to (decryptor?.decrypt(num, gen, value) ?: value)
    }

    private fun fromObjectStream(streamId: Int): Map<Int, P> {
        loadedStreams[streamId]?.let { return it }
        val stream = obj(streamId) as? P.Stream ?: return emptyMap()
        val data = decodeStream(stream)
        val n = (stream.dict["N"] as? P.Num)?.int ?: 0
        val first = (stream.dict["First"] as? P.Num)?.int ?: 0
        val all = HashMap<Int, P>()
        loadedStreams[streamId] = all
        val body = String(data, Charsets.ISO_8859_1)
        val header = Lexer(body, 0)
        val pairs = ArrayList<Pair<Int, Int>>()
        for (i in 0 until n) {
            val id = header.readInt() ?: break
            val off = header.readInt() ?: break
            pairs += id to off
        }
        for ((id, off) in pairs) {
            val lx = Lexer(body, first + off)
            try {
                all[id] = lx.parseValue()
            } catch (e: Exception) {
                // skip a damaged object
            }
        }
        return all
    }

    /** The filters of a stream, in the order they must be undone. */
    fun filters(stream: P.Stream): List<String> = when (val f = resolve(stream.dict["Filter"])) {
        is P.Name -> listOf(f.v)
        is P.Arr -> f.items.mapNotNull { (resolve(it) as? P.Name)?.v }
        else -> emptyList()
    }

    /**
     * The JPEG file inside an image stream, or null when it is not a JPEG. Some writers wrap
     * it once more, as text (ASCII85, hex) or in Flate.
     */
    fun jpegData(stream: P.Stream, limit: Int = MAX_DECODED): ByteArray? {
        val filters = filters(stream)
        if (filters.lastOrNull() !in listOf("DCTDecode", "DCT")) return null
        if (filters.size == 1) return stream.data
        val parms = (resolve(stream.dict["DecodeParms"]) as? P.Arr)?.items.orEmpty().dropLast(1)
        if (parms.any { resolve(it) is P.Dict }) return null // a predictor over a JPEG: leave it alone
        var data = stream.data
        for (f in filters.dropLast(1)) data = unwrap(f, data, limit)
        return data
    }

    private fun unwrap(filter: String, data: ByteArray, limit: Int): ByteArray = when (filter) {
        "FlateDecode", "Fl" -> inflate(data, limit)
        "ASCII85Decode", "A85" -> ascii85(data)
        "ASCIIHexDecode", "AHx" -> asciiHex(data)
        else -> throw PdfUnreadable("unsupported stream filter $filter")
    }

    private fun ascii85(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size / 5 * 4 + 4)
        var group = 0L
        var count = 0
        for (b in data) {
            val c = b.toInt() and 0xFF
            if (c == '~'.code) break
            if (c == 'z'.code && count == 0) { repeat(4) { out.write(0) }; continue }
            if (c < '!'.code || c > 'u'.code) continue // line breaks and spaces
            group = group * 85 + (c - '!'.code)
            if (++count == 5) {
                for (shift in 24 downTo 0 step 8) out.write((group shr shift).toInt())
                group = 0
                count = 0
            }
        }
        if (count > 1) {
            repeat(5 - count) { group = group * 85 + 84 }
            for (i in 0 until count - 1) out.write((group shr (24 - 8 * i)).toInt())
        }
        return out.toByteArray()
    }

    private fun asciiHex(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size / 2 + 1)
        var high = -1
        for (b in data) {
            val c = b.toInt().toChar()
            if (c == '>') break
            val digit = Character.digit(c, 16)
            if (digit < 0) continue
            if (high < 0) high = digit else { out.write(high shl 4 or digit); high = -1 }
        }
        if (high >= 0) out.write(high shl 4)
        return out.toByteArray()
    }

    /**
     * Decodes a Flate stream (with TIFF/PNG predictors), also when wrapped as text; fails for
     * other filters and when the data grows beyond [limit] bytes.
     */
    fun decodeStream(stream: P.Stream, limit: Int = MAX_DECODED): ByteArray {
        val filters = filters(stream)
        if (filters.isEmpty()) return stream.data
        var data = stream.data
        var parms: P.Dict? = resolve(stream.dict["DecodeParms"]) as? P.Dict
        if (filters.size > 1) {
            val arr = resolve(stream.dict["DecodeParms"]) as? P.Arr
            parms = arr?.items?.getOrNull(filters.lastIndex)?.let { resolve(it) as? P.Dict }
        }
        for ((i, f) in filters.withIndex()) {
            data = unwrap(f, data, limit)
            if (i == filters.lastIndex) {
                val predictor = (parms?.get("Predictor") as? P.Num)?.int ?: 1
                if (predictor >= 10) {
                    val columns = (parms?.get("Columns") as? P.Num)?.int ?: 1
                    val colors = (parms?.get("Colors") as? P.Num)?.int ?: 1
                    val bpc = (parms?.get("BitsPerComponent") as? P.Num)?.int ?: 8
                    data = unPredictPng(data, columns, colors * bpc / 8)
                } else if (predictor == 2) {
                    val columns = (parms?.get("Columns") as? P.Num)?.int ?: 1
                    val colors = (parms?.get("Colors") as? P.Num)?.int ?: 1
                    val bpc = (parms?.get("BitsPerComponent") as? P.Num)?.int ?: 8
                    data = unPredictTiff(data, columns, colors, bpc)
                }
            }
        }
        return data
    }

    private fun inflate(data: ByteArray, limit: Int): ByteArray {
        val inf = Inflater()
        inf.setInput(data)
        val out = ByteArrayOutputStream(minOf(data.size * 2L, limit.toLong()).toInt())
        val buf = ByteArray(8192)
        try {
            while (!inf.finished() && out.size() <= limit) {
                val n = inf.inflate(buf)
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break
                } else out.write(buf, 0, n)
            }
        } catch (e: Exception) {
            // keep what inflated so far
        } finally {
            inf.end()
        }
        if (out.size() > limit) throw PdfUnreadable("a stream expands too much")
        return out.toByteArray()
    }

    private fun unPredictPng(data: ByteArray, columns: Int, bppIn: Int): ByteArray {
        val bpp = bppIn.coerceAtLeast(1)
        if (columns <= 0) return data
        if (columns.toLong() * bpp >= data.size) throw PdfUnreadable("bad predictor")
        val rowLen = columns * bpp
        val stride = rowLen + 1
        val out = ByteArray(data.size / stride * rowLen + rowLen)
        var prev = ByteArray(rowLen)
        var outPos = 0
        var pos = 0
        while (pos + stride <= data.size) {
            val type = data[pos].toInt() and 0xFF
            val row = data.copyOfRange(pos + 1, pos + stride)
            for (i in 0 until rowLen) {
                val a = if (i >= bpp) row[i - bpp].toInt() and 0xFF else 0
                val b = prev[i].toInt() and 0xFF
                val c = if (i >= bpp) prev[i - bpp].toInt() and 0xFF else 0
                val x = row[i].toInt() and 0xFF
                val v = when (type) {
                    0 -> x
                    1 -> x + a
                    2 -> x + b
                    3 -> x + ((a + b) / 2)
                    4 -> {
                        val p = a + b - c
                        val pa = Math.abs(p - a); val pb = Math.abs(p - b); val pc = Math.abs(p - c)
                        x + if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                    }
                    else -> x
                }
                row[i] = (v and 0xFF).toByte()
            }
            if (outPos + rowLen <= out.size) {
                System.arraycopy(row, 0, out, outPos, rowLen)
                outPos += rowLen
            }
            prev = row
            pos += stride
        }
        return out.copyOf(outPos)
    }

    private fun unPredictTiff(data: ByteArray, columns: Int, colors: Int, bpc: Int): ByteArray {
        if (bpc != 8) return data
        if (columns <= 0 || colors <= 0) return data
        if (columns.toLong() * colors > data.size) throw PdfUnreadable("bad predictor")
        val rowLen = columns * colors
        val out = data.copyOf()
        var pos = 0
        while (pos + rowLen <= out.size) {
            for (i in colors until rowLen) {
                out[pos + i] = ((out[pos + i].toInt() and 0xFF) + (out[pos + i - colors].toInt() and 0xFF)).toByte()
            }
            pos += rowLen
        }
        return out
    }

    // --- Pages ----------------------------------------------------------------

    data class Page(val objId: Int, val dict: P.Dict, val doc: PdfDoc)

    fun pages(): List<Page> {
        val root = dict(trailer["Root"]) ?: throw PdfUnreadable("missing catalog")
        val pagesRoot = root["Pages"] ?: throw PdfUnreadable("missing page tree")
        val out = ArrayList<Page>()
        val visited = HashSet<Int>()
        walkPages(pagesRoot, emptyMap(), visited, out, 0)
        return out
    }

    private val inheritedKeys = listOf("MediaBox", "CropBox", "Resources", "Rotate")

    private fun walkPages(nodeVal: P, inherited: Map<String, P>, visited: MutableSet<Int>, out: MutableList<Page>, depth: Int) {
        if (depth > MAX_DEPTH) throw PdfUnreadable("page tree too deep")
        val refId = (nodeVal as? P.Ref)?.id
        if (refId != null && !visited.add(refId)) return
        val node = (resolve(nodeVal) as? P.Dict) ?: return
        val merged = HashMap<String, P>(inherited)
        for (k in inheritedKeys) node[k]?.let { merged[k] = it }
        val type = name(node["Type"])
        val kids = resolve(node["Kids"]) as? P.Arr
        if (type == "Pages" || (type == null && kids != null)) {
            kids?.items?.forEach { walkPages(it, merged, visited, out, depth + 1) }
            return
        }
        if (type != "Page" && kids != null) {
            kids.items.forEach { walkPages(it, merged, visited, out, depth + 1) }
            return
        }
        if (refId == null) return
        val pageDict = merged + node.map
        out += Page(refId, P.Dict(pageDict), this)
    }

    /** Trailer /Info and catalog /Metadata. */
    fun metadata(): Pair<P?, P?> {
        val root = dict(trailer["Root"])
        return trailer["Info"] to root?.get("Metadata")
    }

    /** Named link destinations: the old /Dests dictionary and the /Dests name tree. */
    private val namedDestinations: Map<String, P> by lazy {
        val out = HashMap<String, P>()
        val root = dict(trailer["Root"])
        dict(root?.get("Dests"))?.map?.let(out::putAll)
        val nodes = ArrayDeque(listOfNotNull(dict(root?.get("Names"))?.get("Dests")))
        val visited = HashSet<Int>()
        while (nodes.isNotEmpty()) {
            val next = nodes.removeFirst()
            if (next is P.Ref && !visited.add(next.id)) continue
            val node = dict(next) ?: continue
            (resolve(node["Kids"]) as? P.Arr)?.items?.let(nodes::addAll)
            val pairs = (resolve(node["Names"]) as? P.Arr)?.items.orEmpty()
            for (i in 0 until pairs.size - 1 step 2) {
                (resolve(pairs[i]) as? P.Str)?.let { out[destinationName(it)] = pairs[i + 1] }
            }
        }
        out
    }

    private fun destinationName(s: P.Str) = String(pdfStringBytes(s.raw), Charsets.ISO_8859_1)

    /** Where a link goes, as page and position; a name is looked up. Null when it is unknown. */
    fun destination(v: P?): P.Arr? {
        val target = when (val d = resolve(v)) {
            is P.Name -> resolve(namedDestinations[d.v])
            is P.Str -> resolve(namedDestinations[destinationName(d)])
            else -> d
        }
        return target as? P.Arr ?: resolve((target as? P.Dict)?.get("D")) as? P.Arr
    }

    /** Ids of the objects that are the soft or hard mask of an image. */
    fun maskIds(): Set<Int> {
        val out = HashSet<Int>()
        for (id in spots.keys) {
            val image = try { obj(id) as? P.Stream } catch (e: Exception) { null } ?: continue // damaged
            for (key in listOf("SMask", "Mask")) (image.dict[key] as? P.Ref)?.let { out += it.id }
        }
        return out
    }

    private companion object {
        /** Object and xref streams are a few MB at most, even in very large files. */
        const val MAX_DECODED = 32 shl 20
        const val MAX_DEPTH = 256
    }
}

/** Tokenizer and value parser over Latin-1 decoded PDF text. */
class Lexer(private val s: CharSequence, var pos: Int) {

    private var depth = 0

    fun skipWs() {
        while (pos < s.length) {
            val c = s[pos]
            when {
                c == '%' -> { while (pos < s.length && s[pos] != '\n' && s[pos] != '\r') pos++ }
                c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000c' || c == '\u0000' -> pos++
                else -> return
            }
        }
    }

    fun keyword(word: String): Boolean {
        skipWs()
        if (!s.startsWith(word, pos)) return false
        val end = pos + word.length
        if (end < s.length && !isDelimiter(s[end])) return false
        pos = end
        return true
    }

    fun readInt(): Int? {
        skipWs()
        val start = pos
        while (pos < s.length && (s[pos].isDigit() || s[pos] == '+' || s[pos] == '-')) pos++
        if (pos == start) return null
        return s.substring(start, pos).toIntOrNull()
    }

    fun readIntToken(): String? {
        skipWs()
        val start = pos
        while (pos < s.length && !isDelimiter(s[pos])) pos++
        if (pos == start) return null
        return s.substring(start, pos)
    }

    fun parseValue(): P {
        skipWs()
        if (pos >= s.length) throw PdfUnreadable("unexpected end")
        val c = s[pos]
        return when {
            c == '<' && pos + 1 < s.length && s[pos + 1] == '<' -> parseDict()
            c == '<' -> parseHexString()
            c == '[' -> parseArray()
            c == '/' -> parseName()
            c == '(' -> parseLiteralString()
            c == 't' && keyword("true") -> P.Bool(true)
            c == 'f' && keyword("false") -> P.Bool(false)
            c == 'n' && keyword("null") -> P.Null
            c.isDigit() || c == '+' || c == '-' || c == '.' -> parseNumberOrRef()
            else -> throw PdfUnreadable("unexpected character '$c' at $pos")
        }
    }

    private fun parseNumberOrRef(): P {
        skipWs()
        val start = pos
        while (pos < s.length && (s[pos].isDigit() || s[pos] == '+' || s[pos] == '-' || s[pos] == '.')) pos++
        if (pos == start) throw PdfUnreadable("bad number")
        val token = s.substring(start, pos)
        val end = pos
        if (token.all { it.isDigit() } && token.isNotEmpty()) {
            val save = pos
            skipWs()
            val gStart = pos
            while (pos < s.length && s[pos].isDigit()) pos++
            if (pos > gStart) {
                val gen = s.substring(gStart, pos)
                skipWs()
                if (pos < s.length && s[pos] == 'R' && (pos + 1 >= s.length || isDelimiter(s[pos + 1]))) {
                    pos++
                    return P.Ref(token.toIntOrNull() ?: throw PdfUnreadable("bad ref"))
                }
            }
            pos = save
        }
        pos = end
        return P.Num(token)
    }

    private fun enter() {
        if (++depth > 256) throw PdfUnreadable("nested too deep")
    }

    private fun parseArray(): P.Arr {
        enter()
        pos++ // [
        val items = ArrayList<P>()
        while (true) {
            skipWs()
            if (pos >= s.length) throw PdfUnreadable("unclosed array")
            if (s[pos] == ']') { pos++; depth--; return P.Arr(items) }
            items += parseValue()
        }
    }

    private fun parseDict(): P.Dict {
        enter()
        pos += 2 // <<
        val map = LinkedHashMap<String, P>()
        while (true) {
            skipWs()
            if (pos + 1 < s.length && s[pos] == '>' && s[pos + 1] == '>') { pos += 2; depth--; return P.Dict(map) }
            if (pos >= s.length) throw PdfUnreadable("unclosed dictionary")
            val key = parseName().v
            map[key] = parseValue()
        }
    }

    private fun parseName(): P.Name {
        if (s[pos] != '/') throw PdfUnreadable("bad name")
        pos++
        val sb = StringBuilder()
        while (pos < s.length && !isDelimiter(s[pos])) {
            val c = s[pos]
            if (c == '#' && pos + 2 < s.length) {
                val hex = s.substring(pos + 1, pos + 3).toIntOrNull(16)
                if (hex != null) { sb.append(hex.toChar()); pos += 3; continue }
            }
            sb.append(c)
            pos++
        }
        return P.Name(sb.toString())
    }

    private fun parseLiteralString(): P.Str {
        val start = pos
        pos++ // (
        var depth = 1
        while (pos < s.length && depth > 0) {
            when (s[pos]) {
                '\\' -> pos += 2
                '(' -> { depth++; pos++ }
                ')' -> { depth--; pos++ }
                else -> pos++
            }
        }
        return P.Str(s.substring(start, pos))
    }

    private fun parseHexString(): P.Str {
        val start = pos
        pos++ // <
        while (pos < s.length && s[pos] != '>') pos++
        if (pos < s.length) pos++
        return P.Str(s.substring(start, pos))
    }

    private fun isDelimiter(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000c' || c == '\u0000' ||
        c == '(' || c == ')' || c == '<' || c == '>' || c == '[' || c == ']' || c == '{' || c == '}' || c == '/' || c == '%'
}
