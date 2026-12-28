package id.filekit.app.core.pdf

import id.filekit.app.core.meta.Metadata
import java.io.File

/** A place on a page that leads to page [to]. The sides are parts of the page as it is shown: 0 is left or top, 1 is right or bottom. */
class PdfLink(val left: Double, val top: Double, val right: Double, val bottom: Double, val to: Int)

/** A line of the contents. [page] and [depth] count from 0. */
data class PdfChapter(val title: String, val page: Int, val depth: Int)

/**
 * The ways through a PDF that are in the file itself: its list of chapters, and the links from one
 * page to another. Links to websites and other files are left out. Damage costs a line or a link,
 * not the rest. For one thread.
 */
class PdfNav(file: File) {

    // Many books are protected against changes only: they open without a password.
    private val doc = try { PdfDoc(file) } catch (_: PdfEncrypted) { PdfDoc(file, "") }
    private val pages = doc.pages()
    private val numbers = HashMap<Int, Int>().apply { pages.forEachIndexed { i, page -> getOrPut(page.objId) { i } } }

    val pageCount get() = pages.size

    /** The links on [page] to the other pages. */
    fun links(page: Int): List<PdfLink> {
        val dict = pages.getOrNull(page)?.dict ?: return emptyList()
        val items = (doc.resolve(dict["Annots"]) as? P.Arr)?.items ?: return emptyList()
        val box = TextLayer.box(doc, dict)
        val view = PdfStamp.layoutView(box[0], box[1], box[2], box[3], doc.num(dict["Rotate"]) ?: 0.0)
        return items.take(MAX_LINKS).mapNotNull { runCatching { link(it, view) }.getOrNull() }.filter { it.to != page }
    }

    private fun link(item: P, view: PdfStamp.View): PdfLink? {
        val annot = doc.dict(item) ?: return null
        if (doc.name(annot["Subtype"]) != "Link" || (doc.num(annot["F"]) ?: 0.0).toInt() and HIDDEN != 0) return null
        val to = target(annot) ?: return null
        val rect = (doc.resolve(annot["Rect"]) as? P.Arr)?.items?.mapNotNull(doc::num)?.takeIf { it.size == 4 } ?: return null
        val (a, b, c, d) = view.matrix.toList()
        fun place(x: Double, y: Double): Pair<Double, Double> {
            val dx = x - view.matrix[4]
            val dy = y - view.matrix[5]
            return (a * dx + b * dy) / view.width to 1 - (c * dx + d * dy) / view.height
        }
        val (x0, y0) = place(rect[0], rect[1])
        val (x1, y1) = place(rect[2], rect[3])
        return PdfLink(minOf(x0, x1), minOf(y0, y1), maxOf(x0, x1), maxOf(y0, y1), to)
    }

    /** The page that a link or a line of the contents leads to. */
    private fun target(from: P.Dict): Int? {
        val action = doc.dict(from["A"])
        val value = from["Dest"] ?: action?.get("D")?.takeIf { doc.name(action["S"]) == "GoTo" } ?: return null
        // By the page itself, or, against the rules, by its number.
        return when (val first = doc.destination(value)?.items?.firstOrNull()) {
            is P.Ref -> numbers[first.id]
            is P.Num -> first.int.takeIf { it in pages.indices }
            else -> null
        }
    }

    /** The list of chapters; empty if the file has none. */
    fun chapters(stopped: () -> Boolean = { false }): List<PdfChapter> {
        class Line(val title: String, val page: Int?, val depth: Int)
        val lines = ArrayList<Line>()
        val visited = HashSet<Int>()
        val next = ArrayList<Pair<P, Int>>()
        doc.dict(doc.dict(doc.rootRef)?.get("Outlines"))?.get("First")?.let { next += it to 0 }
        var steps = 0
        while (next.isNotEmpty() && steps++ < MAX_CHAPTERS && !stopped()) {
            val (item, depth) = next.removeAt(next.lastIndex)
            if (item is P.Ref && !visited.add(item.id)) continue
            val dict = runCatching { doc.dict(item) }.getOrNull() ?: continue
            val title = (runCatching { doc.resolve(dict["Title"]) }.getOrNull() as? P.Str)?.let { Metadata.pdfText(it.raw) }.orEmpty()
                .replace(SPACES, " ").trim().take(MAX_TITLE)
            if (title.isNotEmpty()) lines += Line(title, runCatching { target(dict) }.getOrNull(), depth)
            // What is below a line comes before the line after it.
            dict["Next"]?.let { next += it to depth }
            dict["First"]?.let { next += it to depth + 1 }
        }
        // The name of a part may lead nowhere itself: then to its first chapter.
        val found = arrayOfNulls<Int>(lines.size + 1)
        for (i in lines.indices.reversed()) found[i] = lines[i].page ?: found[i + 1]?.takeIf { lines[i + 1].depth > lines[i].depth }
        return lines.mapIndexedNotNull { i, line -> found[i]?.let { PdfChapter(line.title, it, line.depth) } }
    }

    companion object {
        private const val HIDDEN = 2
        private const val MAX_LINKS = 5_000
        private const val MAX_CHAPTERS = 10_000
        private const val MAX_TITLE = 300
        private val SPACES = Regex("[\\s\\p{Cc}\\p{Z}]+")

        /** The link at a point of the page, or the nearest one that is not further away than [slopX] and [slopY]. */
        fun at(links: List<PdfLink>, x: Double, y: Double, slopX: Double, slopY: Double): PdfLink? {
            fun away(l: PdfLink): Double {
                val dx = maxOf(l.left - x, x - l.right, 0.0) / slopX
                val dy = maxOf(l.top - y, y - l.bottom, 0.0) / slopY
                return dx * dx + dy * dy
            }
            // Of links on top of each other, the last one is above.
            return links.asReversed().minByOrNull(::away)?.takeIf { away(it) <= 1 }
        }
    }
}
