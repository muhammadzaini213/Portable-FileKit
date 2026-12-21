import android.graphics.Bitmap
import id.filekit.app.core.archive.ArchiveOps
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.image.MetadataStripper
import id.filekit.app.core.meta.Metadata
import id.filekit.app.core.pdf.PagePick
import id.filekit.app.core.pdf.PdfDoc
import id.filekit.app.core.pdf.PdfEncryptor
import id.filekit.app.core.pdf.PdfOps
import id.filekit.app.core.pdf.PdfPermissions
import id.filekit.app.core.pdf.PdfRewrite
import id.filekit.app.core.pdf.PdfWriteOptions
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Feeds broken and hostile files to FileKit's own parsers inside Android's runtime (see run.sh).
 * A clear exception is a pass. A stack overflow, running out of memory, a hang, a file written
 * outside its folder, or a wrong verdict on a crafted file is a failure.
 */
private lateinit var root: File
private const val TIME_LIMIT_MS = 10_000L
private var bad = 0
private var runs = 0
private val seen = HashSet<String>()

private fun place(e: Array<StackTraceElement>) = e.firstOrNull { it.className.startsWith("id.filekit") }

/** Runs [body] the way a job does: on a thread with the default stack. Returns the exception. */
private fun attempt(label: String, body: () -> Unit): Throwable? {
    runs++
    var error: Throwable? = null
    val t = Thread { try { body() } catch (e: Throwable) { error = e } }
    val start = System.currentTimeMillis()
    t.start()
    t.join(TIME_LIMIT_MS)
    if (t.isAlive) {
        println("FAIL $label: longer than ${TIME_LIMIT_MS / 1000} s, at ${place(t.stackTrace)}")
        bad++
        t.join(15_000)
        if (t.isAlive) {
            println("RESULT aborted, the thread does not end: runs=$runs bad=$bad")
            Runtime.getRuntime().halt(1)
        }
        return error
    }
    val e = error
    if (e is Error) {
        val at = place(e.stackTrace)
        if (seen.add("${label.substringBefore('#')}$at")) println("FAIL $label: ${e.javaClass.simpleName} at $at")
        bad++
    } else if (System.currentTimeMillis() - start > 5_000) {
        println("slow $label: ${System.currentTimeMillis() - start} ms")
    }
    return e
}

/** A crafted file must end in one of [want]: an exception's name, or "ok" when it is read. */
private fun expect(label: String, vararg want: String, body: () -> Unit) {
    val e = attempt(label, body)
    if (e is Error) return
    val got = e?.javaClass?.simpleName ?: "ok"
    if (got in want) println("pass $label: $got")
    else { bad++; println("FAIL $label: got $got (${e?.message}), want ${want.joinToString("/")}") }
}

private val EXTREMES = intArrayOf(-1, 0, Int.MAX_VALUE, Int.MIN_VALUE, 0x10000000, 0x00FFFFFF)

private fun mutate(src: ByteArray, r: Random): ByteArray {
    val b = src.copyOf()
    val a = r.nextInt(b.size)
    val n = r.nextInt(minOf(b.size - a, 400))
    when (r.nextInt(6)) {
        0 -> return b.copyOf(a)
        1 -> repeat(1 + r.nextInt(8)) { b[r.nextInt(b.size)] = r.nextInt(256).toByte() }
        2 -> { // an extreme 32-bit number somewhere
            val v = EXTREMES[r.nextInt(EXTREMES.size)]
            for (k in 0 until 4) if (a + k < b.size) b[a + k] = (v ushr (8 * k)).toByte()
        }
        3 -> return b.copyOf(a + n) + b.copyOfRange(a, b.size) // repeated part
        4 -> return b.copyOf(a) + b.copyOfRange(a + n, b.size) // missing part
        else -> { // other digits: numbers in text formats
            val digits = b.indices.filter { b[it] in 48..57 }
            if (digits.isNotEmpty()) repeat(1 + r.nextInt(3)) { b[digits[r.nextInt(digits.size)]] = (48 + r.nextInt(10)).toByte() }
        }
    }
    return b
}

/** Reads [seed] and then up to 1,500 broken copies of it; always the same ones. */
private fun fuzz(name: String, seed: ByteArray, budgetMs: Long, body: (File) -> Unit) {
    val r = Random(name.hashCode().toLong())
    val f = File(root, "in.bin")
    val end = System.currentTimeMillis() + budgetMs
    val before = bad
    var n = 0
    var read = 0
    while (n == 0 || (System.currentTimeMillis() < end && n < 1500)) {
        f.writeBytes(if (n == 0) seed else mutate(seed, r))
        val e = attempt("$name#$n") { body(f) }
        if (n == 0 && e != null) { println("FAIL $name: the intact file fails: $e"); bad++ }
        if (e == null) read++
        n++
    }
    println("$name: $n files, $read read, ${bad - before} bad")
}

// --- PDF -----------------------------------------------------------------------

private fun deflate(b: ByteArray) =
    ByteArrayOutputStream().also { o -> DeflaterOutputStream(o, Deflater(9)).use { it.write(b) } }.toByteArray()

private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)

/** "n 0 obj" bodies with a correct xref table; object 1 is the catalog. */
private fun pdf(objs: List<ByteArray>, trailer: String = ""): ByteArray {
    val o = ByteArrayOutputStream()
    o.write(latin("%PDF-1.7\n"))
    val table = StringBuilder()
    objs.forEachIndexed { i, b ->
        table.append(o.size().toString().padStart(10, '0')).append(" 00000 n \n")
        o.write(latin("${i + 1} 0 obj\n")); o.write(b); o.write(latin("\nendobj\n"))
    }
    val x = o.size()
    o.write(latin("xref\n0 ${objs.size + 1}\n0000000000 65535 f \n$table"))
    o.write(latin("trailer\n<< /Size ${objs.size + 1} /Root 1 0 R $trailer >>\nstartxref\n$x\n%%EOF\n"))
    return o.toByteArray()
}
private fun pdf(vararg objs: String) = pdf(objs.map(::latin))

private fun stream(dict: String, data: ByteArray) =
    latin("<< $dict /Length ${data.size} >>\nstream\n") + data + latin("\nendstream")

private val PACKED = latin("1 0 2 40 3 90 " + "<< /Type /Catalog /Pages 2 0 R >>".padEnd(40) +
    "<< /Type /Pages /Kids [3 0 R] /Count 1 >>".padEnd(50) + "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] >>")

/** Catalog and pages inside object stream 4, found through an xref stream. */
private fun packedPdf(objects: ByteArray = deflate(PACKED), extra: String = "", w: String = "[1 4 2]", index: String = ""): ByteArray {
    val o = ByteArrayOutputStream()
    o.write(latin("%PDF-1.7\n"))
    val at = o.size()
    o.write(latin("4 0 obj\n"))
    o.write(stream("/Type /ObjStm /N 3 /First 14 /Filter /FlateDecode $extra", objects))
    o.write(latin("\nendobj\n"))
    val x = o.size()
    val rows = ByteArrayOutputStream()
    fun row(type: Int, a: Int, b: Int) {
        rows.write(type)
        for (k in 3 downTo 0) rows.write(a ushr (8 * k))
        rows.write(b ushr 8); rows.write(b)
    }
    row(0, 0, 0); row(2, 4, 0); row(2, 4, 1); row(2, 4, 2); row(1, at, 0); row(1, x, 0)
    o.write(latin("5 0 obj\n"))
    o.write(stream("/Type /XRef /Size 6 $index /W $w /Root 1 0 R /Filter /FlateDecode", deflate(rows.toByteArray())))
    o.write(latin("\nendobj\nstartxref\n$x\n%%EOF\n"))
    return o.toByteArray()
}

/** Object stream 4 is said to be stored inside object stream 4. */
private fun packedInItself(): ByteArray {
    val rows = byteArrayOf(0, 0, 0, 2, 4, 0, 2, 4, 1, 2, 4, 2, 2, 4, 3)
    return latin("%PDF-1.7\n5 0 obj\n") + stream("/Type /XRef /Size 5 /W [1 1 1] /Root 1 0 R", rows) +
        latin("\nendobj\nstartxref\n9\n%%EOF\n")
}

private fun usePdf(f: File) {
    val out = File(root, "out.pdf")
    Metadata.inspect("pdf", f)
    val doc = PdfDoc(f)
    val pages = doc.pages()
    if (pages.isNotEmpty()) {
        PdfOps.write(out, pages.indices.take(20).map { PagePick(doc, it) }, PdfWriteOptions(compress = Level.MEDIUM))
    }
    PdfRewrite.write(doc, out, dropMetadata = true)
}

/** One page with a JPEG written as hex text, and pixels behind a PNG predictor, Flate and ASCII85. */
private fun wrappedImages(): ByteArray {
    val side = 64
    val image = "/Type /XObject /Subtype /Image /Width $side /Height $side /BitsPerComponent 8 /ColorSpace /DeviceRGB"
    val bitmap = Bitmap.createBitmap(IntArray(side * side) { it * 997 or (0xFF shl 24) }, side, side, Bitmap.Config.ARGB_8888)
    val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
    val rows = deflate(ByteArray(side * (side * 3 + 1)) { if (it % (side * 3 + 1) == 0) (it % 5).toByte() else (it * 7).toByte() })
    val text = StringBuilder()
    for (i in rows.indices step 4) {
        val size = minOf(4, rows.size - i)
        var v = 0L
        for (k in 0 until 4) v = v shl 8 or (if (k < size) rows[i + k].toLong() and 0xFF else 0L)
        val digits = CharArray(5)
        for (k in 4 downTo 0) { digits[k] = '!' + (v % 85).toInt(); v /= 85 }
        text.append(digits, 0, size + 1)
    }
    return pdf(listOf(
        latin("<< /Type /Catalog /Pages 2 0 R >>"),
        latin("<< /Type /Pages /Kids [3 0 R] /Count 1 /MediaBox [0 0 300 300] >>"),
        latin("<< /Type /Page /Parent 2 0 R /Resources << /XObject << /A 4 0 R /B 5 0 R >> >> >>"),
        stream("$image /Filter [/ASCIIHexDecode /DCTDecode]", latin(jpeg.joinToString("") { "%02x".format(it) } + ">")),
        stream("$image /Filter [/ASCII85Decode /FlateDecode] /DecodeParms [null << /Predictor 15 /Colors 3 /Columns $side >>]", latin("$text~>")),
    ))
}

private fun pdfs(ms: Long) {
    val picture = stream("/Type /XObject /Subtype /Image /Width 32 /Height 32 /BitsPerComponent 8 /ColorSpace /DeviceRGB /Filter /FlateDecode",
        deflate(ByteArray(32 * 32 * 3) { (it * 7).toByte() }))
    val content = stream("/Filter /FlateDecode", deflate(latin("q 100 0 0 100 10 10 cm /I Do Q")))
    val classic = pdf(listOf(
        latin("<< /Type /Catalog /Pages 2 0 R >>"),
        latin("<< /Type /Pages /Kids [3 0 R 7 0 R] /Count 2 /MediaBox [0 0 300 300] >>"),
        latin("<< /Type /Page /Parent 2 0 R /Resources << /XObject << /I 5 0 R >> >> /Contents 6 0 R /Annots [8 0 R] >>"),
        latin("<< /Title (Test \\(x\\)) /Author <FEFF0041> /CreationDate (D:20241231235959) >>"),
        picture, content,
        latin("<< /Type /Page /Parent 2 0 R /Rotate 90 /Contents [6 0 R] >>"),
        latin("<< /Type /Annot /Subtype /Link /Rect [0 0 9 9] /Dest [7 0 R /Fit] >>"),
    ), "/Info 4 0 R")
    fuzz("pdf classic", classic, ms, ::usePdf)
    fuzz("pdf packed", packedPdf(), ms, ::usePdf)
    fuzz("pdf wrapped images", wrappedImages(), ms, ::usePdf)
    val plain = File(root, "plain.pdf").apply { writeBytes(classic) }
    val locked = File(root, "locked.pdf")
    PdfRewrite.write(PdfDoc(plain), locked, PdfEncryptor("abc", "owner", PdfPermissions()))
    fuzz("pdf protected", locked.readBytes(), ms) { PdfRewrite.write(PdfDoc(it, "abc"), File(root, "out.pdf")) }

    fun case(label: String, data: ByteArray, vararg want: String) {
        val f = File(root, "case.pdf").apply { writeBytes(data) }
        expect("pdf $label", *want) { usePdf(f) }
    }
    val catalog = "<< /Type /Catalog /Pages 2 0 R >>"
    val pages = "<< /Type /Pages /Kids [3 0 R] /Count 1 >>"
    val page = "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] /Resources 4 0 R >>"
    val n = 100_000
    case("nested arrays", pdf(catalog, pages, page, "[".repeat(n) + "]".repeat(n)), "PdfUnreadable")
    case("nested dictionaries", pdf(catalog, pages, page, "<</A ".repeat(n) + "0" + ">>".repeat(n)), "PdfUnreadable")
    // Long chains of objects are legal (bookmarks, article threads): this one must be read.
    case("chain of 20 000 objects", pdf(catalog, pages, page, *Array(20_000) { "<< /Next ${it + 5} 0 R >>" }), "ok")
    case("page tree 20 000 levels deep", pdf(catalog, *Array(20_000) { "<< /Type /Pages /Kids [${it + 3} 0 R] >>" }, "<< /Type /Page >>"), "PdfUnreadable")
    case("page tree loop", pdf(catalog, "<< /Type /Pages /Kids [2 0 R 3 0 R] >>", "<< /Type /Page /Parent 2 0 R >>"), "ok")
    case("object that is itself", pdf(catalog, pages, page, "4 0 R"), "ok", "PdfUnreadable")
    case("stream whose length is itself", pdf(catalog, pages, page, "<< /Length 4 0 R >>\nstream\nabc\nendstream"), "ok", "PdfUnreadable")
    case("object stream inside itself", packedInItself(), "PdfUnreadable")
    case("100 MB of zeros in an object stream", packedPdf(deflate(ByteArray(100 shl 20))), "PdfUnreadable")
    case("2 GB predictor row", packedPdf(extra = "/DecodeParms << /Predictor 12 /Columns 2000000000 /Colors 1 >>"), "PdfUnreadable")
    case("predictor row that overflows", packedPdf(extra = "/DecodeParms << /Predictor 12 /Columns 1073741825 /Colors 4 >>"), "PdfUnreadable")
    case("huge xref columns", packedPdf(w = "[2147483647 2147483647 4]"), "PdfUnreadable")
    case("negative xref index", packedPdf(index = "/Index [-5 2000000000]"), "PdfUnreadable")
    case("2 billion xref rows", latin(String(classic, Charsets.ISO_8859_1).replace("xref\n0 9", "xref\n0 2000000000")), "ok", "PdfUnreadable")
    case("5 MB of digits, no xref", latin("%PDF-1.4\n") + ByteArray(5 shl 20) { if (it % 50 == 0) 32 else 49 } + latin("\nstartxref\n5\n%%EOF"), "PdfUnreadable")
    case("not a PDF", ByteArray(100_000) { it.toByte() }, "PdfUnreadable")
    case("empty file", ByteArray(0), "PdfUnreadable")
}

// --- Images --------------------------------------------------------------------

/** A little-endian TIFF with (tag, type, count, value) entries. */
private fun tiff(vararg tags: IntArray): ByteArray {
    val o = ByteArrayOutputStream()
    fun s(v: Int) { o.write(v); o.write(v ushr 8) }
    fun i(v: Int) { s(v and 0xFFFF); s(v ushr 16) }
    o.write(latin("II")); s(42); i(8); s(tags.size)
    for (t in tags) { s(t[0]); s(t[1]); i(t[2]); i(t[3]) }
    i(0); o.write(ByteArray(12))
    return o.toByteArray()
}

private fun images(ms: Long) {
    val bmp = Bitmap.createBitmap(IntArray(60 * 40) { (0xFF shl 24) or (it * 2654435 and 0xFFFFFF) }, 60, 40, Bitmap.Config.ARGB_8888)
    fun encoded(format: String) = ByteArrayOutputStream().also { ImageCodec.encode(bmp, format, 80, it) }.toByteArray()
    for (format in listOf("tiff", "png", "jpg", "webp")) {
        fuzz("image $format", encoded(format), ms) { f ->
            if (format in MetadataStripper.SUPPORTED) {
                Metadata.inspect(format, f)
                try { File(root, "out.img").outputStream().use { MetadataStripper.strip(format, f, it) } } catch (e: java.io.IOException) { }
            }
            ImageCodec.decode(f, format).recycle()
        }
    }
    fun case(label: String, data: ByteArray) {
        val f = File(root, "case.tiff").apply { writeBytes(data) }
        expect("tiff $label", "UnreadableImage") { ImageCodec.decode(f, "tiff").recycle() }
    }
    fun grey(w: Int, h: Int, compression: Int = 1, rows: Int = h) = tiff(
        intArrayOf(256, 4, 1, w), intArrayOf(257, 4, 1, h), intArrayOf(258, 3, 1, 8), intArrayOf(259, 3, 1, compression),
        intArrayOf(262, 3, 1, 1), intArrayOf(273, 4, 1, 110), intArrayOf(277, 3, 1, 1), intArrayOf(278, 4, 1, rows), intArrayOf(279, 4, 1, 4))
    case("200 000 x 200 000", grey(200_000, 200_000))
    case("65 536 x 65 536, overflows", grey(65_536, 65_536))
    case("30 000 x 30 000 deflate", grey(30_000, 30_000, 8))
    case("negative width", grey(-10, 10))
    case("no rows per strip", grey(10, 10, rows = 0))
    case("tag with 2 billion values", tiff(intArrayOf(256, 1, Int.MAX_VALUE, 8)))
    case("tag size that overflows", tiff(intArrayOf(256, 4, 0x40000001, 8)))
    case("empty file", ByteArray(0))
    val png = encoded("png")
    for ((label, length) in listOf("2 GB" to 0x7FFFFFF0, "negative" to -10)) {
        val f = File(root, "case.png")
        val size = ByteArray(4) { (length ushr (24 - 8 * it)).toByte() }
        f.writeBytes(png.copyOf(33) + size + png.copyOfRange(37, png.size)) // the first chunk after IHDR
        expect("png metadata, chunk of $label bytes", "IOException", "EOFException") {
            File(root, "out.img").outputStream().use { MetadataStripper.strip("png", f, it) }
        }
    }
}

// --- Audio and video tags ---------------------------------------------------------

private fun tags(ms: Long) {
    fun le(v: Int) = ByteArray(4) { (v ushr (8 * it)).toByte() }
    fun be(v: Long, n: Int) = ByteArray(n) { (v ushr (8 * (n - 1 - it))).toByte() }
    fun chunk(id: String, b: ByteArray) = latin(id) + le(b.size) + b
    val fmt = byteArrayOf(1, 0, 1, 0) + le(8000) + le(16000) + byteArrayOf(2, 0, 16, 0)
    val body = latin("WAVE") + chunk("fmt ", fmt) + chunk("LIST", latin("INFO") + chunk("INAM", latin("Title!"))) + chunk("data", ByteArray(4000))
    val wav = latin("RIFF") + le(body.size) + body
    val flac = latin("fLaC") + be(34, 4) + ByteArray(34) { 1 } + be(0x84000028L, 4) + ByteArray(40) { 65 } + ByteArray(500) { it.toByte() }
    val mp3 = latin("ID3") + byteArrayOf(3, 0, 0, 0, 0, 0, 30) + ByteArray(30) + ByteArray(2000) { (it * 3).toByte() } + latin("TAG") + ByteArray(125)
    for ((id, seed) in listOf("wav" to wav, "flac" to flac, "mp3" to mp3)) {
        fuzz("tags $id", seed, ms) { Metadata.strip(id, it, File(root, "out.bin")) { false } }
    }
    fun el(id: Long, n: Int, b: ByteArray) = be(id, n) + be(0x4000L or b.size.toLong(), 2) + b
    val tag = el(0x7373, 2, el(0x67C8, 2, el(0x45A3, 2, latin("ARTIST")) + el(0x4487, 2, latin("Me"))))
    val webm = el(0x1A45DFA3, 4, ByteArray(4)) +
        el(0x18538067, 4, el(0x1549A966, 4, el(0x7BA9, 2, latin("Title"))) + el(0x1254C367, 4, tag))
    // Only the reader: writing WebM needs real tracks.
    fuzz("tags webm", webm, ms) { Metadata.inspect("webm", it) }
    if (Metadata.inspect("webm", File(root, "seed.webm").apply { writeBytes(webm) }).size != 2) { bad++; println("FAIL webm: tags not read") }
}

// --- Archives ---------------------------------------------------------------------

private fun zip(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { o ->
    ZipOutputStream(o).use { z -> for ((name, b) in entries) { z.putNextEntry(ZipEntry(name)); z.write(b); z.closeEntry() } }
}.toByteArray()

private fun tar(name: String, type: Char, link: String = "", data: ByteArray = ByteArray(0)): ByteArray {
    val h = ByteArray(512)
    fun put(at: Int, s: String) = latin(s).copyInto(h, at)
    fun octal(v: Int, n: Int) = v.toString(8).padStart(n, '0') + "\u0000"
    put(0, name); put(100, octal(420, 7)); put(108, octal(0, 7)); put(116, octal(0, 7))
    put(124, octal(data.size, 11)); put(136, octal(0, 11)); put(148, "        ")
    put(156, type.toString()); put(157, link); put(257, "ustar\u000000")
    put(148, octal(h.sumOf { it.toInt() and 255 }, 6) + " ")
    return h + data + ByteArray((512 - data.size % 512) % 512)
}

/** Sets the LZMA2 dictionary in the first block header to 1.5 GB and repairs the checksum. */
private fun bigDictionary(xz: ByteArray): ByteArray {
    val b = xz.copyOf()
    val size = ((b[12].toInt() and 255) + 1) * 4
    val at = (13 until 12 + size).first { b[it] == 0x21.toByte() && b[it + 1] == 1.toByte() }
    b[at + 2] = 37
    val crc = java.util.zip.CRC32().apply { update(b, 12, size - 4) }.value
    for (k in 0 until 4) b[12 + size - 4 + k] = (crc ushr (8 * k)).toByte()
    return b
}

private fun zeros(out: java.io.OutputStream, mb: Int) { val b = ByteArray(1 shl 20); repeat(mb) { out.write(b) } }

private fun archives(ms: Long) {
    val src = File(root, "src").apply { mkdirs() }
    File(src, "a.txt").writeText("hello ".repeat(300))
    File(src, "b").mkdirs()
    File(src, "b/c.bin").writeBytes(ByteArray(3000) { (it * it).toByte() })
    val outer = File(root, "dest")
    val dest = File(outer, "inner")
    val evil = File(root, "evil")
    fun open(f: File, format: ArchiveOps.Format, password: String? = null) {
        outer.deleteRecursively(); dest.mkdirs()
        ArchiveOps.extract(f, format, dest, password)
    }
    fun escaped() = outer.list().orEmpty().toList() != listOf("inner") || evil.exists()
    val seed = File(root, "seed.arc")
    for (format in ArchiveOps.CREATE_FORMATS + ArchiveOps.Format.TAR) {
        ArchiveOps.create(seed, format, listOf(src), Level.MEDIUM, null)
        fuzz("archive ${format.id}", seed.readBytes(), ms) { open(it, format); if (escaped()) throw AssertionError("escaped") }
    }
    // The strongest level must fit in this small heap too.
    val large = File(src, "large.bin").apply { writeBytes(ByteArray(3 shl 20) { (it * it ushr 7).toByte() }) }
    for (format in ArchiveOps.CREATE_FORMATS) for (level in Level.values()) {
        expect("${format.id} $level, pack and unpack", "ok") {
            ArchiveOps.create(seed, format, listOf(src), level, null)
            open(seed, format)
            if (!File(dest, "src/large.bin").readBytes().contentEquals(large.readBytes())) throw IllegalStateException("content differs")
        }
    }
    large.delete()
    ArchiveOps.create(seed, ArchiveOps.Format.ZIP, listOf(src), Level.MEDIUM, "pw")
    fuzz("archive zip with password", seed.readBytes(), ms) { open(it, ArchiveOps.Format.ZIP, "pw") }

    fun case(label: String, format: ArchiveOps.Format, data: ByteArray, vararg want: String) {
        val f = File(root, "case.arc").apply { writeBytes(data) }
        expect("${format.id} $label", *want) { open(f, format) }
        if (escaped()) { bad++; println("FAIL ${format.id} $label: a file was written outside the folder") }
    }
    val x = latin("x")
    val z = ArchiveOps.Format.ZIP
    case("../evil", z, zip("../evil" to x), "ArchiveUnsafe")
    case("a/../../evil", z, zip("a/../../evil" to x), "ArchiveUnsafe")
    case("..\\evil", z, zip("..\\evil" to x), "ArchiveUnsafe")
    case("absolute path", z, zip(evil.path to x), "ArchiveUnsafe")
    case("drive letter", z, zip("C:\\evil" to x), "ArchiveUnsafe")
    case("zero byte in a name", z, zip("a\u0000b" to x), "ArchiveUnsafe")
    case("name of 5 000 letters", z, zip("n".repeat(5000) to x), "ArchiveUnsafe", "ArchiveUnreadable")
    case("file, then a folder with its name", z, zip("a" to x, "a/b" to x), "ArchiveUnreadable")
    case("folder, then a file with its name", z, zip("a/b" to x, "a" to x), "ArchiveUnreadable")
    case("1 GB of zeros", z, ByteArrayOutputStream().also { o ->
        ZipOutputStream(o).use { it.putNextEntry(ZipEntry("z")); zeros(it, 1024) }
    }.toByteArray(), "ArchiveBomb")
    case("empty file", z, ByteArray(0), "ArchiveUnreadable")
    val t = ArchiveOps.Format.TAR
    val end = ByteArray(1024)
    case("../evil", t, tar("../evil", '0', data = x) + end, "ArchiveUnsafe")
    case("link out, then a file through it", t, tar("l", '2', root.path) + tar("l/evil", '0', data = x) + end, "ok")
    case("hard link out", t, tar("l", '1', evil.path) + end, "ok")
    ArchiveOps.create(seed, ArchiveOps.Format.TAR_XZ, listOf(src), Level.MEDIUM, null)
    case("1.5 GB dictionary", ArchiveOps.Format.TAR_XZ, bigDictionary(seed.readBytes()), "ArchiveTooLarge")
    val gz = File(root, "case.gz").also { f -> GZIPOutputStream(f.outputStream()).use { zeros(it, 600) } }
    expect("gz 600 MB of zeros", "ArchiveBomb") { ArchiveOps.extractSingle(gz, ArchiveOps.Format.GZ, File(root, "out.bin")) }
}

fun main(args: Array<String>) {
    val group = args[0]
    val ms = args[1].toLong() * 1000
    root = File("/data/local/tmp/fkfuzz/$group")
    root.deleteRecursively()
    root.mkdirs()
    when (group) {
        "pdf" -> pdfs(ms)
        "image" -> images(ms)
        "tags" -> tags(ms)
        "archive" -> archives(ms)
    }
    root.deleteRecursively()
    println("RESULT $group: runs=$runs bad=$bad")
    Runtime.getRuntime().halt(if (bad == 0) 0 else 1)
}
