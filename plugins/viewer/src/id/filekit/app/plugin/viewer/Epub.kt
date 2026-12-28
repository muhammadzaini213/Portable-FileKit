package id.filekit.app.plugin.viewer

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** The letters [from] until [to] of a block look different. [raised]: 1 above the line, -1 below. [link]: see [Epub.target]. */
internal class Mark(val from: Int, val to: Int, val bold: Boolean, val italic: Boolean, val mono: Boolean, val raised: Int, val link: String?)

/** A line of the contents. [depth] counts from 0. */
internal class Entry(val title: String, val place: Int, val depth: Int)

/** Something that was found: [length] letters at [place], which are [at] in the [text] around them. */
internal class Hit(val place: Int, val length: Int, val text: String, val at: Int)

/**
 * A paragraph, a heading or a picture. [start] is its place in the book, counted in letters: it does not
 * depend on the screen or the size of the text. A picture has the name of its [image] in the file, and
 * counts as at least one letter; its text is what stands in for it.
 */
internal class Block(
    val text: String,
    val marks: List<Mark>,
    val align: Markup.Align,
    /** 1 to 6, or 0. */
    val heading: Int,
    /** Steps to the right: quotes and lists. */
    val indent: Int,
    val image: String?,
    /** The first of a chapter. */
    val chapter: Boolean,
    /** Goes on with the paragraph before it. */
    val joined: Boolean,
    val start: Int,
)

/** The chapters are encrypted: a book that was sold with copy protection. */
internal class EpubLocked : IOException("encrypted")

/**
 * An EPUB file (spec/VIEWER.md#books): a ZIP with XHTML chapters and a list that gives their order.
 * It reads the text and the pictures. Fonts, colours and scripts of the book are not used.
 * [stopped]: nobody waits for the book any more.
 */
internal class Epub(file: File, stopped: () -> Boolean = { false }) : Closeable {

    private class Item(val path: String, val type: String, val properties: String)

    private val zip = ZipFile(file)
    /** The names in small letters: some books write them in another way than their list does. */
    private val names by lazy { HashMap<String, ZipEntry>().apply { for (one in zip.entries()) getOrPut(one.name.lowercase()) { one } } }
    val blocks: List<Block>
    /** The name of the cover picture in the file. */
    val cover: String?
    val contents: List<Entry>
    /** One more than the last place in the book. */
    val length: Int
    private val anchors: Map<String, Int>

    init {
        try {
            val opf = packagePath()
            val items = LinkedHashMap<String, Item>()
            val order = ArrayList<String>()
            var coverId: String? = null
            var ncx: String? = null
            Markup.read(string(opf) ?: throw IOException("no package file"), object : Markup.Events {
                override fun start(name: String, attributes: Map<String, String>, closed: Boolean) {
                    when (name) {
                        "item" -> items[attributes["id"] ?: return] =
                            Item(resolve(opf, attributes["href"] ?: return), attributes["media-type"].orEmpty(), attributes["properties"].orEmpty())
                        "spine" -> ncx = attributes["toc"]
                        "itemref" -> attributes["idref"]?.let { order += it }
                        "meta" -> if (attributes["name"] == "cover") coverId = attributes["content"]
                    }
                }
                override fun end(name: String) = Unit
                override fun text(text: String) = Unit
            })
            val chapters = order.mapNotNull { items[it] }.filter { "html" in it.type || it.type.isEmpty() }
            val locked = encrypted()
            if (chapters.any { it.path in locked }) throw EpubLocked()

            val reader = Chapters(this, stopped)
            var total = 0L
            for (chapter in chapters) {
                if (stopped()) throw IOException("stopped")
                val text = string(chapter.path) ?: continue
                // The list may name the same file any number of times.
                total += text.length
                if (total > MAX_TOTAL) throw IOException("too long")
                reader.read(text, chapter.path)
            }
            blocks = reader.blocks
            anchors = reader.anchors
            length = reader.length
            if (blocks.isEmpty()) throw IOException("no text")
            cover = (items.values.firstOrNull { "cover-image" in it.properties.split(' ') } ?: coverId?.let { items[it] })
                ?.takeIf { it.type.startsWith("image/") }?.path
                ?: blocks.first().image
            val nav = items.values.firstOrNull { "nav" in it.properties.split(' ') }?.path
            val old = (ncx?.let { items[it] } ?: items.values.firstOrNull { it.type == "application/x-dtbncx+xml" })?.path
            contents = listOf(nav to ::fromNav, old to ::fromNcx).firstNotNullOfOrNull { (path, read) ->
                path?.let { runCatching { string(it) }.getOrNull() }?.let { read(it, path) }?.takeIf { it.isNotEmpty() }
            } ?: blocks.filter { it.heading in 1..2 && it.text.isNotBlank() }.map { Entry(it.text.replace('\n', ' '), it.start, it.heading - 1) }
        } catch (e: Throwable) {
            zip.close()
            throw e
        }
    }

    /** The place a link goes to; the start of the file if the exact spot is not there. */
    fun placeOf(target: String): Int? = anchors[target] ?: anchors[target.substringBefore('#')]

    /** The contents of EPUB 3: lists in lists, in XHTML. */
    private fun fromNav(text: String, path: String): List<Entry> {
        val found = ArrayList<Entry>()
        var inside = false
        var depth = -1
        var link: String? = null
        val title = StringBuilder()
        Markup.read(text, object : Markup.Events {
            override fun start(name: String, attributes: Map<String, String>, closed: Boolean) {
                // There are others: landmarks, the pages of the printed book.
                if (name == "nav") inside = attributes["type"].let { it == null || "toc" in it.split(' ') }
                if (!inside || closed) return
                if (name == "ol") depth++
                if (name == "a") { link = attributes["href"]; title.setLength(0) }
            }
            override fun end(name: String) {
                if (name == "nav") inside = false
                if (!inside) return
                if (name == "ol") depth--
                if (name == "a") { entry(title, link, path, depth)?.let { found += it }; link = null }
            }
            override fun text(text: String) { if (link != null) add(title, text) }
        })
        return found
    }

    /** The contents of EPUB 2. */
    private fun fromNcx(text: String, path: String): List<Entry> {
        val found = ArrayList<Entry>()
        var depth = -1
        var label = false
        val title = StringBuilder()
        Markup.read(text, object : Markup.Events {
            override fun start(name: String, attributes: Map<String, String>, closed: Boolean) {
                when (name) {
                    "navpoint" -> { depth++; title.setLength(0) }
                    "text" -> label = depth >= 0 && !closed
                    "content" -> if (depth >= 0) entry(title, attributes["src"], path, depth)?.let { found += it }
                }
            }
            override fun end(name: String) {
                if (name == "navpoint") depth--
                if (name == "text") label = false
            }
            override fun text(text: String) { if (label) add(title, text) }
        })
        return found
    }

    private fun add(title: StringBuilder, text: String) { title.append(text, 0, minOf(text.length, MAX_TITLE - title.length)) }

    private fun entry(title: CharSequence, link: String?, path: String, depth: Int): Entry? {
        val place = target(path, link ?: return null)?.let(::placeOf) ?: return null
        val name = title.trim().replace(Regex("\\s+"), " ")
        return if (name.isEmpty()) null else Entry(name, place, maxOf(0, depth))
    }

    /** Where [words] stand in the text, at most [most] times; large and small letters are the same. */
    fun find(words: String, most: Int = 200, stopped: () -> Boolean = { false }): List<Hit> {
        val found = ArrayList<Hit>()
        if (words.isBlank()) return found
        for (block in blocks) {
            if (stopped()) break
            if (block.image != null) continue
            var at = block.text.indexOf(words, ignoreCase = true)
            while (at >= 0) {
                val from = if (at <= AROUND) 0 else block.text.indexOf(' ', at - AROUND).let { if (it in 0 until at) it + 1 else at }
                val end = at + words.length
                val far = end + 2 * AROUND
                val to = if (far >= block.text.length) block.text.length else maxOf(end, block.text.lastIndexOf(' ', far))
                val text = (if (from > 0) "…" else "") + block.text.substring(from, to).replace('\n', ' ') + if (to < block.text.length) "…" else ""
                found += Hit(block.start + at, words.length, text, at - from + if (from > 0) 1 else 0)
                if (found.size == most) return found
                at = block.text.indexOf(words, at + words.length, ignoreCase = true)
            }
        }
        return found
    }

    /** The first words from [place] on, for a list; empty in a picture without a description. */
    fun textAt(place: Int, most: Int = 120): String {
        val at = blocks.binarySearchBy(place) { it.start }.let { if (it >= 0) it else maxOf(0, -it - 2) }
        var text = ""
        for (block in blocks.subList(at, minOf(blocks.size, at + 20))) {
            val words = block.text.substring((place - block.start).coerceIn(0, block.text.length)).replace('\n', ' ').trim()
            if (words.isNotEmpty()) text += (if (text.isEmpty()) "" else " · ") + words
            // "Chapter 4" alone says little.
            if (text.length >= 40) break
        }
        return if (text.length <= most) text else text.take(most).substringBeforeLast(' ') + "…"
    }

    private fun packagePath(): String {
        var path: String? = null
        Markup.read(string("META-INF/container.xml") ?: throw IOException("not an EPUB"), object : Markup.Events {
            override fun start(name: String, attributes: Map<String, String>, closed: Boolean) {
                if (name == "rootfile" && path == null) path = attributes["full-path"]
            }
            override fun end(name: String) = Unit
            override fun text(text: String) = Unit
        })
        return path ?: throw IOException("no package file")
    }

    /** Many books scramble only their fonts, so what matters is which files are named here. */
    private fun encrypted(): Set<String> {
        val found = HashSet<String>()
        Markup.read(string("META-INF/encryption.xml") ?: return found, object : Markup.Events {
            override fun start(name: String, attributes: Map<String, String>, closed: Boolean) {
                if (name == "cipherreference") attributes["uri"]?.let { found += resolve("", it) }
            }
            override fun end(name: String) = Unit
            override fun text(text: String) = Unit
        })
        return found
    }

    private fun entry(path: String): ZipEntry? =
        zip.getEntry(path) ?: names[path.lowercase()]

    /** A file of the book, or null if it is not there. Safe to call from any thread until [close]. */
    fun bytes(path: String): ByteArray? {
        val entry = entry(path)?.takeIf { !it.isDirectory } ?: return null
        val out = ByteArrayOutputStream()
        zip.getInputStream(entry).use { input ->
            val part = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(part)
                if (n < 0) break
                // The size in the ZIP may be a lie.
                if (out.size() + n > MAX_FILE) throw IOException("too large: $path")
                out.write(part, 0, n)
            }
        }
        return out.toByteArray()
    }

    fun string(path: String): String? {
        val data = bytes(path) ?: return null
        fun begins(vararg b: Int) = data.size >= b.size && b.indices.all { data[it] == b[it].toByte() }
        val set = when {
            begins(0xFE, 0xFF) || begins(0xFF, 0xFE) -> Charsets.UTF_16
            begins(0xEF, 0xBB, 0xBF) -> Charsets.UTF_8
            else -> Regex("^\\s*<\\?xml[^>]*encoding\\s*=\\s*[\"']([\\w.:-]+)").find(String(data, 0, minOf(200, data.size), Charsets.ISO_8859_1))
                ?.let { runCatching { Charset.forName(it.groupValues[1]) }.getOrNull() }
                // It could be read as letters of one byte, so it is not that.
                ?.takeIf { !it.name().startsWith("UTF-16") } ?: Charsets.UTF_8
        }
        return String(data, set).removePrefix("\uFEFF")
    }

    override fun close() = zip.close()

    companion object {
        private const val MAX_FILE = 32 * 1024 * 1024
        /** Of all chapters, with their markup. */
        private const val MAX_TOTAL = 128L * 1024 * 1024
        private const val MAX_TITLE = 1000
        private const val AROUND = 40

        /** A link in the file [from] as "file#id"; null if it leaves the book. */
        fun target(from: String, link: String): String? {
            if (Regex("^\\s*[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(link)) return null
            val id = link.substringAfter('#', "").let { runCatching { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }.getOrDefault(it) }
            return anchor(if (link.startsWith("#")) from else resolve(from, link), id)
        }

        /** ZIP names are also found in other letters, so they are the same here. */
        fun anchor(path: String, id: String = "") = path.lowercase() + if (id.isEmpty()) "" else "#$id"

        /** The place in the ZIP of a link in the file [from]. It never leaves the ZIP. */
        fun resolve(from: String, link: String): String {
            val path = link.substringBefore('#').substringBefore('?')
            val name = runCatching { URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrDefault(path)
            val parts = ArrayList<String>()
            for (part in (if (name.startsWith("/")) name else from.substringBeforeLast('/', "") + "/" + name).split('/')) when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts += part
            }
            return parts.joinToString("/")
        }
    }
}

/** Turns XHTML into [blocks], chapter after chapter. */
internal class Chapters(private val book: Epub?, private val stopped: () -> Boolean = { false }) {

    val blocks = ArrayList<Block>()
    /** The places of files and of the ids in them. */
    val anchors = HashMap<String, Int>()
    var length = 0
        private set

    private data class Look(
        val bold: Boolean = false, val italic: Boolean = false, val mono: Boolean = false, val raised: Int = 0,
        val align: Markup.Align = Markup.Align.START, val heading: Int = 0, val indent: Int = 0,
        val pre: Boolean = false, val hidden: Boolean = false, val link: String? = null,
    ) {
        val marked get() = bold || italic || mono || raised != 0 || link != null
    }

    /** [list]: the innermost list, which can be this one. */
    private class Open(val name: String, val look: Look, var items: Int, outer: Open?) {
        val list: Open? = if (name == "ol" || name == "ul") this else outer?.list
    }

    private val sheets = HashMap<String, Map<String, Markup.Rule>>()

    fun read(xhtml: String, path: String) {
        val rules = HashMap<String, Markup.Rule>()
        val linked = HashSet<String>()
        val open = ArrayList<Open>()
        val names = HashMap<String, Int>() // how many of each are open
        val text = StringBuilder()
        val marks = ArrayList<Mark>()
        var first: Look? = null // of the paragraph
        var bullet: String? = null
        var chapter = true
        var inStyle = false

        anchors.getOrPut(Epub.anchor(path)) { length }

        fun look() = open.lastOrNull()?.look ?: Look()

        fun add(block: String, marks: List<Mark>, look: Look, image: String?, joined: Boolean) {
            if (length + block.length > MAX_LETTERS) throw IOException("too long")
            blocks += Block(block, marks, look.align, look.heading, look.indent, image, chapter, joined, length)
            length += maxOf(1, block.length)
            chapter = false
        }

        fun flush() {
            val look = first ?: return
            var end = text.length
            while (end > 0 && text[end - 1].isSpace()) end--
            var from = 0
            var mark = 0 // they are in order
            while (from < end) {
                // A whole book in one paragraph would be laid out again for each of its pages.
                var to = minOf(end, from + MAX_BLOCK)
                if (to < end) {
                    val space = (to - 1 downTo from + MAX_BLOCK / 2).firstOrNull { text[it].isSpace() }
                    to = if (space != null) space + 1 else if (text[to - 1].isHighSurrogate()) to - 1 else to
                }
                val inside = ArrayList<Mark>()
                while (mark < marks.size && marks[mark].from < to) {
                    val it = marks[mark]
                    if (it.to > from) inside += Mark(maxOf(it.from, from) - from, minOf(it.to, to) - from, it.bold, it.italic, it.mono, it.raised, it.link)
                    if (it.to > to) break // goes on in the next part
                    mark++
                }
                add(text.substring(from, to), inside, look, null, joined = from > 0)
                from = to
            }
            text.setLength(0)
            marks.clear()
            first = null
        }

        fun write(piece: String) {
            val look = look()
            if (look.hidden) return
            val from = text.length
            for (c in piece) {
                if (c == '\r') continue
                val space = c == ' ' || c == '\n' || c == '\t' || c == '\u000C'
                if (space && !look.pre) {
                    // Spaces count once, and not at the start of a line.
                    if (text.isNotEmpty() && !text.last().isSpace()) text.append(' ')
                    continue
                }
                if (first == null) {
                    if (space) continue
                    first = look
                    bullet?.let { text.append(it) }
                    bullet = null
                }
                text.append(if (c == '\t') ' ' else c)
            }
            if (look.marked && text.length > from) marks += Mark(from, text.length, look.bold, look.italic, look.mono, look.raised, look.link)
        }

        fun close(at: Int) {
            for (i in open.lastIndex downTo at) {
                val name = open[i].name
                if (name in BLOCKS) flush()
                if (name == "li") bullet = null
                if (name == "rt") write(")")
                open.removeAt(i)
                names[name] = names.getValue(name) - 1
            }
        }

        /** Closes the last open [name] and all in it. Without one, the others are not searched for it. */
        fun closeLast(name: String) {
            if ((names[name] ?: 0) > 0) close(open.indexOfLast { it.name == name })
        }

        Markup.read(xhtml, object : Markup.Events {
            override fun start(name: String, attributes: Map<String, String>, closed: Boolean) {
                if (stopped()) throw IOException("stopped")
                val outer = look()
                if (name in BLOCKS || name == "img" || name == "image" || name == "hr") flush()
                for (id in listOfNotNull(attributes["id"], attributes["name"].takeIf { name == "a" })) {
                    anchors.getOrPut(Epub.anchor(path, id)) { length + if (first != null) text.length else 0 }
                }
                when (name) {
                    "br" -> { if (!outer.hidden && first != null) text.append('\n'); return }
                    "hr" -> {
                        if (!outer.hidden) add("* * *", emptyList(), outer.copy(align = Markup.Align.CENTER, heading = 0), null, joined = false)
                        return
                    }
                    "img", "image" -> {
                        val link = attributes["src"] ?: attributes["href"]
                        if (outer.hidden || link == null || link.startsWith("data:")) return
                        add(attributes["alt"].orEmpty().trim(), emptyList(), outer.copy(heading = 0), Epub.resolve(path, link), joined = false)
                        return
                    }
                    "link" -> {
                        val sheet = Epub.resolve(path, attributes["href"].orEmpty())
                        if ("stylesheet" in attributes["rel"].orEmpty() && linked.add(sheet)) sheet(sheet).forEach { (key, value) -> Markup.add(rules, key, value) }
                        return
                    }
                    in EMPTY -> return
                    // Not closed in the HTML of old books.
                    "p" -> closeLast(name)
                }
                if (closed) return
                if (name == "style") inStyle = true
                if ((name == "td" || name == "th") && first != null) text.append(" \u2003")
                if (name == "li" && !outer.hidden) {
                    val list = open.lastOrNull()?.list
                    bullet = if (list?.name == "ol") "${++list.items}. " else "• "
                }
                val start = if (name == "ol") (attributes["start"]?.toIntOrNull() ?: 1) - 1 else 0
                var look = dress(name, attributes, outer, rules)
                if (name == "a") attributes["href"]?.let { look = look.copy(link = Epub.target(path, it)) }
                open += Open(name, look, start, open.lastOrNull())
                names[name] = (names[name] ?: 0) + 1
                if (name == "rt") write("(")
            }

            override fun end(name: String) {
                closeLast(name)
                if (name == "style") inStyle = false
            }

            override fun text(text: String) {
                if (inStyle) Markup.css(text, rules) else write(text)
            }
        })
        close(0)
        flush()
    }

    private fun sheet(path: String) = sheets.getOrPut(path) {
        HashMap<String, Markup.Rule>().also { into -> runCatching { book?.string(path) }.getOrNull()?.let { Markup.css(it, into) } }
    }

    private fun dress(name: String, attributes: Map<String, String>, outer: Look, rules: Map<String, Markup.Rule>): Look {
        var look = when (name) {
            "b", "strong", "th", "dt" -> outer.copy(bold = true)
            "i", "em", "cite", "dfn", "var" -> outer.copy(italic = true)
            "code", "kbd", "samp", "tt" -> outer.copy(mono = true)
            "pre" -> outer.copy(mono = true, pre = true)
            "sup" -> outer.copy(raised = 1)
            "sub" -> outer.copy(raised = -1)
            "h1", "h2", "h3", "h4", "h5", "h6" -> outer.copy(bold = true, heading = name[1] - '0')
            "center" -> outer.copy(align = Markup.Align.CENTER)
            "blockquote", "ul", "ol", "dd" -> outer.copy(indent = minOf(MAX_INDENT, outer.indent + 1))
            "head", "script", "style", "title", "template", "rp" -> outer.copy(hidden = true)
            else -> outer
        }
        fun obey(rule: Markup.Rule) {
            look = look.copy(bold = rule.bold ?: look.bold, italic = rule.italic ?: look.italic, align = rule.align ?: look.align,
                hidden = outer.hidden || (rule.hidden ?: look.hidden))
        }
        rules[name]?.let(::obey)
        val classes = attributes["class"].orEmpty().split(' ', '\n', '\t').filter { it.isNotEmpty() }
        classes.forEach { rules[".$it"]?.let(::obey) }
        classes.forEach { rules["$name.$it"]?.let(::obey) }
        when (attributes["align"]?.lowercase()) {
            "center" -> look = look.copy(align = Markup.Align.CENTER)
            "right" -> look = look.copy(align = Markup.Align.END)
        }
        attributes["style"]?.let { obey(Markup.rule(it)) }
        if ("hidden" in attributes) look = look.copy(hidden = true)
        return look
    }

    private fun Char.isSpace() = this == ' ' || this == '\n'

    private companion object {
        const val MAX_BLOCK = 4000
        const val MAX_INDENT = 4
        /** Ten times "War and Peace": more is not a book. */
        const val MAX_LETTERS = 32 * 1024 * 1024

        val BLOCKS = setOf("p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "ul", "ol", "dl", "dt", "dd", "blockquote", "pre",
            "section", "article", "aside", "header", "footer", "nav", "main", "figure", "figcaption", "table", "caption", "tr",
            "center", "address", "body", "svg", "details", "summary")
        val EMPTY = setOf("meta", "base", "col", "input", "source", "track", "wbr", "area", "embed", "param")
    }
}
