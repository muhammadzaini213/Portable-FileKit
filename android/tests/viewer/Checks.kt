package id.filekit.app.plugin.viewer

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.system.exitProcess

/** See run.sh. */
private var bad = 0

private fun check(name: String, body: () -> Unit) =
    try { body(); println("pass $name") } catch (e: Throwable) { bad++; println("FAIL $name: $e") }

private fun same(got: Any?, want: Any?) { if (got != want) throw AssertionError("got $got, want $want") }

private fun problem(body: () -> Unit): String? = try { body(); null } catch (e: Exception) { e.javaClass.simpleName }

private fun chapter(body: String, head: String = "") = Chapters(null).apply { read("<html><head>$head</head><body>$body</body></html>", "a.xhtml") }.blocks

private fun texts(body: String, head: String = "") = chapter(body, head).map { it.text }

private const val CONTAINER = """<?xml version="1.0"?><container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>"""

private fun opf(manifest: String, spine: String, meta: String = "") =
    """<opf:package xmlns:opf="x"><opf:metadata>$meta</opf:metadata><opf:manifest>$manifest</opf:manifest><opf:spine>$spine</opf:spine></opf:package>"""

private fun <T> epub(vararg files: Pair<String, Any>, use: (Epub) -> T): T {
    val file = File.createTempFile("check", ".epub")
    try {
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, data) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data as? ByteArray ?: (data as String).toByteArray())
                zip.closeEntry()
            }
        }
        return Epub(file).use(use)
    } finally {
        file.delete()
    }
}

private fun item(id: String, href: String, type: String = "application/xhtml+xml", more: String = "") = """<opf:item id="$id" href="$href" media-type="$type" $more/>"""

fun main(books: Array<String>) {
    check("paragraphs, spaces and entities") {
        same(texts("<p>One\n  two&nbsp;three &amp; &#8212;&#x41; &unknown; a < b</p>  <div>In <p>the</p> middle</div>"),
            listOf("One two\u00A0three & —A &unknown; a < b", "In", "the", "middle"))
        same(texts("<p>a<br/>b<br>c</p><pre>x\n  y</pre>"), listOf("a\nb\nc", "x\n  y"))
    }
    check("mistakes do not end the chapter") {
        same(texts("<p>one<p>two</b></i><p>three <b>bold<p>four"), listOf("one", "two", "three bold", "four"))
        same(texts("<p a=1 b='2>3' c>x</p><!-- <p>no</p> --><p>y"), listOf("x", "y"))
        texts("<"); texts("<p"); texts("<p a="); texts("<p a='"); texts("</"); texts("<!--"); texts("&"); texts("<![CDATA[")
    }
    check("bold, italic, raised") {
        val b = chapter("<p>a <b>bold <i>both</i></b> x<sup>2</sup></p>").single()
        same(b.text, "a bold both x2")
        same(b.marks.map { listOf(b.text.substring(it.from, it.to), it.bold, it.italic, it.raised) },
            listOf(listOf("bold ", true, false, 0), listOf("both", true, true, 0), listOf("2", false, false, 1)))
    }
    check("lists, quotes, headings, lines") {
        same(texts("<ol start='3'><li>a</li><li><p>b</p></li></ol><ul><li>c</li></ul>"), listOf("3. a", "4. b", "• c"))
        same(chapter("<h2>T</h2><blockquote><p>q</p></blockquote><p>n</p>").map { it.heading to it.indent }, listOf(2 to 0, 0 to 1, 0 to 0))
        same(texts("a<hr/>b"), listOf("a", "* * *", "b"))
    }
    check("what the style sheet says") {
        val css = "<style>/* x{} */ @media print{.i{font-style:normal}} .i,p.c{font-style:italic} p.c{text-align:center} .no{display:none} div p{font-weight:bold}</style>"
        val b = chapter("<p class='c'>a</p><p><span class='x i'>b</span></p><p class='no'>c</p><p style='font-weight:700'>d</p><p>e</p>", css)
        same(b.map { it.text }, listOf("a", "b", "d", "e"))
        same(b.map { it.align == Markup.Align.CENTER }, listOf(true, false, false, false))
        same(b.map { m -> m.marks.map { it.italic to it.bold } }, listOf(listOf(true to false), listOf(true to false), listOf(false to true), emptyList()))
    }
    check("pictures, and nothing from outside") {
        val b = chapter("<p>a<img src='../pic%20s/a+b.png' alt='A cat'/>b</p><svg><image xlink:href='c.jpg'/></svg><img src='data:image/png;base64,AA'/>")
        same(b.map { it.image }, listOf(null, "pic s/a+b.png", null, "c.jpg"))
        same(b[1].text, "A cat")
        same(Epub.resolve("a/b/c.xhtml", "../../../../etc/x"), "etc/x")
        same(Epub.resolve("a/b.xhtml", "/x.png#f"), "x.png")
    }
    check("places go up, and long paragraphs are divided without loss") {
        val long = (1..5000).joinToString(" ") { "word$it" }
        val b = chapter("<p>first</p><img src='x.png'/><p>x <b>$long</b></p><p>last</p>")
        same(b.map { it.start }.zipWithNext().all { (x, y) -> x < y }, true)
        same(b.drop(2).dropLast(1).joinToString("") { it.text }, "x $long")
        same(b.all { it.text.length <= 4000 && it.marks.all { m -> m.from in 0 until m.to && m.to <= it.text.length } }, true)
        same(b.count { it.joined }, b.size - 4)
    }
    check("a book: order, cover, chapters in other folders") {
        epub("META-INF/container.xml" to CONTAINER,
            "OEBPS/book.opf" to opf(item("c", "i/c.jpg", "image/jpeg") + item("two", "t/2.xhtml") + item("one", "t/1.xhtml") + item("gone", "t/no.xhtml") + item("css", "s.css", "text/css"),
                """<opf:itemref idref="one"/><opf:itemref idref="gone"/><opf:itemref idref="two"/>""", """<opf:meta name="cover" content="c"/>"""),
            "OEBPS/s.css" to ".i{font-style:italic}",
            "OEBPS/T/1.xhtml" to "<html><head><link rel='stylesheet' href='../s.css'/><title>no</title></head><body><p class='i'>é</p></body></html>",
            "OEBPS/t/2.xhtml" to "<?xml version='1.0' encoding='ISO-8859-1'?><html><body><p>ü</p><p>z</p></body></html>".toByteArray(Charsets.ISO_8859_1)) { book ->
            same(book.blocks.map { it.text to it.chapter }, listOf("é" to true, "ü" to true, "z" to false))
            same(book.blocks[0].marks.single().italic, true)
            same(book.cover, "OEBPS/i/c.jpg")
        }
    }
    check("copy protection is said; scrambled fonts are none") {
        fun with(link: String) = arrayOf<Pair<String, Any>>("META-INF/container.xml" to CONTAINER, "OEBPS/book.opf" to opf(item("one", "1.xhtml"), "<opf:itemref idref='one'/>"),
            "OEBPS/1.xhtml" to "<p>a</p>", "META-INF/encryption.xml" to "<e><enc:CipherReference URI='$link'/></e>")
        same(problem { epub(*with("OEBPS/1.xhtml")) {} }, "EpubLocked")
        same(problem { epub(*with("OEBPS/font.otf")) {} }, null)
    }
    check("other files are refused") {
        same(problem { epub("a.txt" to "x") {} }, "IOException")
        same(problem { epub("META-INF/container.xml" to CONTAINER) {} }, "IOException")
        same(problem { epub("META-INF/container.xml" to CONTAINER, "OEBPS/book.opf" to opf("", "")) {} }, "IOException")
    }
    for (path in books) Epub(File(path)).use { b ->
        println("$path: ${b.blocks.size} blocks, ${b.blocks.count { it.chapter }} chapters, ${b.blocks.count { it.image != null }} pictures, ${b.length} letters, cover ${b.cover}")
        println("  " + b.blocks.filter { it.image == null }.drop(b.blocks.size / 2).take(3).joinToString(" | ") { it.text.take(80) })
    }
    if (bad > 0) exitProcess(1)
}
