import id.filekit.plugin.eachLineUntilClosed
import id.filekit.app.core.books.Book
import id.filekit.app.core.books.Books
import id.filekit.app.core.viewer.Viewer
import id.filekit.app.core.transfer.Incoming
import id.filekit.app.core.transfer.Item
import id.filekit.app.core.transfer.Offer
import id.filekit.app.core.transfer.Outgoing
import id.filekit.plugin.TransferException
import id.filekit.app.core.FileOps
import id.filekit.app.core.FolderFiles
import id.filekit.app.core.Rename
import id.filekit.app.core.archive.ArchiveOps
import id.filekit.app.core.archive.ArchiveOps.Format
import id.filekit.app.core.archive.ArchiveUnreadable
import id.filekit.app.core.archive.ArchiveUnsafe
import id.filekit.app.core.compress.CompressAllTask
import id.filekit.app.core.compress.Level
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Progress
import id.filekit.app.core.media.Box
import id.filekit.app.core.media.FrameFormat
import id.filekit.app.core.media.FramePick
import id.filekit.app.core.media.FramePlan
import id.filekit.app.core.media.FramesBadRange
import id.filekit.app.core.media.FramesNoLength
import id.filekit.app.core.media.FramesTooMany
import id.filekit.app.core.pdf.P
import id.filekit.app.core.pdf.PagePick
import id.filekit.app.core.pdf.PdfChapter
import id.filekit.app.core.pdf.PdfDoc
import id.filekit.app.core.pdf.PdfLink
import id.filekit.app.core.pdf.PdfNav
import id.filekit.app.core.pdf.PdfOps
import id.filekit.app.core.pdf.ImagePdf
import id.filekit.app.core.pdf.PageOrientation
import id.filekit.app.core.pdf.Paper
import id.filekit.app.core.pdf.Sheet
import id.filekit.app.core.pdf.SheetCell
import id.filekit.app.core.pdf.SheetLayout
import id.filekit.app.core.pdf.SheetQuality
import id.filekit.app.core.pdf.Size
import id.filekit.app.core.pdf.PdfStamp
import id.filekit.app.core.pdf.PdfRedact
import id.filekit.app.core.pdf.Raster
import id.filekit.app.core.pdf.RedactBox
import id.filekit.app.core.pdf.Redaction
import id.filekit.app.core.pdf.Stamp
import id.filekit.app.core.pdf.StampBadPages
import id.filekit.app.core.pdf.StampHorizontal
import id.filekit.app.core.pdf.StampVertical
import id.filekit.app.core.pdf.TextLayer
import id.filekit.app.core.codes.CodeFormat
import id.filekit.app.core.codes.CodeProblem
import id.filekit.app.core.codes.Codes
import id.filekit.app.core.codes.Content
import id.filekit.app.core.codes.Ecc
import id.filekit.app.core.codes.Found
import id.filekit.app.core.scan.DocScan
import id.filekit.app.core.scan.Pt
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import java.io.InputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPOutputStream
import kotlin.system.exitProcess

/** See run.sh. */
private val root = File("build/jvm/work")
private var bad = 0

private fun check(name: String, body: () -> Unit) {
    root.deleteRecursively()
    root.mkdirs()
    try { body(); println("pass $name") } catch (e: Throwable) { bad++; println("FAIL $name: $e") }
}

private fun same(got: Any?, want: Any?) { if (got != want) throw AssertionError("got $got, want $want") }

private fun file(name: String, data: ByteArray) = File(root, name).apply { writeBytes(data) }

private fun latin(s: String) = s.toByteArray(Charsets.ISO_8859_1)

// --- Archives ---------------------------------------------------------------------

private fun packed(data: ByteArray, wrap: (OutputStream) -> OutputStream) =
    ByteArrayOutputStream().also { o -> wrap(o).use { it.write(data) } }.toByteArray()

private fun tar(vararg entries: Pair<String, String?>) = ByteArrayOutputStream().also { o ->
    TarArchiveOutputStream(o).use { t ->
        for ((name, text) in entries) {
            t.putArchiveEntry(TarArchiveEntry(name, true).apply { size = text?.length?.toLong() ?: 0 })
            text?.let { t.write(latin(it)) }
            t.closeArchiveEntry()
        }
    }
}.toByteArray()

private fun archives() {
    val gz = { o: OutputStream -> GZIPOutputStream(o) }
    val bz2 = { o: OutputStream -> BZip2CompressorOutputStream(o) }
    val xz = { o: OutputStream -> XZCompressorOutputStream(o) }
    for ((format, wrap) in listOf(Format.GZ to gz, Format.BZ2 to bz2)) check("${format.id} in two parts") {
        val out = File(root, "out")
        ArchiveOps.extractSingle(file("in", packed(latin("one\n"), wrap) + packed(latin("two\n"), wrap)), format, out)
        same(out.readText(), "one\ntwo\n")
    }
    check("gz filled up with zeros") {
        val out = File(root, "out")
        ArchiveOps.extractSingle(file("in", packed(latin("one\n"), gz) + ByteArray(5000)), Format.GZ, out)
        same(out.readText(), "one\n")
    }
    check("gz with a damaged second part is refused") {
        val data = packed(latin("one\n"), gz) + latin("damaged")
        val error = try { ArchiveOps.extractSingle(file("in", data), Format.GZ, File(root, "out")); null } catch (e: ArchiveUnreadable) { e }
        same(error != null, true)
    }
    val whole = tar("a.txt" to "x".repeat(3000), "b.txt" to "last")
    for ((format, wrap) in listOf(Format.TAR_GZ to gz, Format.TAR_XZ to xz)) check("${format.id} in two parts") {
        val data = packed(whole.copyOf(1000), wrap) + packed(whole.copyOfRange(1000, whole.size), wrap)
        val dest = File(root, "dest")
        ArchiveOps.extract(file("in", data), format, dest, null)
        same(File(dest, "a.txt").length(), 3000L)
        same(File(dest, "b.txt").readText(), "last")
    }
    check("tar -C folder .") {
        val dest = File(root, "dest")
        ArchiveOps.extract(file("in", tar("./" to null, "./a.txt" to "a", "./b/" to null, "./b/c.txt" to "c")), Format.TAR, dest, null)
        same(dest.walk().filter { it.isFile }.map { it.relativeTo(dest).path }.sorted().toList(), listOf("a.txt", "b/c.txt"))
    }
    for (name in listOf("../evil", "./../evil", "/evil", "/", "..")) check("tar with $name is refused") {
        val error = try { ArchiveOps.extract(file("in", tar(name to if (name == "/") null else "x")), Format.TAR, File(root, "dest"), null); null } catch (e: ArchiveUnsafe) { e }
        same(error != null, true)
    }
}

private fun names() = check("free names") {
    for (name in listOf("a.tar.gz", "a (2).tar.gz", "B.TAR.XZ", "a.txt", ".env", ".tar.gz", "folder")) file(name, ByteArray(0))
    same(listOf("a.tar.gz", "B.TAR.XZ", "a.txt", ".env", ".tar.gz", "folder", "new.tar.gz").map { FileOps.freeName(root, it) },
        listOf("a (3).tar.gz", "B (2).TAR.XZ", "a (2).txt", ".env (2)", ".tar (2).gz", "folder (2)", "new.tar.gz"))
}

// --- PDF -----------------------------------------------------------------------

private fun stream(dict: String, data: ByteArray) =
    latin("<< $dict /Length ${data.size} >>\nstream\n") + data + latin("\nendstream")

/** Object 1 is the catalog. */
private fun pdf(vararg objs: Any): ByteArray {
    val o = ByteArrayOutputStream()
    o.write(latin("%PDF-1.7\n"))
    val table = StringBuilder()
    objs.forEachIndexed { i, b ->
        table.append(o.size().toString().padStart(10, '0')).append(" 00000 n \n")
        o.write(latin("${i + 1} 0 obj\n")); o.write(b as? ByteArray ?: latin(b as String)); o.write(latin("\nendobj\n"))
    }
    val x = o.size()
    o.write(latin("xref\n0 ${objs.size + 1}\n0000000000 65535 f \n${table}trailer\n<< /Size ${objs.size + 1} /Root 1 0 R >>\nstartxref\n$x\n%%EOF\n"))
    return o.toByteArray()
}

private val MASK = packed(ByteArray(64 * 64) { (it * 7).toByte() }) { DeflaterOutputStream(it) }

/** Two pages: links, a comment with its pop-up, a form with a field on each page, a masked image, a bookmark. */
private val SAMPLE = pdf(
    "<< /Type /Catalog /Pages 2 0 R /Outlines 12 0 R /AcroForm << /Fields [10 0 R] >> /Names << /Dests << /Kids [14 0 R] >> >> >>",
    "<< /Type /Pages /Kids [3 0 R 4 0 R] /Count 2 /MediaBox [0 0 300 300] >>",
    "<< /Type /Page /Parent 2 0 R /Resources << /XObject << /M 16 0 R /I 15 0 R >> >> /Annots [5 0 R 6 0 R 7 0 R 8 0 R 9 0 R] /Group << /S /Transparency /CS /DeviceRGB >> >>",
    "<< /Type /Page /Parent 2 0 R /Annots [11 0 R] >>",
    "<< /Type /Annot /Subtype /Link /Rect [0 0 9 9] /A << /S /GoTo /D (second) >> >>",
    "<< /Type /Annot /Subtype /Link /Rect [0 9 9 18] /A << /S /URI /URI (https://example.com) >> >>",
    "<< /Type /Annot /Subtype /Text /Rect [0 0 9 9] /Contents (A comment) /T (Someone) /Popup 8 0 R /P 3 0 R >>",
    "<< /Type /Annot /Subtype /Popup /Rect [0 0 9 9] /Parent 7 0 R >>",
    "<< /Type /Annot /Subtype /Widget /Rect [0 0 9 9] /T (name) /V (Filled in) /Parent 10 0 R /AP << /N 17 0 R >> >>",
    "<< /T (form) /FT /Tx /DA (/Helv 9 Tf) /Kids [9 0 R 11 0 R] >>",
    "<< /Type /Annot /Subtype /Widget /Rect [0 0 9 9] /T (other) /V (SECRET) /Parent 10 0 R >>",
    "<< /Type /Outlines /First 13 0 R /Last 13 0 R /Count 1 >>",
    "<< /Title (Chapter) /Parent 12 0 R /Dest [4 0 R /Fit] >>",
    "<< /Limits [(second) (second)] /Names [(second) << /D [4 0 R /Fit] >>] >>",
    stream("/Type /XObject /Subtype /Image /Width 64 /Height 64 /BitsPerComponent 8 /ColorSpace /DeviceRGB /SMask 16 0 R", ByteArray(64 * 64 * 3)),
    stream("/Type /XObject /Subtype /Image /Width 64 /Height 64 /BitsPerComponent 8 /ColorSpace /DeviceGray /Filter /FlateDecode", MASK),
    stream("/Type /XObject /Subtype /Form /BBox [0 0 9 9]", latin("0 0 9 9 re f")),
)

private fun written(name: String, write: (PdfDoc, File) -> Unit): PdfDoc {
    val out = File(root, name)
    write(PdfDoc(file("in.pdf", SAMPLE)), out)
    return PdfDoc(out)
}

private fun annots(doc: PdfDoc, page: Int): List<P.Dict> =
    (doc.resolve(doc.pages()[page].dict["Annots"]) as P.Arr).items.map { doc.dict(it)!! }

private fun mask(doc: PdfDoc): P.Stream {
    val objects = doc.dict(doc.dict(doc.pages()[0].dict["Resources"])!!["XObject"])!!
    return doc.resolve((doc.resolve(objects["I"]) as P.Stream).dict["SMask"]) as P.Stream
}

private fun pdfs() {
    fun text(v: P?) = (v as? P.Str)?.raw
    check("pages keep links, comments and field contents") {
        val doc = written("all.pdf") { d, out -> PdfOps.write(out, listOf(PagePick(d, 1), PagePick(d, 0))) }
        val pages = doc.pages()
        val (link, web, comment, popup, field) = annots(doc, 1)
        val target = doc.dict(link["A"])!!["D"] as P.Arr
        same(target.items[0], P.Ref(pages[0].objId)) // page 2 comes first now
        same(text(doc.dict(web["A"])!!["URI"]), "(https://example.com)")
        same(text(comment["Contents"]), "(A comment)")
        same(doc.dict(comment["Popup"]), popup)
        same(doc.dict(popup["Parent"]), comment)
        same(comment["P"], P.Ref(pages[1].objId))
        same(listOf(text(field["V"]), text(field["DA"]), doc.name(field["FT"])), listOf("(Filled in)", "(/Helv 9 Tf)", "Tx"))
        same((doc.resolve(doc.dict(field["AP"])!!["N"]) as P.Stream).data.size, 12)
        same(doc.name(doc.dict(pages[1].dict["Group"])!!["S"]), "Transparency")
        same(text(annots(doc, 0)[0]["V"]), "(SECRET)")
    }
    check("a page on its own does not bring the fields of other pages") {
        val doc = written("one.pdf") { d, out -> PdfOps.write(out, listOf(PagePick(d, 0))) }
        same(annots(doc, 0).size, 5)
        same("SECRET" in String(File(root, "one.pdf").readBytes(), Charsets.ISO_8859_1), false)
    }
    check("a page taken twice has its own annotations") {
        val doc = written("twice.pdf") { d, out -> PdfOps.write(out, listOf(PagePick(d, 0), PagePick(d, 0))) }
        for (i in 0..1) for (a in annots(doc, i)) same(a["P"], P.Ref(doc.pages()[i].objId))
        same(doc.dict(annots(doc, 0)[2]["Popup"]), annots(doc, 0)[3])
        same(annots(doc, 0)[2]["Popup"] == annots(doc, 1)[2]["Popup"], false)
    }
    // The mask is also used directly on the page, before the image it belongs to. Touching it
    // would need android.graphics, which fails here.
    check("compressing keeps masks, annotations, form and bookmarks") {
        val doc = written("small.pdf") { d, out -> PdfOps.compress(d, out, Level.LOW) }
        same(mask(doc).data.contentEquals(MASK), true)
        same(doc.name(mask(doc).dict["ColorSpace"]), "DeviceGray")
        same(annots(doc, 0).size, 5)
        same(text(annots(doc, 0)[2]["T"]), "(Someone)")
        val catalog = doc.dict(doc.rootRef)!!
        same(text(doc.dict(doc.dict(catalog["Outlines"])!!["First"])!!["Title"]), "(Chapter)")
        same((doc.dict(catalog["AcroForm"])!!["Fields"] as P.Arr).items.size, 1)
        same(doc.destination(P.Str("(second)"))!!.items[0], P.Ref(doc.pages()[1].objId))
    }
}

// --- Page numbers and watermarks, with the numbers of stamp.rs in the desktop app ------

/** What each page draws: its content streams one after the other. */
private fun drawn(doc: PdfDoc): List<String> = doc.pages().map { page ->
    val contents = when (val c = page.dict["Contents"]) {
        is P.Arr -> c.items
        null -> emptyList()
        else -> listOf(c)
    }
    contents.joinToString("") { String((doc.resolve(it) as P.Stream).data, Charsets.ISO_8859_1) }
}

private fun stamped(stamp: Stamp): Pair<Int, PdfDoc> {
    val out = File(root, "stamped.pdf")
    val count = PdfStamp.write(PdfDoc(file("in.pdf", SAMPLE)), out, stamp)
    return count to PdfDoc(out)
}

private fun stamps() {
    check("page numbers on every page, and the rest stays") {
        val (count, doc) = stamped(Stamp.Numbers(format = "{n} / {total}", size = 10.0, margin = 20.0))
        same(count, 2)
        val pages = drawn(doc)
        same(pages[0], "q\nQ\nq 1 0 0 1 0 0 cm 0 g BT /FKStamp 10 Tf 1 0 0 1 140.27 20 Tm (1 / 2) Tj ET Q\n")
        same("(2 / 2) Tj" in pages[1], true)
        same(annots(doc, 0).size, 5)
        same(annots(doc, 1).size, 1)
        val catalog = doc.dict(doc.rootRef)!!
        same((doc.resolve(doc.dict(doc.dict(catalog["Outlines"])!!["First"])!!["Title"]) as P.Str).raw, "(Chapter)")
        same(doc.destination(P.Str("(second)"))!!.items[0], P.Ref(doc.pages()[1].objId))
        same((doc.dict(catalog["AcroForm"])!!["Fields"] as P.Arr).items.size, 1)
        val resources = doc.dict(doc.pages()[0].dict["Resources"])!!
        same(doc.dict(resources["XObject"])!!.map.keys, setOf("M", "I"))
        same(doc.name(doc.dict(doc.dict(resources["Font"])!!["FKStamp"])!!["BaseFont"]), "Helvetica")
        same(mask(doc).data.contentEquals(MASK), true)
    }
    check("numbers start later and skip a cover") {
        val texts = PdfStamp.texts(Stamp.Numbers(start = 5, skipFirst = true, format = "{n} / {total}"), 4)
        same(texts, listOf(null, "5 / 7", "6 / 7", "7 / 7"))
        val (count, doc) = stamped(Stamp.Numbers(skipFirst = true, vertical = StampVertical.TOP, horizontal = StampHorizontal.RIGHT))
        same(count, 1)
        same(drawn(doc)[0], "")
        same("(1) Tj" in drawn(doc)[1], true)
        same(stamped(Stamp.Numbers(skipFirst = true)).let { (n, _) -> n }, 1)
    }
    check("six places, as in stamp.rs") {
        val view = PdfStamp.layoutView(0.0, 0.0, 600.0, 800.0, 0.0)
        fun at(v: StampVertical, h: StampHorizontal) =
            PdfStamp.numberPosition(Stamp.Numbers(vertical = v, horizontal = h, size = 10.0, margin = 20.0), 100.0, view)
        same(at(StampVertical.BOTTOM, StampHorizontal.LEFT), 20.0 to 20.0)
        same(at(StampVertical.BOTTOM, StampHorizontal.CENTRE), 250.0 to 20.0)
        same(at(StampVertical.BOTTOM, StampHorizontal.RIGHT), 480.0 to 20.0)
        same(PdfStamp.num(at(StampVertical.TOP, StampHorizontal.RIGHT).second), "772.82")
        val turned = PdfStamp.layoutView(0.0, 0.0, 600.0, 800.0, 90.0)
        same(turned.width to turned.height, 800.0 to 600.0)
        val (a, b, c, d, e) = turned.matrix.toList()
        val f = turned.matrix[5]
        same((a * 0 + c * 600 + e) to (b * 0 + d * 600 + f), 0.0 to 0.0)
        same(PdfStamp.layoutView(0.0, 0.0, 1.0, 2.0, -90.0).matrix.toList(), PdfStamp.layoutView(0.0, 0.0, 1.0, 2.0, 270.0).matrix.toList())
    }
    check("a watermark on the chosen pages only") {
        val red = PdfStamp.COLOURS.getValue("red")
        val (count, doc) = stamped(Stamp.Watermark("DRAFT", size = 40.0, opacity = 0.5, angle = 0.0, color = red, pages = "2-9"))
        same(count, 1)
        val pages = drawn(doc)
        same(pages[0], "")
        same("/FKStamp gs 0.827 0.184 0.184 rg BT /FKStamp 40 Tf 1 0 0 1 150 150 Tm -66.66 -14.36 Td (DRAFT) Tj" in pages[1], true)
        val states = doc.dict(doc.dict(doc.pages()[1].dict["Resources"])!!["ExtGState"])!!
        same((doc.dict(states["FKStamp"])!!["ca"] as P.Num).raw, "0.5")
        same(annots(doc, 1).size, 1)
        same(stamped(Stamp.Watermark("X", pages = "7")).first, 0)
        same(runCatching { PdfStamp.texts(Stamp.Watermark("X", pages = "a"), 2) }.exceptionOrNull() is StampBadPages, true)
    }
    check("a long watermark gets smaller") {
        val view = PdfStamp.layoutView(0.0, 0.0, 600.0, 800.0, 0.0)
        val w = Stamp.Watermark("CONFIDENTIAL", size = 300.0, angle = 0.0)
        val size = PdfStamp.watermarkSize(w, view)
        same(PdfStamp.num(PdfStamp.textWidth(w.text, size)), "540")
        same(PdfStamp.watermarkSize(w.copy(size = 20.0), view), 20.0)
        same(PdfStamp.watermarkSize(w.copy(angle = 45.0), view) > size, true)
    }
    check("page ranges and text, as in stamp.rs") {
        same(PdfStamp.chosenPages("1-3,5", 10)?.toList(), listOf(0, 1, 2, 4))
        same(PdfStamp.chosenPages("3-1", 10)?.toList(), listOf(0, 1, 2))
        same(PdfStamp.chosenPages("2-9", 3)?.toList(), listOf(1, 2))
        same(PdfStamp.chosenPages("7", 3)?.toList(), emptyList<Int>())
        same(listOf("0", "a", " , ").map { PdfStamp.chosenPages(it, 3) }, listOf(null, null, null))
        same(PdfStamp.literal("a(b)\\ é€ 中"), "(a\\(b\\)\\\\ \\351\\200 ?)")
        same(PdfStamp.textWidth("Page 1", 10.0), 31.69)
        same(listOf(1.0, -0.0001, 2.5, 1.23456).map(PdfStamp::num), listOf("1", "0", "2.5", "1.235"))
    }
}

// --- Images to PDF, with the numbers of sheet.rs in the desktop app -------------------

private fun sheets() {
    val wide = Size(300.0, 200.0)
    val tall = Size(200.0, 300.0)
    fun pages(images: List<Size>, sheet: Sheet) =
        SheetLayout.plan(images, sheet).map { listOf(it.width, it.height, it.columns, it.rows, it.cells.size) }
    fun of(n: Int) = Sheet(perSheet = n, margin = 10.0, gap = 5.0)
    check("each page with one image turns") {
        same(pages(listOf(wide, tall), Sheet()), listOf(listOf(842, 595, 1, 1, 1), listOf(595, 842, 1, 1, 1)))
        same(pages(listOf(wide), Sheet(orientation = PageOrientation.PORTRAIT)), listOf(listOf(595, 842, 1, 1, 1)))
    }
    check("the grid shows the images largest") {
        same(pages(List(5) { wide }, of(4)), listOf(listOf(842, 595, 2, 2, 4), listOf(842, 595, 2, 2, 1)))
        same(pages(List(2) { tall }, of(2)), listOf(listOf(842, 595, 2, 1, 2)))
        same(pages(List(2) { wide }, of(2)), listOf(listOf(595, 842, 1, 2, 2)))
        same(pages(List(9) { tall }, of(9)), listOf(listOf(595, 842, 3, 3, 9)))
        same(pages(List(6) { wide }, of(6)), listOf(listOf(595, 842, 2, 3, 6)))
        same(pages(List(5) { wide }, of(5).copy(columns = 1))[0][2], 1)
        same(pages(List(3) { wide }, of(3).copy(columns = 10))[0][2], 3)
    }
    check("margins and gaps are kept") {
        val sheet = of(4).copy(columns = 2, orientation = PageOrientation.PORTRAIT)
        val cells = SheetLayout.plan(List(4) { wide }, sheet)[0].cells
        val mm = 72 / 25.4
        same(cells[0].x, 10 * mm)
        same(cells[3].image, 3)
        same(Math.abs(cells[3].x - cells[0].x - cells[0].width - 5 * mm) < 1e-9, true)
        same(Math.abs(cells[3].x + cells[3].width + 10 * mm - 595) < 1e-9, true)
        same(Math.abs(cells[3].y + cells[3].height + 10 * mm - 842) < 1e-9, true)
    }
    check("a page can be as large as its image") {
        val fit = Sheet(Paper.FIT, perSheet = 9)
        fun of(w: Int, h: Int, sheet: Sheet) = pages(listOf(Size(w.toDouble(), h.toDouble())), sheet)[0].take(2)
        same(of(1000, 400, fit), listOf(750, 300))
        same(of(10, 100_000, fit), listOf(72, 14_400))
        same(of(1000, 400, fit.copy(margin = 25.4)), listOf(894, 444))
        same(of(8000, 4000, fit.copy(quality = SheetQuality.LOW)), listOf(842, 421))
    }
    check("margins that leave no room are refused") {
        val sheet = Sheet(Paper.A5, perSheet = 30, margin = 50.0, gap = 40.0)
        same(runCatching { SheetLayout.plan(listOf(wide), sheet) }.exceptionOrNull() is SheetLayout.MarginsTooLarge, true)
        same(SheetLayout.plan(emptyList(), Sheet()).size, 0)
    }
    check("images are drawn in the middle of their cell") {
        val cell = SheetCell(0, 10.0, 20.0, 100.0, 100.0)
        same(cell.shown(Size(400.0, 200.0), false), Size(100.0, 50.0))
        same(cell.shown(Size(400.0, 200.0), true), Size(200.0, 100.0))
        same(ImagePdf.draw("I0", Size(100.0, 50.0), cell, 500, false, 1), "q 100.0000 0.0000 0.0000 50.0000 10.0000 405.0000 cm /I0 Do Q\n")
        val clip = "10.0000 380.0000 100.0000 100.0000 re W n"
        same(ImagePdf.draw("I1", Size(200.0, 100.0), cell, 500, true, 1), "q $clip 200.0000 0.0000 0.0000 100.0000 -40.0000 380.0000 cm /I1 Do Q\n")
        for (o in 1..8) same(ImagePdf.turned(ImagePdf.turned(o, 1), 3), o)
        same((0..3).map { ImagePdf.turned(1, it) }, listOf(1, 6, 3, 8))
    }
    check("names are sorted by their numbers") {
        val names = listOf("img10.jpg", "IMG2.jpg", "img1.jpg", "a.jpg", "img02b.jpg")
        same(names.sortedWith(FileOps::compareNames), listOf("a.jpg", "img1.jpg", "IMG2.jpg", "img02b.jpg", "img10.jpg"))
    }
}

// --- Files inside folders, as in the tests of fs.rs in the desktop app ----------------

private fun folders() {
    fun make(vararg names: String) = names.forEach { File(root, it).apply { parentFile!!.mkdirs(); writeText("x") } }
    fun FolderFiles.names() = files.map { it.relativeTo(root).path }
    check("files inside folders are found in order") {
        make("own.pdf", "Trip/z.jpg", "Trip/Day 1/a.jpg", "Trip/Day 1/B.jpg", "Trip/Day 2/a.jpg", "Trip/.hidden", "Trip/Day 2/.hidden.jpg")
        File(root, "Trip/Day 1/Empty").mkdirs()
        val trip = File(root, "Trip")
        val all = FolderFiles.find(listOf(trip, File(root, "own.pdf")), true)
        same(all.names(), listOf("own.pdf", "Trip/z.jpg", "Trip/Day 1/a.jpg", "Trip/Day 1/B.jpg", "Trip/Day 2/a.jpg"))
        same(listOf(all.links, all.unreadable, all.more), listOf<Any>(0, 0, false))
        same(FolderFiles.find(listOf(trip), false).names(), listOf("Trip/z.jpg"))
        same(FolderFiles.find(listOf(File(trip, "Day 1/Empty")), true).files.size, 0)
        same(FolderFiles.find(listOf(File(root, "gone")), true).unreadable, 1)
        val some = FolderFiles.find(listOf(trip, File(root, "own.pdf")), true, 3)
        same(some.files.size to some.more, 3 to true)
        same(all.files.map(FolderFiles.names(all.files)).last(), "Day 2/a.jpg")
        same(FolderFiles.names(all.files.take(1))(all.files[0]), "own.pdf")
    }
    check("links inside folders are not followed") {
        make("folder/own.jpg", "photo.jpg")
        val folder = File(root, "folder").absoluteFile
        fun link(name: String, to: File) = File(root, name).also { java.nio.file.Files.createSymbolicLink(it.toPath(), to.absoluteFile.toPath()) }
        link("folder/loop", folder)
        link("folder/photo.jpg", File(root, "photo.jpg"))
        val found = FolderFiles.find(listOf(folder, link("link", folder)), true)
        same(found.files.size to found.links, 1 to 2)
        // Before Android 8 the real path has to tell, also inside a folder that is reached by a link.
        for (f in listOf("folder", "photo.jpg", "folder/own.jpg", "link/own.jpg", "missing").map { File(root, it) }) same(id.filekit.app.core.Links.byPath(f), false)
        for (f in listOf("link", "folder/loop", "folder/photo.jpg", "link/loop").map { File(root, it) }) same(id.filekit.app.core.Links.byPath(f), true)
    }
    check("a thousand files deep down") {
        for (i in 0 until 20) for (n in 0 until 50) make((0..i).joinToString("/") + "/$n.jpg")
        same(FolderFiles.find(listOf(File(root, "0")), true).files.size, 1000)
    }
}

private fun together() {
    class Fake(override val inputs: List<File>, val saved: Long, val stop: Boolean = false) : JobTask {
        override val kind = "fake"
        override val options = emptyMap<String, String>()
        override fun run(ctx: JobContext): JobResult {
            if (stop) throw CancelledException()
            inputs.forEachIndexed { i, f -> ctx.report(Progress(i, inputs.size, f.name, i.toFloat() / inputs.size)) }
            return JobResult(inputs.drop(1), listOf(JobError(inputs[0].name, "bad")), saved * 2, saved)
        }
    }
    fun files(vararg names: String) = names.map { File(it) }
    val first = Fake(files("a", "b", "c"), 10)
    check("tasks of several kinds run as one job") {
        val seen = mutableListOf<Progress>()
        val task = CompressAllTask(listOf(first, Fake(files("d"), 5)), emptyMap())
        same(task.inputs.map { it.name }, listOf("a", "b", "c", "d"))
        val result = task.run(JobContext(root, AtomicBoolean()) { seen += it })
        same(result.outputs.map { it.name }, listOf("b", "c"))
        same(result.errors.map { it.file }, listOf("a", "d"))
        same(result.bytesBefore to result.bytesAfter, 30L to 15L)
        same(seen.map { it.fileIndex }, listOf(0, 1, 2, 3))
        same(seen.all { it.fileCount == 4 }, true)
        same(seen.last().overall, 0.75f)
    }
    check("cancelling one stops the whole job") {
        val task = CompressAllTask(listOf(Fake(files("d"), 5, stop = true), first), emptyMap())
        same(try { task.run(JobContext(root, AtomicBoolean()) {}); false } catch (e: CancelledException) { true }, true)
    }
}

private fun renames() {
    fun rule() = Rename.Rule(start = 1, digits = 3)
    fun file(name: String, text: String = name) = File(root, name).apply { writeText(text) }
    check("new names are made like on desktop") {
        val numbered = rule().copy(name = "Holiday", number = true)
        same(Rename.newName(numbered, "IMG_4.JPG", false, 0), "Holiday 001.JPG")
        same(Rename.newName(numbered, "b.tar.gz", false, 11), "Holiday 012.tar.gz")
        same(Rename.newName(numbered, "v1.2 notes.txt", false, 0), "Holiday 001.txt")
        val edit = rule().copy(find = "IMG_", before = "Trip ", after = " (best)")
        same(Rename.newName(edit, "IMG_4.jpg", false, 0), "Trip 4 (best).jpg")
        same(Rename.newName(edit, ".profile", false, 0), "Trip .profile (best)")
        same(Rename.newName(edit, "IMG_folder.v2", true, 0), "Trip folder.v2 (best)")
        val onlyNumber = rule().copy(number = true, digits = 1, start = 9)
        same(Rename.newName(onlyNumber.copy(name = "x_"), "a.png", false, 1), "x_10.png")
        same(Rename.newName(onlyNumber, "a.png", false, 0), "a 9.png")
        same(Rename.newName(rule(), "a.png", false, 0), "a.png")
    }
    check("rename problems are shown before the start") {
        val files = listOf("2.txt", "10.txt", "1.txt").map { file(it) }
        file("Taken 003.txt", "")
        val plan = Rename.plan(files, rule().copy(name = "taken", number = true))
        same(plan.map { it.name to it.problem }, listOf("taken 001.txt" to null, "taken 002.txt" to null, "taken 003.txt" to "exists"))
        same(plan[0].file, files[2])
        same(Rename.plan(files, rule().copy(name = "same")).all { it.problem == "twice" }, true)
        for (bad in listOf(rule().copy(after = "/x"), rule().copy(find = "1"))) same(Rename.plan(files, bad)[0].problem, "invalid_name")
        same(Rename.plan(listOf(file("a.md", "")), rule().copy(name = "A"))[0].problem, null)
    }
    check("names are swapped and undone") {
        val (one, two) = file("1.txt", "one") to file("2.txt", "two")
        val done = Rename.apply(listOf(Rename.Move(one, two), Rename.Move(two, one)))
        same(one.readText() to two.readText(), "two" to "one")
        Rename.undo(done)
        same(one.readText(), "one")
        same(root.list()!!.size, 2)
    }
    check("renaming overwrites nothing and changes nothing on a problem") {
        val (a, b, other) = Triple(file("a.txt"), file("b.txt"), file("c.txt"))
        val failed = try { Rename.apply(listOf(Rename.Move(a, File(root, "d.txt")), Rename.Move(b, other))); "" } catch (e: Rename.Failed) { e.code }
        same(failed, "exists")
        same(listOf(a.exists(), b.exists(), File(root, "d.txt").exists(), other.readText()), listOf<Any>(true, true, false, "c.txt"))
        b.delete()
        same(try { Rename.apply(listOf(Rename.Move(a, File(root, "e.txt")), Rename.Move(b, File(root, "f.txt")))); false } catch (e: Rename.Failed) { true }, true)
        same(a.exists() to root.list()!!.size, true to 2)
    }
    check("numbers follow the date or the size") {
        val (big, small) = file("a.txt", "12345") to file("b.txt", "1")
        val bySize = rule().copy(number = true, order = Rename.Order.SIZE)
        same(Rename.plan(listOf(big, small), bySize).map { it.name }, listOf("b 001.txt", "a 002.txt"))
        small.setLastModified(1000)
        same(Rename.plan(listOf(big, small), bySize.copy(order = Rename.Order.DATE))[0].file, small)
    }
}

// --- OCR text layer ----------------------------------------------------------------

/** A page the way the OCR plugin sends it: invisible text only, [w] × [h], drawing compressed. */
private fun textLayer(w: Int, h: Int, words: String) = pdf(
    "<< /Type /Catalog /Pages 2 0 R >>",
    "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $w $h] /Resources << /Font << /F 5 0 R >> >> /Contents 4 0 R >>",
    stream("/Filter /FlateDecode", packed(latin("BT 3 Tr /F 24 Tf 1 0 0 1 40 ${h - 80} Tm ($words) Tj ET")) { DeflaterOutputStream(it) }),
    "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
)

/** A scanned page: one picture, maybe turned, with a crop box. */
private fun scan(rotate: Int) = pdf(
    "<< /Type /Catalog /Pages 2 0 R >>",
    "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 400 500] /CropBox [50 50 350 450] /Rotate $rotate " +
        "/Resources 5 0 R /Contents 4 0 R >>",
    stream("", latin("1 0 0 rg 60 60 100 100 re f 2 J")), // leaves a state behind on purpose
    "<< /XObject << /FkText 6 0 R >> >>",
    stream("/Type /XObject /Subtype /Form /BBox [0 0 9 9]", latin("0 0 9 9 re f")),
)

/** What pdftotext reads from [pdf], or null when it is not installed. */
private fun pdftotext(pdf: File): String? = runCatching {
    val p = ProcessBuilder("pdftotext", "-layout", pdf.path, "-").redirectErrorStream(true).start()
    val text = p.inputStream.bufferedReader().readText()
    if (p.waitFor() == 0) text else null
}.getOrNull()

private fun stopped() = check("a program that is stopped while it prints is no crash") {
    val lines = ByteArrayInputStream("one\ntwo\n".toByteArray())
    val output = object : InputStream() {
        override fun read() = lines.read().also { if (it < 0) throw java.io.InterruptedIOException("read interrupted") }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = lines.read(b, off, len)
            return if (n < 0) throw java.io.InterruptedIOException("read interrupted") else n
        }
    }
    val got = mutableListOf<String>()
    output.eachLineUntilClosed { got += it }
    same(got, listOf("one", "two"))
}

private fun viewer() = check("the viewer gets the files around the picked one") {
    val all = (0 until 500).toList()
    same(Viewer.around(all, 250, 100), (150..350).toList() to 100)
    same(Viewer.around(all, 0, 100), (0..100).toList() to 0)
    same(Viewer.around(all, 499, 100), (399..499).toList() to 100)
    same(Viewer.around(listOf(7), 0, 100), listOf(7) to 0)
}

private fun ocr() {
    fun apply(m: DoubleArray, x: Double, y: Double) = Pair(m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5])
    check("the text layer lands on the part of the page that shows, turned like it") {
        val box = doubleArrayOf(50.0, 50.0, 350.0, 450.0) // 300 × 400
        // Where the lower left and upper right corners of the picture are on the page.
        val want = mapOf(
            0 to listOf(50.0 to 50.0, 350.0 to 450.0),
            90 to listOf(350.0 to 50.0, 50.0 to 450.0),
            180 to listOf(350.0 to 450.0, 50.0 to 50.0),
            270 to listOf(50.0 to 450.0, 350.0 to 50.0),
        )
        for ((rotation, corners) in want) {
            val (w, h) = TextLayer.shown(box, rotation).let { (a, b) -> a * 4 to b * 4 } // a 288 dpi picture
            val m = TextLayer.matrix(box, rotation, w, h)
            same(rotation to apply(m, 0.0, 0.0), rotation to corners[0])
            same(rotation to apply(m, w, h), rotation to corners[1])
        }
    }
    check("pages get their text layer and keep what they had") {
        for (rotate in listOf(0, 90)) {
            val src = PdfDoc(file("scan$rotate.pdf", scan(rotate)))
            val (w, h) = if (rotate == 0) 1200 to 1600 else 1600 to 1200
            val layer = PdfDoc(file("layer$rotate.pdf", textLayer(w, h, "FILEKIT OCR CHECK")))
            val out = File(root, "out$rotate.pdf")
            PdfOps.write(out, listOf(PagePick(src, 0, overlay = layer.pages()[0])))
            val doc = PdfDoc(out)
            val page = doc.pages()[0]
            same((doc.resolve(page.dict["Rotate"]) as? P.Num)?.int ?: 0, rotate)
            val xobjects = doc.dict(doc.dict(page.dict["Resources"])!!["XObject"])!!
            same(xobjects.map.keys, setOf("FkText", "FkTextx")) // the page's own form keeps its name
            val parts = (doc.resolve(page.dict["Contents"]) as P.Arr).items.map { String(doc.decodeStream(doc.resolve(it) as P.Stream), Charsets.ISO_8859_1) }
            same(parts.size, 3)
            same(parts[0].trim(), "q")
            if (!parts[2].contains("/FkTextx Do")) throw AssertionError(parts[2])
            val form = doc.resolve(xobjects["FkTextx"]) as P.Stream
            if (!String(doc.decodeStream(form), Charsets.ISO_8859_1).contains("(FILEKIT OCR CHECK) Tj")) throw AssertionError("no text in the layer")
            pdftotext(out)?.let { if ("FILEKIT OCR CHECK" !in it) throw AssertionError("pdftotext read: $it") }
        }
    }
    // tests/ocr/run.sh: a page that tesseract really wrote, from a picture of known words.
    val real = System.getenv("FILEKIT_OCR_LAYER")
    if (real != null) check("pdftotext finds the words tesseract read, on the page") {
        val src = PdfDoc(file("scan.pdf", scan(0)))
        val out = File(root, "real.pdf")
        PdfOps.write(out, listOf(PagePick(src, 0, overlay = PdfDoc(File(real)).pages()[0])))
        val text = pdftotext(out) ?: throw AssertionError("pdftotext is not installed")
        for (word in System.getenv("FILEKIT_OCR_WORDS").orEmpty().split(' ').filter { it.isNotBlank() }) {
            if (!text.contains(word, ignoreCase = true)) throw AssertionError("'$word' not in: $text")
        }
        File(System.getenv("FILEKIT_OCR_OUT") ?: return@check).let { out.copyTo(it, overwrite = true) }
    }
}

// --- Redaction, with the rules of redact.rs in the desktop app -----------------------

private fun jpegOf(w: Int, h: Int, rgb: Int): ByteArray {
    val image = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
    for (y in 0 until h) for (x in 0 until w) image.setRGB(x, y, rgb)
    val out = ByteArrayOutputStream()
    javax.imageio.ImageIO.write(image, "jpg", out)
    return out.toByteArray()
}

/** What Android's BitmapFactory does in the app. */
private fun decodeJpeg(bytes: ByteArray): Raster? {
    val image = javax.imageio.ImageIO.read(java.io.ByteArrayInputStream(bytes)) ?: return null
    val data = ByteArray(image.width * image.height * 3)
    for (y in 0 until image.height) for (x in 0 until image.width) {
        val c = image.getRGB(x, y)
        val i = (y * image.width + x) * 3
        data[i] = (c shr 16).toByte(); data[i + 1] = (c shr 8).toByte(); data[i + 2] = c.toByte()
    }
    return Raster(image.width, image.height, 3, data)
}

private val RED_PIXELS = packed(ByteArray(300) { if (it % 3 == 0) 200.toByte() else 0 }) { DeflaterOutputStream(it) }
private val FORM = latin("BT /F1 12 Tf 50 300 Td (FormSecret) Tj ET")
private val SECRETS_CONTENT = latin(
    "BT /F1 20 Tf 50 700 Td (Public SECRET words) Tj ET\n" +
        "BT /F1 12 Tf 50 650 Td [(Keep) -250 (this)] TJ ET\n" +
        "q 100 0 0 100 50 400 cm /Im1 Do Q\n" +
        "0 0 1 rg 300 400 100 100 re f\n" +
        "q 1 0 0 1 0 0 cm /Fm1 Do Q\n" +
        "q 100 0 0 100 400 550 cm /Jp Do Q\n" +
        "q 40 0 0 10 50 100 cm BI /W 4 /H 1 /CS /G /BPC 8 ID ",
) + ByteArray(4) { 0xAA.toByte() } + latin("\nEI Q\n")

/** The page of redact.rs's test: text, a picture, a square, a form with text, a photo and an inline picture. */
private fun secrets(): ByteArray {
    val jpeg = jpegOf(20, 20, 0x2040E0)
    return pdf(
        "<< /Type /Catalog /Pages 2 0 R /AcroForm << /Fields [9 0 R] >> >>",
        "<< /Type /Pages /Kids [3 0 R] /Count 1 /MediaBox [0 0 600 800] >>",
        "<< /Type /Page /Parent 2 0 R /Contents 7 0 R /Annots [8 0 R 9 0 R] /Resources << /Font << /F1 4 0 R >> /XObject << /Im1 5 0 R /Fm1 6 0 R /Jp 10 0 R >> >> >>",
        "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        stream("/Type /XObject /Subtype /Image /Width 10 /Height 10 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /FlateDecode", RED_PIXELS),
        stream("/Type /XObject /Subtype /Form /BBox [0 0 600 800] /Resources << /Font << /F1 4 0 R >> >>", FORM),
        stream("", SECRETS_CONTENT),
        "<< /Type /Annot /Subtype /Link /Rect [110 695 200 720] >>",
        "<< /Type /Annot /Subtype /Widget /Rect [500 50 550 80] /T (kept) >>",
        stream("/Type /XObject /Subtype /Image /Width 20 /Height 20 /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode", jpeg),
    )
}

/** Every stream in a file, inflated where it can be. */
private fun allStreams(f: File): List<ByteArray> {
    val text = String(f.readBytes(), Charsets.ISO_8859_1)
    val out = ArrayList<ByteArray>()
    var at = 0
    while (true) {
        val start = text.indexOf("stream\n", at).takeIf { it >= 0 } ?: break
        val end = text.indexOf("\nendstream", start)
        val data = latin(text.substring(start + 7, end))
        out += runCatching { java.util.zip.InflaterInputStream(data.inputStream()).readBytes() }.getOrDefault(data)
        at = end + 10
    }
    return out
}

private fun hex(s: String) = s.toByteArray().joinToString("") { "%02X".format(it) }

private fun redaction() {
    check("redaction takes away text, pictures and shapes") {
        val source = PdfDoc(file("secrets.pdf", secrets()))
        same(PdfRedact.readGlyphs(source, source.pages()[0]).joinToString("") { it.text }, "Public SECRET wordsKeepthisFormSecret")
        fun box(x0: Double, y0: Double, x1: Double, y1: Double, page: Int = 1) =
            RedactBox(page, x0 / 600, 1 - y1 / 800, (x1 - x0) / 600, (y1 - y0) / 800)
        val boxes = listOf(box(50.0, 400.0, 100.0, 500.0), box(290.0, 390.0, 410.0, 510.0, 0), box(400.0, 550.0, 450.0, 650.0), box(40.0, 90.0, 100.0, 120.0))
        val out = File(root, "redacted.pdf")
        val count = PdfRedact.write(source, out, Redaction(boxes, listOf("secret", "FORMSECRET")), ::decodeJpeg)
        same(count > 4, true)
        val doc = PdfDoc(out)
        val page = doc.pages()[0]
        same(PdfRedact.readGlyphs(doc, page).joinToString("") { it.text }, "Public  wordsKeepthis")
        for (data in allStreams(out)) {
            val t = String(data, Charsets.ISO_8859_1)
            for (word in listOf("SECRET", "FormSecret", "Secret")) {
                if (word in t || hex(word) in t.uppercase()) throw AssertionError("$word is still in the file")
            }
            if ("300 400 100 100 re" in t) throw AssertionError("the square is still there")
        }
        val objects = doc.dict(doc.dict(page.dict["Resources"])!!["XObject"])!!
        same(objects.map.keys.any { it in setOf("Im1", "Fm1", "Jp") }, false)
        val images = objects.map.values.map { doc.resolve(it) as P.Stream }.filter { doc.name(it.dict["Subtype"]) == "Image" }
        same(images.size, 2)
        val red = images.first { doc.num(it.dict["Width"]) == 10.0 }
        val pixels = doc.decodeStream(red)
        for (y in 0 until 10) for (x in 0 until 10) {
            val p = (0..2).map { pixels[(y * 10 + x) * 3 + it].toInt() and 0xFF }
            same(p, if (x < 5) listOf(0, 0, 0) else listOf(200, 0, 0))
        }
        val photo = doc.decodeStream(images.first { doc.num(it.dict["Width"]) == 20.0 })
        same((0..2).map { photo[(5 * 20 + 3) * 3 + it].toInt() and 0xFF }, listOf(0, 0, 0))
        same((photo[(5 * 20 + 15) * 3 + 2].toInt() and 0xFF) > 150, true)
        val content = String(TextLayer.contents(doc, page.dict), Charsets.ISO_8859_1)
        same("ID \u0000\u0000\u0000\u0000\nEI" in content, true)
        same(annots(doc, 0).map { (it["T"] as? P.Str)?.raw }, listOf("(kept)"))
        same((doc.dict(doc.dict(doc.rootRef)!!["AcroForm"])!!["Fields"] as P.Arr).items.size, 1)
    }
    check("redaction without anything found writes nothing") {
        val out = File(root, "none.pdf")
        same(PdfRedact.write(PdfDoc(file("secrets.pdf", secrets())), out, Redaction(words = listOf("nowhere"))), 0)
        same(out.exists(), false)
    }
    check("a photo that cannot be read goes whole") {
        val out = File(root, "nojpeg.pdf")
        PdfRedact.write(PdfDoc(file("secrets.pdf", secrets())), out, Redaction(listOf(RedactBox(1, 400.0 / 600, 150.0 / 800, 0.05, 0.05))))
        val doc = PdfDoc(out)
        val content = String(TextLayer.contents(doc, doc.pages()[0].dict), Charsets.ISO_8859_1)
        same("/Jp Do" in content, false)
        same("/Im1 Do" in content, true)
    }
    check("words are found across spaces and lines") {
        fun glyph(t: String, x: Double, y: Double) =
            id.filekit.app.core.pdf.Glyph(t, id.filekit.app.core.pdf.Rect(x, y - 2, x + 6, y + 8), x to y, x + 6 to y, 10.0)
        val glyphs = "Hello".mapIndexed { i, c -> glyph(c.toString(), 6.0 * i, 100.0) } +
            "World".mapIndexed { i, c -> glyph(c.toString(), 40 + 6.0 * i, 100.0) } +
            "Again".mapIndexed { i, c -> glyph(c.toString(), 6.0 * i, 80.0) }
        same(PdfRedact.pageText(glyphs).first, "hello world again")
        same(PdfRedact.find(glyphs, listOf("o w")).size, 2)
        same(PdfRedact.find(glyphs, listOf("world again")), listOf(
            id.filekit.app.core.pdf.Rect(40.0, 98.0, 70.0, 108.0), id.filekit.app.core.pdf.Rect(0.0, 78.0, 30.0, 88.0)))
        same(PdfRedact.find(glyphs, listOf("helloworld")).isEmpty(), true)
        same(Redaction(words = listOf("  Two   Words ", "", "two words")).terms(), listOf("two words"))
    }
    check("ToUnicode maps and glyph names") {
        val map = PdfRedact.toUnicode(latin("1 begincodespacerange <0000> <FFFF> endcodespacerange\n2 beginbfchar <0003> <0020> <0011> <00660069> endbfchar\n" +
            "1 beginbfrange <0041> <0043> <0061> endbfrange 1 beginbfrange <0050> <0051> [<0058> <D83DDE00>] endbfrange"))
        same(listOf(map[3], map[0x11], map[0x42], map[0x43], map[0x50], map[0x51]), listOf(" ", "fi", "b", "c", "X", "😀"))
        same(listOf("uni0041", "u1F600", "a.sc", "seven", "eacute").map { PdfRedact.glyphText(it) }, listOf("A", "😀", "a", "7", null))
    }
    check("boxes follow a turned page") {
        val view = PdfStamp.layoutView(0.0, 0.0, 600.0, 800.0, 90.0)
        val boxes = listOf(RedactBox(0, 0.0, 0.0, 0.5, 0.25), RedactBox(2, 0.0, 0.0, 1.0, 1.0))
        same(PdfRedact.boxAreas(boxes, 0, view), listOf(id.filekit.app.core.pdf.Rect(0.0, 0.0, 150.0, 400.0)))
        same(PdfRedact.boxAreas(boxes, 1, view).size, 2)
        val row = byteArrayOf(-1, -1)
        PdfRedact.setSample(row, 0, 1, 1, 0)
        PdfRedact.setSample(row, 0, 3, 4, 0)
        same(row.map { it.toInt() and 0xFF }, listOf(0xBF, 0xF0))
    }
    check("a signature on the last page, as in stamp.rs") {
        val cross = listOf(listOf(0.0 to 0.0, 100.0 to 50.0), listOf(0.0 to 50.0, 100.0 to 0.0))
        val (count, doc) = stamped(Stamp.Signature(cross, width = 40.0, margin = 10.0))
        same(count, 1)
        same(drawn(doc)[0], "")
        same(drawn(doc)[1].endsWith("Q\nq 1 0 0 1 0 0 cm 0 0 0 RG 0.5 w 1 J 1 j\n250 30 m 290 10 l\n250 10 m 290 30 l\nS Q\n"), true)
        same(annots(doc, 1).size, 1)
        same(stamped(Stamp.Signature(cross, pages = "1-2")).first, 2)
        same(PdfStamp.signatureBounds(listOf(listOf(3.0 to 3.0))), null)
    }
    check("a picture watermark in the middle") {
        val pixels = IntArray(200) { 0xFF0000FF.toInt() }
        val (count, doc) = stamped(Stamp.Picture(pixels, 20, 10, width = 0.5, opacity = 1.0, angle = 0.0))
        same(count, 2)
        same("/FKStamp gs 1 0 0 1 150 150 cm 150 0 0 75 -75 -37.5 cm /FKStamp Do Q" in drawn(doc)[0], true)
        val objects = doc.dict(doc.dict(doc.pages()[0].dict["Resources"])!!["XObject"])!!
        val image = doc.resolve(objects["FKStamp"]) as P.Stream
        same(doc.num(image.dict["Width"]), 20.0)
        same(image.dict["SMask"], null)
        same(objects.map.keys, setOf("M", "I", "FKStamp"))
        pixels[0] = 0
        val (_, clear) = stamped(Stamp.Picture(pixels, 20, 10))
        val see = clear.resolve(clear.dict(clear.dict(clear.pages()[0].dict["Resources"])!!["XObject"])!!["FKStamp"]) as P.Stream
        same(clear.resolve(see.dict["SMask"]) is P.Stream, true)
    }
}

// --- Document scanner (spec/SCANNER.md); scan.rs checks the same pictures and numbers. ---

/** The page of the scanner checks: corners in pixels of a 400 × 300 picture. */
private val PAGE = listOf(Pt(80.0, 40.0), Pt(330.0, 60.0), Pt(310.0, 270.0), Pt(60.0, 250.0))

/** A grey (60) picture with a white page whose corners are [page] × [scale]. */
private fun pagePicture(width: Int, height: Int, scale: Double, page: List<Pt> = PAGE): IntArray {
    val quad = page.map { Pt(it.x * scale, it.y * scale) }
    fun inside(x: Double, y: Double) = quad.indices.all { i ->
        val a = quad[i]
        val b = quad[(i + 1) % 4]
        (b.x - a.x) * (y - a.y) - (b.y - a.y) * (x - a.x) >= 0
    }
    return IntArray(width * height) { p ->
        val g = if (inside(p % width + 0.5, p / width + 0.5)) 255 else 60
        (0xFF shl 24) or (g shl 16) or (g shl 8) or g
    }
}

private fun near(got: List<Pt>, want: List<Pt>, within: Double) {
    for (i in 0 until 4) {
        if (kotlin.math.abs(got[i].x - want[i].x) > within || kotlin.math.abs(got[i].y - want[i].y) > within) {
            throw AssertionError("corner $i: got $got, want $want")
        }
    }
}

private fun scanner() {
    val want = PAGE.map { Pt(it.x / 400, it.y / 300) }
    check("the scanner finds the corners of a page") {
        near(DocScan.corners(pagePicture(400, 300, 1.0), 400, 300), want, 0.02)
    }
    check("the scanner finds the page in a large picture after making it small") {
        val big = pagePicture(1600, 1200, 4.0)
        val (small, w, h) = DocScan.shrink(big, 1600, 1200)
        same(w to h, 256 to 192)
        near(DocScan.corners(small, w, h), want, 0.02)
    }
    check("the scanner uses the whole picture when no page stands out") {
        val white = IntArray(200 * 100) { -1 }
        same(DocScan.corners(white, 200, 100), DocScan.WHOLE)
        // A page that is too small (under 15 %).
        val tiny = pagePicture(400, 300, 0.3)
        same(DocScan.corners(tiny, 400, 300), DocScan.WHOLE)
    }
    check("the size of the straightened page") {
        same(DocScan.pageSize(want, 400, 300), 251 to 211)
        same(DocScan.pageSize(DocScan.WHOLE, 8000, 6000), 4000 to 3000)
        same(DocScan.smallSize(100, 50), 100 to 50)
        same(DocScan.smallSize(1000, 3000), 85 to 256)
    }
    check("crossed corners are not a page") {
        if (!DocScan.convex(want)) throw AssertionError("the page is convex")
        if (DocScan.convex(listOf(want[0], want[2], want[1], want[3]))) throw AssertionError("a bow tie is not")
        same(DocScan.area(DocScan.WHOLE), 1.0)
    }
    check("Otsu splits two greys between them") {
        val t = DocScan.otsu(IntArray(100) { if (it < 30) 40 else 200 })
        if (t < 40 || t >= 200) throw AssertionError("threshold $t")
    }
    check("black and white keeps text in a shadow") {
        // Light falls from the left: 230 on the left to 110 on the right; text is 50 darker.
        val w = 320
        val h = 120
        val grey = IntArray(w * h) { p ->
            val x = p % w
            val y = p / w
            val light = 230 - 120 * x / w
            if (y in 50..60 && x % 40 in 10..25) light - 50 else light
        }
        val bw = DocScan.blackWhite(grey, w, h)
        same(bw[55 * w + 15], 0) // text in the light
        same(bw[55 * w + 295], 0) // text in the shadow
        same(bw[10 * w + 5], 255) // paper in the light
        same(bw[10 * w + 315], 255) // paper in the shadow, darker than the text in the light
        same(bw.count { it == 0 }, 8 * 16 * 11)
    }
    check("black and white in place gives the same as with sums of rectangles") {
        val random = java.util.Random(39)
        val w = 97
        val h = 61
        val grey = IntArray(w * h) { random.nextInt(256) }
        val r = DocScan.radius(w, h)
        val want = IntArray(w * h) { p ->
            val x = p % w
            val y = p / w
            var sum = 0L
            var count = 0L
            for (yy in maxOf(0, y - r) until minOf(h, y + r + 1)) for (xx in maxOf(0, x - r) until minOf(w, x + r + 1)) { sum += grey[yy * w + xx]; count++ }
            if (grey[p] * count * 10 < sum * 9) 0 else 255
        }
        same(DocScan.blackWhite(grey, w, h).toList(), want.toList())
    }
    check("names of scans") {
        val at = java.util.Calendar.getInstance().apply { set(2026, 11, 22, 9, 5) }
        same(DocScan.cameraName(at), "Scan 2026-12-22 09.05")
        same(DocScan.picturesName(File("/x/IMG_0001.jpeg")), "IMG_0001 (scan)")
    }
}

/** The same numbers as frames.rs on the desktop (#41). */
private fun frames() {
    fun refused(kind: Class<*>, body: () -> Unit) {
        try { body() } catch (e: Throwable) { if (kind.isInstance(e)) return; throw e }
        throw AssertionError("not refused")
    }
    val s = 1_000_000L
    check("frames every 2.5 seconds") {
        same(FramePlan.times(FramePick.EVERY, 2_500_000, 0, 0, 0, 10 * s, 25.0), listOf(0L, 2_500_000, 5_000_000, 7_500_000))
        // ffmpeg on the desktop takes 0, 1, 2 and 3 of a clip of 4 seconds.
        same(FramePlan.times(FramePick.EVERY, s, 0, 0, 0, 4 * s, 25.0).size, 4)
        refused(FramesTooMany::class.java) { FramePlan.times(FramePick.EVERY, 1000, 0, 0, 0, 3600 * s, 25.0) }
    }
    check("frames spread evenly") {
        same(FramePlan.times(FramePick.COUNT, 0, 4, 0, 0, 8 * s, 25.0), listOf(s, 3 * s, 5 * s, 7 * s))
        refused(FramesNoLength::class.java) { FramePlan.times(FramePick.COUNT, 0, 4, 0, 0, 0, 25.0) }
    }
    check("every frame of a part") {
        val part = FramePlan.times(FramePick.RANGE, 0, 0, s, 3 * s, 10 * s, 25.0)
        same(part.size, 50)
        same(part.first() to part.last(), s to s + 49 * 40_000L)
        same(FramePlan.times(FramePick.RANGE, 0, 0, s, 60 * s, 2 * s, 25.0).size, 25) // past the end is the end
        same(FramePlan.times(FramePick.RANGE, 0, 0, s, 1_400_000, 4 * s, 25.0).size, 10)
        refused(FramesBadRange::class.java) { FramePlan.times(FramePick.RANGE, 0, 0, 5 * s, 3 * s, 10 * s, 25.0) }
        refused(FramesBadRange::class.java) { FramePlan.times(FramePick.RANGE, 0, 0, 10 * s, 0, 10 * s, 25.0) }
        refused(FramesTooMany::class.java) { FramePlan.times(FramePick.RANGE, 0, 0, 0, 3600 * s, 7200 * s, 60.0) }
    }
    check("frame names sort in order") {
        same(FramePlan.frameName("clip", 7, 12, FrameFormat.PNG), "clip 0007.png")
        same(FramePlan.frameName("a b", 12, 10_000, FrameFormat.JPG), "a b 00012.jpg")
    }
    check("slideshow pictures fit or fill") {
        same(FramePlan.box(400, 100, 200, 200, cover = false), Box(0, 75, 200, 50))
        same(FramePlan.box(400, 100, 200, 200, cover = true), Box(-300, 0, 800, 200))
        same(FramePlan.framesPerSlide(3.0), 75)
        same(FramePlan.framesPerSlide(0.01), 1)
    }
}

// --- QR codes and barcodes (spec/CODES.md); codes.rs checks the same contents. ---

/** What zbarimg (ZBar, a reader that shares no code with ZXing) reads in [file], or null without it. */
private fun zbar(file: File): List<String>? {
    val found = runCatching { ProcessBuilder("zbarimg", "--quiet", "--raw", "-Sdisable", "-Sqrcode.enable", "-Sean13.enable", "-Sean8.enable",
        "-Supca.enable", "-Scode128.enable", "-Scode39.enable", file.path).redirectErrorStream(false).start() }.getOrNull()
        ?: return if (System.getenv("CI") != null) throw AssertionError("zbarimg is needed in CI") else null
    val text = found.inputStream.readBytes().toString(Charsets.UTF_8)
    found.waitFor()
    return text.split("\n").filter { it.isNotEmpty() }
}

/** Runs a program; false when it is not there (and not in CI). */
private fun run(vararg command: String): Boolean {
    val process = runCatching { ProcessBuilder(*command).redirectErrorStream(true).start() }.getOrNull()
        ?: if (System.getenv("CI") != null) throw AssertionError("${command[0]} is needed in CI") else return false
    process.inputStream.readBytes()
    if (process.waitFor() != 0) throw AssertionError("${command.joinToString(" ")} failed")
    return true
}

private fun png(modules: id.filekit.app.core.codes.Modules, scale: Int, dark: Int = 0xFF000000.toInt(), light: Int = -1): File {
    val w = modules.width * scale
    val h = modules.height * scale
    val image = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
    image.setRGB(0, 0, w, h, Codes.pixels(modules, scale, dark, light), 0, w)
    return File(root, "code-${System.nanoTime()}.png").also { javax.imageio.ImageIO.write(image, "png", it) }
}

/** The contents of the checks, as in codes.rs: (format, what is typed, what the code holds). */
private val SAMPLES = listOf(
    Triple(CodeFormat.QR, "FileKit — offline, Ünïcode ✓", "FileKit — offline, Ünïcode ✓"),
    Triple(CodeFormat.EAN13, "590123412345", "5901234123457"),
    Triple(CodeFormat.EAN8, "9638507", "96385074"),
    Triple(CodeFormat.UPCA, "03600029145", "036000291452"),
    Triple(CodeFormat.CODE128, "FileKit-128 x/y", "FileKit-128 x/y"),
    Triple(CodeFormat.CODE39, "FILEKIT-39", "FILEKIT-39"),
)

private fun codes() {
    check("check digits of EAN-13, EAN-8 and UPC-A") {
        same(Codes.checkDigit("590123412345"), 7)
        same(Codes.checkDigit("9638507"), 4)
        same(Codes.checkDigit("03600029145"), 2)
        same(Codes.checkDigit("400638133393"), 1)
    }
    check("wrong input is explained") {
        fun problem(text: String, format: CodeFormat) = try { Codes.prepare(text, format); "none" } catch (e: CodeProblem) { "${e.code} ${e.detail}".trim() }
        same(problem("12345", CodeFormat.EAN13), "length 12")
        same(problem("5901234123458", CodeFormat.EAN13), "check 7")
        same(problem("59012341234a", CodeFormat.EAN13), "digits")
        same(problem("filekit", CodeFormat.CODE39), "chars f")
        same(problem("café", CodeFormat.CODE128), "chars é")
        same(problem("", CodeFormat.QR), "empty")
        same(problem("x".repeat(81), CodeFormat.CODE128), "too_long 80")
        same(problem("5901234123457", CodeFormat.EAN13), "none")
    }
    for ((format, typed, held) in SAMPLES) check("${format.id} is read back by ZXing and by ZBar") {
        val modules = Codes.modules(typed, format, Ecc.Q)
        same(Codes.readArgb(Codes.pixels(modules, 4, 0xFF000000.toInt(), -1), modules.width * 4, modules.height * 4), listOf(Found(format.id, held)))
        val read = zbar(png(modules, 4)) ?: return@check
        // ZBar reports UPC-A as EAN-13 with a 0 in front.
        same(read.map { it.removePrefix("0").takeIf { _ -> format == CodeFormat.UPCA } ?: it }, listOf(if (format == CodeFormat.UPCA) held.removePrefix("0") else held))
    }
    check("SVG and PDF codes are read back by ZBar") {
        val modules = Codes.modules("https://github.com/muhammadzaini213/Portable-FileKit", CodeFormat.QR, Ecc.H)
        val svg = File(root, "code.svg").apply { writeText(Codes.svg(modules, 600, 0xFF1B3A6B.toInt(), 0xFFFFF6C2.toInt())) }
        val pdf = File(root, "code.pdf").apply { writeBytes(Codes.pdf(modules, 600, 0xFF000000.toInt(), -1)) }
        if (!run("rsvg-convert", "-o", "$root/svg.png", svg.path)) return@check
        same(zbar(File(root, "svg.png")), listOf("https://github.com/muhammadzaini213/Portable-FileKit"))
        if (!run("pdftoppm", "-r", "300", "-png", "-singlefile", pdf.path, "$root/pdf")) return@check
        same(zbar(File(root, "pdf.png")), listOf("https://github.com/muhammadzaini213/Portable-FileKit"))
        val bars = Codes.modules("590123412345", CodeFormat.EAN13)
        val barsPdf = File(root, "bars.pdf").apply { writeBytes(Codes.pdf(bars, 600, 0xFF000000.toInt(), -1)) }
        run("pdftoppm", "-r", "300", "-png", "-singlefile", barsPdf.path, "$root/bars")
        same(zbar(File(root, "bars.png")), listOf("5901234123457"))
    }
    check("two codes in one picture are both found") {
        val a = Codes.modules("first", CodeFormat.QR)
        val b = Codes.modules("590123412345", CodeFormat.EAN13)
        val scale = 4
        val w = (a.width + b.width) * scale
        val h = maxOf(a.height, b.height) * scale
        val pa = Codes.pixels(a, scale, 0xFF000000.toInt(), -1)
        val pb = Codes.pixels(b, scale, 0xFF000000.toInt(), -1)
        val all = IntArray(w * h) { -1 }
        for (y in 0 until a.height * scale) System.arraycopy(pa, y * a.width * scale, all, y * w, a.width * scale)
        for (y in 0 until b.height * scale) System.arraycopy(pb, y * b.width * scale, all, y * w + a.width * scale, b.width * scale)
        same(Codes.readArgb(all, w, h).toSet(), setOf(Found("qr", "first"), Found("ean13", "5901234123457")))
    }
    check("contents are made and read back") {
        val wifi = Codes.wifi("Home; 5G", "pa:ss\\word", "WPA", hidden = true)
        same(wifi, "WIFI:T:WPA;S:Home\\; 5G;P:pa\\:ss\\\\word;H:true;;")
        same(Codes.classify(wifi), Content.Wifi("Home; 5G", "pa:ss\\word", "WPA", true))
        same(Codes.classify(Codes.wifi("Open", "", "WPA", false)), Content.Wifi("Open", "", "nopass", false))
        val card = Codes.contact("Siti, Rahma", "+62 812 3456", "siti@example.com", "FileKit")
        same(Codes.classify(card), Content.Contact("Siti, Rahma", listOf("+62 812 3456"), listOf("siti@example.com"), "FileKit"))
        same(Codes.classify("MECARD:N:Rahma,Siti;TEL:0812;EMAIL:s@x.id;;"), Content.Contact("Siti Rahma", listOf("0812"), listOf("s@x.id"), ""))
        val mail = Codes.email("a@b.id", "Hi & bye", "Line 1\nLine 2")
        same(mail, "mailto:a@b.id?subject=Hi%20%26%20bye&body=Line%201%0ALine%202")
        same(Codes.classify(mail), Content.Email("a@b.id", "Hi & bye", "Line 1\nLine 2"))
        same(Codes.phone("+62 812-3456"), "tel:+628123456")
        same(Codes.classify("tel:+628123456"), Content.Phone("+628123456"))
        same(Codes.link("example.com/a"), "https://example.com/a")
        same(Codes.link("ftp://x"), "ftp://x")
        same(Codes.classify("HTTPS://Example.com"), Content.Link("HTTPS://Example.com"))
        same(Codes.classify("javascript:alert(1)"), Content.Text("javascript:alert(1)"))
    }
    check("lists, one per line or CSV") {
        same(Codes.list("a\n\n b \r\nc", csv = false), listOf("" to "a", "" to "b", "" to "c"))
        same(Codes.list("name,content\nShop,\"https://x.id/?a=1,2\"\n\"Say \"\"hi\"\"\",hello, world\nlonely", csv = true),
            listOf("Shop" to "https://x.id/?a=1,2", "Say \"hi\"" to "hello, world", "" to "lonely"))
        same(Codes.fileName("", "https://example.com/a?b"), "example.com a b")
        same(Codes.fileName("Shop: 1/2", "x"), "Shop 1 2")
        same(Codes.fileName("", "///"), "code")
    }
    check("colours that are hard to scan") {
        same(Codes.contrast(0xFF000000.toInt(), -1).toInt(), 21)
        same(Codes.hardToScan(0xFF000000.toInt(), -1), false)
        same(Codes.hardToScan(0xFFFED001.toInt(), -1), true) // gold on white
        same(Codes.hardToScan(-1, 0xFF000000.toInt()), true) // light on dark
        same(Codes.hardToScan(0xFF1B3A6B.toInt(), 0xFFFFF6C2.toInt()), false)
    }
}

private fun transfer() {
    fun problem(body: () -> Unit) = try { body(); "none" } catch (e: TransferException) { e.code }
    check("transfer: names from the other device stay in the folder") {
        same(Incoming.path("a/b c.txt"), listOf("a", "b c.txt"))
        same(Incoming.path("a\\b.txt"), listOf("a", "b.txt"))
        same(Incoming.path("x:y?.txt"), listOf("x_y_.txt"))
        same(Incoming.path("cute\u202Egpj.exe"), listOf("cute_gpj.exe"))
        same(Incoming.path("C:/x"), listOf("C_", "x"))
        same(Incoming.path("dots.. "), listOf("dots"))
        for (bad in listOf("", "/", ".", "/etc/x", "../x", "a/../../x", "a\u0000b", "a/".repeat(40) + "b", "x".repeat(300)))
            same(bad to problem { Incoming.path(bad) }, bad to "bad_name")
    }
    val dir = java.nio.file.Files.createTempDirectory("filekit-transfer").toFile()
    check("transfer: nothing is overwritten, broken files are dropped") {
        java.io.File(dir, "a.txt").writeText("mine")
        java.io.File(dir, "photos").mkdir()
        java.io.File(dir, "photos/1.txt").writeText("mine")
        val into = Incoming(dir, room = { 1L shl 40 }, ask = { true })
        val paths = listOf("a.txt", "photos/1.txt", "photos/in/2.txt", "photos/in/2.txt", "broken.txt", "gone/3.txt")
        same(into.accept(Offer("x", paths.map { Item(it, 3) })), true)
        for (i in paths.indices) {
            into.create(i).use { it.write("new".toByteArray()) }
            same(dir.walk().any { it.isFile && it.readText() == "new" && it.name == paths[i].substringAfterLast('/') && i == 0 }, false)
            into.finish(i, i < 4)
        }
        into.tidy()
        val found = dir.walk().filter { it.isFile }.map { it.relativeTo(dir).path to it.readText() }.toList().sortedBy { it.first }
        same(found, listOf("a (2).txt" to "new", "a.txt" to "mine", "photos (2)/1.txt" to "new", "photos (2)/in/2 (2).txt" to "new",
            "photos (2)/in/2.txt" to "new", "photos/1.txt" to "mine"))
        same(java.io.File(dir, "gone").exists(), false)
        same(into.results.map { it.name }, listOf("a (2).txt", "photos (2)"))
    }
    check("transfer: no room, no yes") {
        val offer = Offer("x", listOf(Item("a", 1000)))
        same(problem { Incoming(dir, room = { 900 }, ask = { true }).accept(offer) }, "no_space")
        same(Incoming(dir, room = { 1L shl 40 }, ask = { false }).accept(offer), false)
        same(Incoming.shown("Pi\u202Exel\n9"), "Pixel9")
    }
    check("transfer: folders are sent with what is in them, links are not") {
        java.nio.file.Files.createSymbolicLink(java.io.File(dir, "photos/link").toPath(), java.io.File("/etc/passwd").toPath())
        java.io.File(dir, "photos/empty").mkdir()
        val out = Outgoing("x", listOf(java.io.File(dir, "photos"), java.io.File(dir, "a.txt"))) {}
        same(out.offer.items.map { it.path to it.size }, listOf("photos/1.txt" to 4L, "a.txt" to 4L))
        same(out.open(1).use { it.readBytes().decodeToString() }, "mine")
        same(problem { Outgoing("x", listOf(java.io.File(dir, "photos/empty"))) {} }, "nothing_to_send")
    }
    dir.deleteRecursively()
}

/** Links and chapters: on page 1 a contents page, on the others what is unusual. */
private fun book(outline: Array<String>, vararg annots: String, page: String = "/MediaBox [0 0 200 400]"): PdfNav {
    val first = 6 + annots.size
    return PdfNav(file("nav.pdf", pdf(
        "<< /Type /Catalog /Pages 2 0 R /Dests << /old [5 0 R /Fit] >> /Names << /Dests << /Names [(new) << /D [4 0 R /XYZ 0 0 0] >>] >> >>" +
            (if (outline.isEmpty()) "" else " /Outlines << /First $first 0 R >>") + " >>",
        "<< /Type /Pages /Kids [3 0 R 4 0 R 5 0 R] /Count 3 >>",
        "<< /Type /Page /Parent 2 0 R $page /Annots [${annots.indices.joinToString(" ") { "${6 + it} 0 R" }}] >>",
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 400] >>",
        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 400] >>",
        *annots, *outline.map { it.replace(Regex("#(\\d+)")) { m -> "${first + m.groupValues[1].toInt()} 0 R" } }.toTypedArray(),
    )))
}

fun ways() {
    fun link(rest: String, rect: String = "[20 40 120 60]") = "<< /Subtype /Link /Rect $rect $rest >>"
    fun sides(l: PdfLink) = listOf(l.left, l.top, l.right, l.bottom).map { Math.round(it * 1000) / 1000.0 }
    check("pdf links: each way to name a page, and nothing else") {
        val nav = book(emptyArray(),
            link("/Dest [4 0 R /Fit]"), link("/A << /S /GoTo /D [5 0 R /XYZ 0 0 0] >>"), link("/Dest /old"), link("/Dest (new)"), link("/A << /S /GoTo /D (new) >>"), link("/Dest [2 /Fit]"),
            link("/A << /S /URI /URI (https://example.com) >>"), link("/A << /S /GoToR /F (b.pdf) /D [1 /Fit] >>"), link("/Dest (unknown)"), link("/Dest [99 0 R /Fit]"), link("/Dest [77 /Fit]"),
            link("/Dest [3 0 R /Fit]"), link("/F 2 /Dest [4 0 R /Fit]"), link("/Dest [4 0 R /Fit]", "[1 2 3]"), "<< /Subtype /Text /Rect [0 0 9 9] /Dest [4 0 R /Fit] >>", "(no link)")
        same(nav.pageCount, 3)
        same(nav.links(0).map { it.to }, listOf(1, 2, 2, 1, 1, 2))
        same(listOf(nav.links(1), nav.links(9), nav.links(-1)).map { it.size }, listOf(0, 0, 0))
        same(PdfNav(file("in.pdf", SAMPLE)).let { n -> n.links(0).map { it.to } to n.chapters() }, listOf(1) to listOf(PdfChapter("Chapter", 1, 0)))
    }
    check("pdf links: where they are on the page as it is shown") {
        fun of(page: String, rect: String = "[20 40 120 60]") = sides(book(emptyArray(), link("/Dest [4 0 R /Fit]", rect), page = page).links(0).single())
        same(of("/MediaBox [0 0 200 400]"), listOf(0.1, 0.85, 0.6, 0.9))
        same(of("/MediaBox [0 0 200 400]", "[120 60 20 40]"), listOf(0.1, 0.85, 0.6, 0.9))
        same(of("/MediaBox [0 0 200 400] /Rotate 90"), listOf(0.1, 0.1, 0.15, 0.6))
        same(of("/MediaBox [0 0 200 400] /Rotate 180"), listOf(0.4, 0.1, 0.9, 0.15))
        same(of("/MediaBox [0 0 200 400] /Rotate -90"), listOf(0.85, 0.4, 0.9, 0.9))
        same(of("/MediaBox [0 0 200 400] /CropBox [20 40 120 240]"), listOf(0.0, 0.9, 1.0, 1.0))
    }
    check("pdf links: the one under the finger, or the nearest") {
        val lines = listOf(PdfLink(0.1, 0.1, 0.9, 0.12, 1), PdfLink(0.1, 0.13, 0.9, 0.15, 2), PdfLink(0.1, 0.13, 0.9, 0.15, 3))
        fun at(x: Double, y: Double) = PdfNav.at(lines, x, y, 0.02, 0.01)?.to
        same(listOf(at(0.5, 0.11), at(0.89, 0.123), at(0.5, 0.14), at(0.5, 0.155), at(0.5, 0.2), at(0.93, 0.11), at(0.0, 0.0)), listOf(1, 1, 3, 3, null, null, null))
        same(PdfNav.at(emptyList(), 0.5, 0.5, 0.1, 0.1), null)
    }
    check("pdf chapters: in order, with parts, odd names and circles") {
        val nav = book(arrayOf(
            "<< /Title (Part \\(I\\)) /First #1 /Next #3 >>",
            "<< /Title <FEFF00C4002000200062000D> /Dest (new) /Next #2 >>",
            "<< /Title (What\\220s \\205 new) /A << /S /GoTo /D /old >> /Next #1 >>",
            "<< /Title (   ) /First #4 /Next #5 >>",
            "<< /Title (Below no name) /Dest [3 0 R /Fit] >>",
            "<< /Title (Leads nowhere) /Next #6 >>",
            "<< /Title (The end) /Dest [5 0 R /Fit] /First #0 /Next #99 >>",
        ))
        same(nav.chapters(), listOf(PdfChapter("Part (I)", 1, 0), PdfChapter("Ä b", 1, 1), PdfChapter("What’s – new", 2, 1), PdfChapter("Below no name", 0, 1), PdfChapter("The end", 2, 0)))
        same(nav.chapters { true }.size, 0)
        same(book(emptyArray()).chapters().size, 0)
    }
}

fun books() {
    val dir = java.nio.file.Files.createTempDirectory("books").toFile()
    val books = Books(java.io.File(dir, "data"))
    val phone = java.io.File(dir, "phone").apply { mkdirs() }
    fun pdf(name: String, fill: Int, size: Int = 300_000) = java.io.File(phone, name).apply { parentFile.mkdirs(); writeBytes(ByteArray(size) { (it * fill).toByte() }) }
    check("books: known by their content, not their name") {
        val a = pdf("a.pdf", 3)
        val id = Books.idOf(a)
        same(Books.idOf(a.copyTo(java.io.File(phone, "copy.pdf"))), id)
        same(Books.idOf(pdf("b.pdf", 5)) == id, false)
        same(Books.idOf(pdf("c.pdf", 3, 300_001)) == id, false)
        for (size in listOf(0, 1, 64 * 1024, 64 * 1024 + 1, 128 * 1024)) same(Books.idOf(pdf("s.pdf", 3, size)).substringBefore('-'), "$size")
        val end = pdf("d.pdf", 3).apply { java.io.RandomAccessFile(this, "rw").use { it.seek(299_999); it.write(99) } }
        same(Books.idOf(end) == id, false)
    }
    check("books: the last page is kept, the newest book is first") {
        books.save(Book("9-x", "/s/Ä b%20 (1)\n+.PDF", 86, 240, 1))
        books.save(Book("8-y", "/s/other.pdf", 0, 3, 2))
        books.save(Book("9-x", "/s/Ä b%20 (1)\n+.PDF", 87, 240, 3))
        val again = Books(java.io.File(dir, "data")).list()
        same(again.map { it.id to it.page }, listOf("9-x" to 87, "8-y" to 0))
        same(again[0].title, "Ä b%20 (1)\n+")
        same(again[0].size, 9L)
    }
    check("books: where to go on") {
        same(books.pageOf("9-x", java.io.File("/moved.pdf"), 240), 87)
        same(books.pageOf("9-x", java.io.File("/moved.pdf"), 50), 49)
        same(books.pageOf("7-new", java.io.File("/s/other.pdf"), 3), 0)
        books.save(Book("8-y", "/s/other.pdf", 2, 3, 4))
        same(books.pageOf("7-changed", java.io.File("/s/other.pdf"), 3), 2)
        same(books.pageOf("7-another", java.io.File("/s/other.pdf"), 4), 0)
        same(books.pageOf("7-new", java.io.File("/new.pdf"), 4), 0)
    }
    check("books: a spoiled line costs one book, not the list") {
        java.io.File(dir, "data/books.txt").appendText("9-z x 3 4 a\nhalf a li\n5-q 1 2 3 %zz\n6-ok 1 2 3 %2Fq.pdf\n")
        same(books.list().map { it.id }, listOf("8-y", "9-x", "6-ok"))
        books.remove("8-y")
        same(books.list().map { it.id }, listOf("9-x", "6-ok"))
    }
    check("books: an EPUB goes on at its place, not its page") {
        books.save(Book("5-e", "/s/novel.epub", 7, 90, 9, 12_345))
        same(Books(java.io.File(dir, "data")).list()[0], Book("5-e", "/s/novel.epub", 7, 90, 9, 12_345))
        same(books.list()[0].title, "novel")
        same(books.spotOf("5-e", java.io.File("/moved.epub")), 12_345)
        same(books.spotOf("4-changed", java.io.File("/s/novel.epub")), 12_345)
        same(books.spotOf("4-new", java.io.File("/s/new.epub")), 0)
        same(books.list().first { it.id == "9-x" }.spot, 0)
        books.remove("5-e")
    }
    check("books: bookmarks") {
        val all = Books(java.io.File(dir, "marks"))
        fun marks(id: String) = Books(java.io.File(dir, "marks")).byId(id)?.marks
        val file = java.io.File("/s/m.pdf")
        all.save(Book("4-m", file.path, 3, 90, 1))
        for (page in listOf(40, 7, 40, 0)) all.mark("4-m", page, true)
        same(marks("4-m"), listOf(0, 7, 40))
        all.mark("4-m", 7, false); all.mark("4-m", 8, false); all.mark("4-m", -1, true); all.mark("4-none", 1, true)
        all.save(Book("4-m", "/s/new name.pdf", 4, 90, 2)) // turning a page and a new name change nothing
        same(marks("4-m"), listOf(0, 40))
        same(all.list().single().let { it.page to it.spot }, 4 to 0)
        // Changed by another app: another content at the same place.
        same(all.marksOf("5-m", java.io.File("/s/new name.pdf"), 90) to all.marksOf("5-m", java.io.File("/s/new name.pdf"), 91), listOf(0, 40) to emptyList<Int>())
        all.save(Book("5-m", "/s/new name.pdf", 4, 90, 3))
        same(marks("5-m") to all.list().size, listOf(0, 40) to 1)
        all.save(Book("6-m", "/s/new name.pdf", 4, 91, 3))
        same(marks("6-m"), emptyList<Int>())
        all.save(Book("7-e", "/s/n.epub", 1, 90, 4, 55)); all.mark("7-e", 5_000, true)
        all.save(Book("8-e", "/s/n.epub", 1, 30, 5, 66))
        same(all.byId("8-e")!!.let { it.spot to it.marks }, 66 to listOf(5_000))
        for (i in 0..Books.MAX_MARKS + 5) all.mark("8-e", i, true)
        same(marks("8-e")!!.size, Books.MAX_MARKS)
        all.remove("8-e"); all.save(Book("8-e", "/s/n.epub", 1, 30, 6))
        same(marks("8-e"), emptyList<Int>())
    }
    check("books: found again after a move") {
        val old = pdf("gone.pdf", 7)
        val book = Book(Books.idOf(old), old.path, 1, 9, 0)
        val new = java.io.File(phone, "Books/New name.PDF").apply { parentFile.mkdirs() }
        old.renameTo(new)
        pdf("same size.pdf", 11)
        same(Books.find(phone, book), new)
        new.renameTo(java.io.File(phone, ".hidden").apply { mkdirs() }.resolve("x.pdf"))
        same(Books.find(phone, book), null)
    }
    check("books: nothing stays after clearing") {
        books.cover("9-x").apply { parentFile.mkdirs(); writeText("x") }
        books.clear()
        same(books.list().size to books.cover("9-x").exists(), 0 to false)
    }
    check("open with: what FileKit is offered for") {
        same(listOf("application/pdf", "image/heic", "audio/mpeg", "video/mp4", "text/plain", "application/zip", "application/epub+zip").map(Viewer::kindOfMime),
            listOf("pdf", "image", "audio", "video", null, null, "epub"))
    }
    dir.deleteRecursively()
}

fun main() {
    books()
    ways()
    transfer()
    renames()
    together()
    archives()
    sheets()
    folders()
    names()
    pdfs()
    stamps()
    redaction()
    ocr()
    viewer()
    stopped()
    scanner()
    frames()
    codes()
    println("RESULT bad=$bad")
    exitProcess(if (bad == 0) 0 else 1)
}
