package id.filekit.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import id.filekit.app.core.books.Book
import id.filekit.app.core.books.Books
import id.filekit.app.core.books.PageSource
import id.filekit.app.core.pdf.PdfChapter
import id.filekit.app.core.pdf.PdfDoc
import id.filekit.app.core.pdf.PdfEncrypted
import id.filekit.app.core.pdf.PdfLink
import id.filekit.app.core.pdf.PdfNav
import id.filekit.app.core.pdf.PdfRender
import id.filekit.app.core.viewer.Viewer
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.FileActions
import id.filekit.app.ui.ReaderLists
import id.filekit.app.ui.ReaderView
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.iconButton
import id.filekit.app.ui.rounded
import id.filekit.app.ui.topBar
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.Executors

/**
 * Reads a PDF like a book (spec/READER.md): it opens where it was left, and every turn is saved.
 * An EPUB is only looked up here, then the Viewer plugin shows it.
 */
class ReaderActivity : BaseActivity() {

    private class NeedsViewer : Exception()

    /** [path] is where the list looks for the book next time. */
    private class Opened(val file: File, val path: String, val id: String, val pages: Int, val page: Int, val spot: Int = 0, val marks: List<Int> = emptyList())

    private val source = PageSource()
    private lateinit var books: Books
    private lateinit var stage: FrameLayout
    private lateinit var message: LinearLayout
    private lateinit var bars: List<View>
    private lateinit var place: TextView
    private lateinit var seek: SeekBar
    private lateinit var marker: ImageButton
    private lateinit var returning: TextView
    private lateinit var lists: ReaderLists
    @Volatile private var lent: File? = null
    private var opened: Opened? = null
    private var view: ReaderView? = null

    /** Reads the chapters and links; not on the thread that draws, which must not wait for them. */
    private val guide = Executors.newSingleThreadExecutor()
    private var nav: PdfNav? = null // only on that thread
    private var chapters = emptyList<PdfChapter>()
    private val links = HashMap<Int, List<PdfLink>>()
    private var marks = emptyList<Int>()
    /** The pages that were left through a link or a list, and the turns since the last one. */
    private val left = ArrayList<Int>()
    private var turns = 0
    private var jumping = false
    private val sleepy = Runnable { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        books = books(this)
        setContentView(build(intent.getStringExtra(NAME).orEmpty()))
        val path = intent.getStringExtra(PATH)
        val id = intent.getStringExtra(ID)
        val uri = intent.data
        source.run({
            val file = when {
                uri != null -> copy(uri)
                path == null -> throw FileNotFoundException()
                File(path).isFile -> File(path)
                else -> books.byId(id.orEmpty())?.let { Books.find(Environment.getExternalStorageDirectory(), it) { source.closed } }
                    ?: throw FileNotFoundException(path)
            }
            val known = Books.idOf(file)
            val kept = if (uri == null) file.path else books.byId(known)?.path ?: file.path
            if (isZip(file)) return@run Opened(file, kept, known, 0, 0, books.spotOf(known, file), books.marksOf(known, file, 0))
            val pages = try {
                source.open(file)
            } catch (e: IOException) {
                // Old Androids say the same about a password as about a damaged file.
                if (runCatching { PdfDoc(file) }.exceptionOrNull() is PdfEncrypted) throw SecurityException(e)
                throw e
            }
            if (pages < 1) throw IOException("no pages")
            Opened(file, kept, known, pages, books.pageOf(known, file, pages), marks = books.marksOf(known, file, pages).filter { it < pages })
        }) { result -> result.fold({ if (it.pages == 0) hand(it, uri) else start(it) }) { fail(it) } }
    }

    /** An EPUB is a ZIP; it may come from another app without a name. */
    private fun isZip(file: File) = file.inputStream().use { it.read() == 'P'.code && it.read() == 'K'.code }

    private fun hand(book: Opened, uri: Uri?) {
        val place = FilesProvider.placeOf(book.id, book.path)
        if (Viewer.openBook(this, uri ?: FilesProvider.uriFor(book.file), book.spot, book.marks, place)) finish() else fail(NeedsViewer())
    }

    /** From another app, when the file itself cannot be reached: a copy that goes with FileKit's other temporary files. */
    private fun copy(uri: Uri): File {
        val dir = File(cacheDir, "reader/${System.nanoTime()}").apply { mkdirs() }
        val name = intent.getStringExtra(NAME).orEmpty().replace('/', '_').ifEmpty { "book.pdf" }
        val file = File(dir, name)
        lent = dir
        val input = try {
            contentResolver.openInputStream(uri)
        } catch (_: SecurityException) { // the loan is over; not a password
            null
        } ?: throw FileNotFoundException()
        input.use { file.outputStream().use { out -> it.copyTo(out) } }
        return file
    }

    private fun start(book: Opened) {
        opened = book
        message.visibility = View.GONE
        seek.max = book.pages - 1
        marks = book.marks
        view = ReaderView(this, source, book.pages, book.page, onTap = ::toggleBars, links = { links[view?.page].orEmpty() }, onLink = ::leap) { page ->
            // Someone who reads on does not want to go back any more.
            if (!jumping && ++turns == 3) left.clear()
            showBars(false)
            turned(page)
        }.also { stage.addView(it, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)) }
        if (book.pages > 1) look(book.file, book.pages)
        turned(book.page)
        marker.visibility = if (book.pages > 1) View.VISIBLE else View.GONE
        bars.last().visibility = if (book.pages > 1) View.VISIBLE else View.GONE
        if (book.pages > 1) {
            val cover = books.cover(book.id)
            SAVER.execute {
                if (cover.exists()) return@execute
                val picture = PdfRender.thumbnail(book.file, 0, COVER) ?: return@execute
                runCatching {
                    cover.parentFile?.mkdirs()
                    cover.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                }
                picture.recycle()
            }
        }
    }

    // --- Links, chapters and bookmarks ---------------------------------------------------

    private fun look(file: File, pages: Int) = guide.execute {
        // Without them the book reads as before.
        val read = runCatching { PdfNav(file).takeIf { it.pageCount == pages } }.getOrNull() ?: return@execute
        nav = read
        val found = runCatching { read.chapters { source.closed } }.getOrDefault(emptyList())
        runOnUiThread { chapters = found }
    }

    private fun findLinks(page: Int) {
        if (page in links || guide.isShutdown) return
        guide.execute {
            val found = runCatching { nav?.links(page) }.getOrNull().orEmpty()
            runOnUiThread { links[page] = found }
        }
    }

    /** Through a link or a list, with a way back. */
    private fun leap(to: Int) {
        val from = view?.page ?: return
        if (to != from) left += from
        land(to)
    }

    private fun goBack() {
        if (left.isNotEmpty()) land(left.removeAt(left.lastIndex))
    }

    private fun land(to: Int) {
        turns = 0
        jumping = true
        view?.goTo(to)
        jumping = false
        showBars(false)
        showReturn(true)
    }

    private fun showReturn(shown: Boolean) {
        val to = left.lastOrNull()
        returning.visibility = if (shown && to != null) View.VISIBLE else View.GONE
        if (to != null) returning.text = getString(R.string.book_return, to + 1)
    }

    private fun mark(page: Int, set: Boolean) {
        val book = opened ?: return
        if (set && marks.size >= Books.MAX_MARKS) return
        marks = if (set) (marks + page).distinct().sorted() else marks - page
        SAVER.execute { runCatching { books.mark(book.id, page, set) } }
        showMark(view?.page ?: page)
    }

    private fun showMark(page: Int) {
        val set = page in marks
        marker.setImageResource(if (set) R.drawable.ic_bookmark else R.drawable.ic_bookmark_add)
        marker.imageTintList = ColorStateList.valueOf(color(if (set) R.color.accent_text else R.color.text))
        marker.contentDescription = getString(if (set) R.string.book_unmark else R.string.book_mark)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            lists.isOpen -> lists.close()
            left.isNotEmpty() -> goBack()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    private fun turned(page: Int) {
        val book = opened ?: return
        showPlace(page)
        showMark(page)
        if (book.pages > 1) findLinks(page)
        seek.progress = page
        // A single page has no place to go on at.
        if (book.pages < 2) return
        val now = Book(book.id, book.path, page, book.pages, System.currentTimeMillis())
        SAVER.execute { runCatching { books.save(now) } }
    }

    private fun showPlace(page: Int) {
        place.text = getString(R.string.book_place, page + 1, opened?.pages ?: 0)
    }

    private fun fail(problem: Throwable) {
        message.removeAllViews()
        val file = intent.getStringExtra(PATH)?.let(::File)?.takeIf { it.isFile }
        val text = when (problem) {
            is NeedsViewer -> R.string.open_needs_viewer
            is SecurityException -> R.string.book_locked
            is FileNotFoundException -> R.string.book_gone
            else -> R.string.book_broken
        }
        message.addView(TextView(this).apply {
            setText(text)
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.text))
        })
        if (problem is NeedsViewer) message.addView(Button(this).apply {
            setText(R.string.plugins_manage)
            setOnClickListener { startActivity(Intent(context, PluginsActivity::class.java)); finish() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
        if (file != null) message.addView(Button(this).apply {
            setText(R.string.open_with_other)
            setOnClickListener { FileActions(this@ReaderActivity).openWith(file) }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
    }

    // --- Screen ------------------------------------------------------------------------

    private fun build(name: String): View {
        val top = topBar(name.replace(Regex("\\.(pdf|epub)$", RegexOption.IGNORE_CASE), ""), wordmark = false) { finish() }
        (top.getChildAt(1) as TextView).apply {
            textSize = 17f
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        }
        marker = iconButton(R.drawable.ic_bookmark_add, getString(R.string.book_mark)) {
            view?.page?.let { mark(it, it !in marks) }
        }.apply { visibility = View.GONE }
        top.addView(marker)
        place = TextView(this).apply {
            textSize = 15f
            setTextColor(color(R.color.accent_text))
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setOnClickListener { askPage() }
        }
        seek = SeekBar(this).apply {
            contentDescription = getString(R.string.book_go_to)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                private var held = false
                override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    // Pages are drawn when the finger is lifted; arrow keys have no finger.
                    if (held) showPlace(value) else goTo(value)
                }
                override fun onStartTrackingTouch(bar: SeekBar) { held = true }
                override fun onStopTrackingTouch(bar: SeekBar) { held = false; goTo(bar.progress) }
            })
        }
        val bottom = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(color(R.color.bg))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            isClickable = true
            visibility = View.GONE
            addView(iconButton(R.drawable.ic_contents, getString(R.string.book_lists)) { lists.open() })
            addView(seek, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(place)
        }
        top.isClickable = true
        bars = listOf(top, bottom)
        message = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(64), dp(32), dp(64))
            addView(ProgressBar(context))
        }
        returning = TextView(this).apply {
            textSize = 15f
            setTextColor(color(R.color.on_accent))
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            minHeight = dp(48)
            gravity = Gravity.CENTER
            background = rounded(color(R.color.accent), 24)
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { goBack() }
        }
        lists = ReaderLists(this, page = { view?.page ?: 0 }, chapters = { chapters }, marks = { marks }, onPick = ::leap, onUnmark = { mark(it, false) })
        stage = FrameLayout(this).apply {
            val wide = FrameLayout.LayoutParams.MATCH_PARENT
            val high = FrameLayout.LayoutParams.WRAP_CONTENT
            addView(message, FrameLayout.LayoutParams(wide, wide))
            addView(top, FrameLayout.LayoutParams(wide, high, Gravity.TOP))
            addView(bottom, FrameLayout.LayoutParams(wide, high, Gravity.BOTTOM))
            addView(returning, FrameLayout.LayoutParams(high, high, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(72) })
            addView(lists.view, FrameLayout.LayoutParams(wide, wide))
        }
        return stage
    }

    private fun toggleBars() = showBars(bars.first().visibility != View.VISIBLE)

    private fun showBars(shown: Boolean) {
        val state = if (shown) View.VISIBLE else View.GONE
        bars.first().visibility = state
        bars.last().visibility = if ((opened?.pages ?: 0) > 1) state else View.GONE
        showReturn(shown)
    }

    /** From the bar or the dialog: the bars stay, for another try. */
    private fun goTo(page: Int) {
        jumping = true
        view?.goTo(page)
        jumping = false
        showPlace(page)
        showBars(true)
    }

    private fun askPage() {
        val pages = opened?.pages ?: return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1–$pages"
            setSingleLine()
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.book_go_to)
            .setView(FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(input) })
            .setPositiveButton(R.string.book_go, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val page = input.text.toString().toIntOrNull()
                if (page == null || page !in 1..pages) input.error = "1–$pages"
                else { dialog.dismiss(); goTo(page - 1) }
            }
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        val by = when (code) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_SPACE -> 1
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT -> -1
            else -> 0
        }
        if (by == 0 || view == null || seek.isFocused || lists.isOpen) return super.onKeyDown(code, event)
        view?.turn(by)
        return true
    }

    // --- The screen stays on while someone reads, not all night ----------------------------

    private fun awake() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stage.removeCallbacks(sleepy)
        stage.postDelayed(sleepy, AWAKE)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) awake()
        return super.dispatchTouchEvent(event)
    }

    override fun onResume() {
        super.onResume()
        awake()
    }

    override fun onDestroy() {
        stage.removeCallbacks(sleepy)
        source.close()
        guide.shutdown()
        SAVER.execute { lent?.deleteRecursively() }
        super.onDestroy()
    }

    companion object {
        private const val PATH = "path"
        private const val NAME = "name"
        private const val ID = "id"
        private const val COVER = 320
        private const val AWAKE = 10 * 60 * 1000L

        /** One thread for all writing, so that the last page turned to is the one that stays. */
        private val SAVER = Executors.newSingleThreadExecutor()

        fun books(context: Context) = Books(File(context.filesDir, "books"))

        fun open(activity: Activity, file: File) = activity.startActivity(
            Intent(activity, ReaderActivity::class.java).putExtra(PATH, file.path).putExtra(NAME, file.name))

        /** From the list: if the file is not there any more, it is looked for. */
        fun open(activity: Activity, book: Book) = activity.startActivity(
            Intent(activity, ReaderActivity::class.java).putExtra(PATH, book.path).putExtra(NAME, book.file.name).putExtra(ID, book.id))

        /** From another app that only lends the file. */
        fun open(activity: Activity, uri: Uri, name: String) = activity.startActivity(
            Intent(activity, ReaderActivity::class.java).setData(uri).putExtra(NAME, name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}
