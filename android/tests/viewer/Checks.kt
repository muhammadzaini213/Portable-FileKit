package id.filekit.app.plugin.viewer

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.system.exitProcess

/** See run.sh. */
private var bad = 0

private fun check(name: String, body: () -> Unit) =
    try { body(); println("pass $name") } catch (e: Throwable) { bad++; println("FAIL $name: $e") }

/** Like [check], but fails when it takes far longer than reading a real book. */
private fun quick(name: String, body: () -> Unit) = check("$name: quickly") {
    var problem: Throwable? = null
    val thread = Thread { try { body() } catch (e: Throwable) { problem = e } }.apply { isDaemon = true; start() }
    thread.join(10_000)
    if (thread.isAlive) throw AssertionError("still busy after 10 seconds")
    problem?.let { throw it }
}

private fun same(got: Any?, want: Any?) { if (got != want) throw AssertionError("got $got, want $want") }

private fun problem(body: () -> Unit): String? = try { body(); null } catch (e: Exception) { e.javaClass.simpleName }

private fun chapter(body: String, head: String = "") = Chapters(null).apply { read("<html><head>$head</head><body>$body</body></html>", "a.xhtml") }.blocks

private fun texts(body: String, head: String = "") = chapter(body, head).map { it.text }

private const val CONTAINER = """<?xml version="1.0"?><container><rootfiles><rootfile full-path="OEBPS/book.opf"/></rootfiles></container>"""

private fun opf(manifest: String, spine: String, meta: String = "") =
    """<opf:package xmlns:opf="x"><opf:metadata>$meta</opf:metadata><opf:manifest>$manifest</opf:manifest><opf:spine>$spine</opf:spine></opf:package>"""

private fun <T> epub(vararg files: Pair<String, Any>, stopped: () -> Boolean = { false }, use: (Epub) -> T): T {
    val file = File.createTempFile("check", ".epub")
    try {
        ZipOutputStream(file.outputStream()).use { zip ->
            for ((name, data) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data as? ByteArray ?: (data as String).toByteArray())
                zip.closeEntry()
            }
        }
        return Epub(file, stopped).use(use)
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
    fun contents(more: String, spine: String = "", vararg files: Pair<String, String>) = epub("META-INF/container.xml" to CONTAINER,
        "OEBPS/book.opf" to opf(item("one", "t/1.xhtml") + item("two", "t/2.xhtml") + more, "<opf:itemref idref='one'/><opf:itemref idref='two'/>").replace("<opf:spine>", "<opf:spine $spine>"),
        "OEBPS/t/1.xhtml" to "<h1>First</h1><p>abc</p><h2 id='b'>Part b</h2>", "OEBPS/t/2.xhtml" to "<h1>Second</h1><p>x<a id='n 1'/>y</p>", *files) { b -> b.contents.map { Triple(it.title, it.place, it.depth) } }
    check("the contents of EPUB 3, EPUB 2, and of a book without") {
        val nav = """<nav epub:type="landmarks"><ol><li><a href="t/1.xhtml">no</a></li></ol></nav><nav epub:type="toc"><h1>T</h1><ol><li><a href="t/1.xhtml">One
            <b>1</b></a><ol><li><a href="t/1.xhtml#b">B</a></li></ol></li><li><a href="gone.xhtml">no</a></li><li><a href="t/2.xhtml#n%201">N</a></li></ol></nav>"""
        same(contents(item("nav", "nav.xhtml", more = "properties='nav'"), "", "OEBPS/nav.xhtml" to nav), listOf(Triple("One 1", 0, 0), Triple("B", 8, 1), Triple("N", 21, 0)))
        val ncx = """<ncx><docTitle><text>no</text></docTitle><navMap><navPoint><navLabel><text>One</text></navLabel><content src="t/1.xhtml"/>
            <navPoint><navLabel><text>B</text></navLabel><content src="T/1.xhtml#b"/></navPoint></navPoint><navPoint><navLabel><text>Two</text></navLabel><content src="t/2.xhtml"/></navPoint></navMap></ncx>"""
        same(contents(item("x", "x.ncx", "application/x-dtbncx+xml"), "toc='x'", "OEBPS/x.ncx" to ncx), listOf(Triple("One", 0, 0), Triple("B", 8, 1), Triple("Two", 14, 0)))
        same(contents(""), listOf(Triple("First", 0, 0), Triple("Part b", 8, 1), Triple("Second", 14, 0)))
    }
    check("links go to their place, and never out of the book") {
        val c = Chapters(null).apply {
            read("<p>a<a href='#n1'><sup>1</sup></a> <a href='b.xhtml#x'>b</a> <a href='https://x.org/'>c</a> <a href='mailto:x'>d</a></p><p id='n1'>note</p>", "t/a.xhtml")
            read("<p>q <b id='x'>r</b></p>", "t/b.xhtml")
        }
        same(c.blocks[0].marks.map { it.link }, listOf("t/a.xhtml#n1", "t/b.xhtml#x"))
        same(c.anchors, hashMapOf("t/a.xhtml" to 0, "t/a.xhtml#n1" to 8, "t/b.xhtml" to 12, "t/b.xhtml#x" to 14))
        same(Epub.target("a.xhtml", "javascript:x"), null)
    }
    check("search: every place, with the text around it") {
        epub("META-INF/container.xml" to CONTAINER, "OEBPS/book.opf" to opf(item("one", "1.xhtml"), "<opf:itemref idref='one'/>"),
            "OEBPS/1.xhtml" to "<p>${"filler ".repeat(20)}The Cat sat.</p><img src='i.png' alt='cat'/><p>catcat ÉTÉ</p>") { b ->
            val hits = b.find("cat")
            same(hits.map { h -> b.blocks.first { h.place in it.start until it.start + it.text.length }.let { it.text.substring(h.place - it.start, h.place - it.start + h.length) } }, listOf("Cat", "cat", "cat"))
            same(hits.all { it.text.substring(it.at, it.at + it.length).equals("cat", true) && it.text.length < 130 }, true)
            same(b.find("été").size, 1)
            same(listOf(b.find("cat", 2).size, b.find("dog").size, b.find(" ").size, b.find("cat") { true }.size), listOf(2, 0, 0, 0))
        }
    }
    check("the words of a bookmark") {
        epub("META-INF/container.xml" to CONTAINER, "OEBPS/book.opf" to opf(item("one", "1.xhtml"), "<opf:itemref idref='one'/>"),
            "OEBPS/1.xhtml" to "<p>First words here.</p><img src='i.png'/><p>After it ${"filler ".repeat(40)}</p>") { b ->
            same(b.textAt(0).startsWith("First words here. · After it filler"), true)
            same(b.textAt(6).startsWith("words here. · After it"), true)
            same(b.textAt(b.blocks[1].start).startsWith("After it filler"), true)
            val long = b.textAt(b.blocks[2].start)
            same(long.length <= 121 && long.endsWith("filler…"), true)
            same(listOf(b.textAt(b.length), b.textAt(9_999_999), b.textAt(-5)).map { it.length <= 121 }, listOf(true, true, true))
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
    // Small files that would keep a reader busy for hours if it looked at the same text again and again.
    val many = 400_000
    val container = "META-INF/container.xml" to CONTAINER
    fun book(body: String, head: String = "", vararg files: Pair<String, String>) =
        epub(container, "OEBPS/book.opf" to opf(item("one", "1.xhtml"), "<opf:itemref idref='one'/>"),
            "OEBPS/1.xhtml" to "<html><head>$head</head><body>$body</body></html>", *files) { it.blocks.size }
    quick("signs that are not entities") { book("<p>x" + "&".repeat(many * 16)) }
    quick("declarations") { book("<p>x</p>" + "<!a>".repeat(many * 6)) }
    quick("tags that nobody opened") { book("<b>".repeat(many) + "<p>x" + "</i>".repeat(many)) }
    quick("lists in no list") { book("<b><li>x".repeat(many / 4)) }
    quick("many rules for one tag") { book("<p>x</p>".repeat(many / 8), "<style>" + "p{font-weight:bold}".repeat(many / 8) + "</style>") }
    quick("one style sheet again and again") {
        book("<p>x</p>", "<link rel='stylesheet' href='s.css'/>".repeat(many / 40), "OEBPS/s.css" to (0 until many / 10).joinToString("") { ".a$it{font-weight:bold}" })
    }
    quick("many marks in one paragraph") { book("<p>" + "<b>x</b>".repeat(many * 4)) }
    quick("long titles in the contents") {
        epub(container, "OEBPS/book.opf" to opf(item("one", "1.xhtml") + item("ncx", "toc.ncx", "application/x-dtbncx+xml"), "<opf:itemref idref='one'/>"),
            "OEBPS/1.xhtml" to "<p>x</p>", "OEBPS/toc.ncx" to "<navPoint><text>" + "x ".repeat(many) + "</text>" + "<content src='1.xhtml'/>".repeat(many / 40)) { same(it.contents.size, many / 40) }
    }
    quick("one chapter again and again") {
        same(problem {
            epub(container, "OEBPS/book.opf" to opf(item("one", "1.xhtml"), "<opf:itemref idref='one'/>".repeat(many / 40)),
                "OEBPS/1.xhtml" to "<p>x</p><!--" + " ".repeat(8 shl 20) + "-->") {}
        }, "IOException")
    }
    quick("a book that is closed while it is read") {
        same(problem { epub(container, "OEBPS/book.opf" to opf(item("one", "1.xhtml"), "<opf:itemref idref='one'/>"), "OEBPS/1.xhtml" to "<p>x</p>", stopped = { true }) {} }, "IOException")
    }
    for (path in books) Epub(File(path)).use { b ->
        println("$path: ${b.blocks.size} blocks, ${b.blocks.count { it.chapter }} chapters, ${b.blocks.count { it.image != null }} pictures, ${b.length} letters, cover ${b.cover}")
        println("  " + b.blocks.filter { it.image == null }.drop(b.blocks.size / 2).take(3).joinToString(" | ") { it.text.take(80) })
    }
    if (bad > 0) exitProcess(1)
}
