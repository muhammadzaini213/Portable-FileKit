package id.filekit.app.core.books

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * A PDF or EPUB that was read, and where: [page] counts from 0, [at] is the time in milliseconds.
 * The pages of an EPUB depend on the screen and the size of the text, so it goes on at [spot], which
 * only the Viewer plugin understands; 0 for a PDF. [marks] are the bookmarks in order: pages of a PDF,
 * places like [spot] of an EPUB.
 */
data class Book(val id: String, val path: String, val page: Int, val pages: Int, val at: Long, val spot: Int = 0, val marks: List<Int> = emptyList()) {
    val file get() = File(path)
    val title get() = file.name.replace(Regex("\\.(pdf|epub)$", RegexOption.IGNORE_CASE), "")
    /** The size is a part of the id, so a book that was moved is found without reading every file. */
    val size get() = id.substringBefore('-').toLongOrNull() ?: -1
}

/**
 * The books and their last pages (spec/READER.md), newest first, in one small file of [dir].
 * It is replaced as a whole at every turn of a page: whatever happens, the old or the new one is there.
 */
class Books(private val dir: File) {

    private val file = File(dir, "books.txt")

    fun list(): List<Book> = synchronized(LOCK) { read() }

    fun byId(id: String): Book? = list().firstOrNull { it.id == id }

    /**
     * Where to go on in [file]. A PDF that another app changed has a new [id]: then the book that was
     * at this path counts, if it has as many pages.
     */
    fun pageOf(id: String, file: File, pages: Int): Int {
        val all = list()
        val book = all.firstOrNull { it.id == id } ?: all.firstOrNull { it.path == file.path && it.pages == pages }
        return (book?.page ?: 0).coerceIn(0, maxOf(0, pages - 1))
    }

    /** The same for an EPUB; one that was changed goes on at about the same place. */
    fun spotOf(id: String, file: File): Int {
        val all = list()
        return (all.firstOrNull { it.id == id } ?: all.firstOrNull { it.path == file.path })?.spot ?: 0
    }

    /** The bookmarks in [file], which has [pages] pages; 0 for an EPUB. Found like the last page. */
    fun marksOf(id: String, file: File, pages: Int): List<Int> = marks(list(), id, file.path, pages)

    private fun marks(all: List<Book>, id: String, path: String, pages: Int): List<Int> =
        (all.firstOrNull { it.id == id } ?: all.firstOrNull { it.path == path && (pages == 0 || it.pages == pages) })?.marks.orEmpty()

    /** The place of [book]. Its bookmarks stay as they are in the list: only [mark] changes them. */
    fun save(book: Book) = synchronized(LOCK) {
        val all = read()
        val pages = if (book.file.extension.equals("epub", ignoreCase = true)) 0 else book.pages
        val now = book.copy(marks = marks(all, book.id, book.path, pages))
        write((listOf(now) + all.filter { it.id != book.id && it.path != book.path }).take(MAX))
    }

    /** Sets a bookmark in a book of the list, or takes it away. */
    fun mark(id: String, place: Int, set: Boolean) = synchronized(LOCK) {
        write(read().map { book ->
            if (book.id != id) return@map book
            val others = book.marks - place
            book.copy(marks = if (set && place >= 0 && others.size < MAX_MARKS) (others + place).sorted() else others)
        })
    }

    fun remove(id: String) = synchronized(LOCK) {
        write(read().filter { it.id != id })
        cover(id).delete()
        Unit
    }

    fun clear() = synchronized(LOCK) {
        file.delete()
        covers.deleteRecursively()
        Unit
    }

    private val covers = File(dir, "covers")

    /** The picture of the first page; it may not be there. */
    fun cover(id: String): File = File(covers, "$id.jpg")

    private fun read(): List<Book> = try {
        file.readLines().mapNotNull(::parse)
    } catch (_: IOException) {
        emptyList()
    }

    private fun parse(line: String): Book? {
        val p = line.split(' ')
        if (p.size !in 5..7) return null
        return try {
            Book(p[0], URLDecoder.decode(p[4], "UTF-8"), p[1].toInt(), p[2].toInt(), p[3].toLong(), p.getOrNull(5)?.toInt() ?: 0,
                p.getOrNull(6)?.split(',')?.map { it.toInt() }.orEmpty())
        } catch (_: IllegalArgumentException) { // also a number that is none
            null
        }
    }

    private fun line(book: Book) = buildString {
        append("${book.id} ${book.page} ${book.pages} ${book.at} ${URLEncoder.encode(book.path, "UTF-8")}")
        if (book.spot > 0 || book.marks.isNotEmpty()) append(" ${book.spot}")
        if (book.marks.isNotEmpty()) append(" ${book.marks.joinToString(",")}")
    }

    private fun write(books: List<Book>) {
        dir.mkdirs()
        val temp = File(dir, "books.tmp")
        FileOutputStream(temp).use { out ->
            out.write(books.joinToString("") { line(it) + "\n" }.toByteArray())
            out.fd.sync()
        }
        if (!temp.renameTo(file)) throw IOException("cannot write ${file.name}")
    }

    companion object {
        private val LOCK = Any()
        private const val MAX = 500
        /** In one book. */
        const val MAX_MARKS = 1000
        private const val PART = 64 * 1024
        private val KINDS = setOf("pdf", "epub")

        /** Known by its content, not its name: the size and a hash of the start, the middle and the end. */
        fun idOf(file: File): String = RandomAccessFile(file, "r").use { input ->
            val size = input.length()
            val hash = MessageDigest.getInstance("SHA-256")
            val part = ByteArray(PART)
            for (from in listOf(0L, size / 2 - PART / 2, size - PART).map { maxOf(0L, it) }.distinct()) {
                input.seek(from)
                val n = minOf(PART.toLong(), size - from).toInt()
                input.readFully(part, 0, n)
                hash.update(part, 0, n)
            }
            "$size-" + hash.digest().take(16).joinToString("") { "%02x".format(it) }
        }

        /** Looks for a book that was moved or renamed, everywhere under [root] but in hidden folders. */
        fun find(root: File, book: Book, stopped: () -> Boolean = { false }): File? =
            root.walkTopDown()
                .onEnter { !stopped() && (it == root || !it.name.startsWith(".")) }
                .firstOrNull {
                    it.extension.lowercase() in KINDS && it.length() == book.size && it.isFile &&
                        runCatching { idOf(it) }.getOrNull() == book.id
                }
    }
}
