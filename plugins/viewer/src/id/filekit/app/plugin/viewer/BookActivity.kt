package id.filekit.app.plugin.viewer

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import id.filekit.plugin.Protocol
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.Executors

/**
 * Reads an EPUB (spec/VIEWER.md#books). The plugin keeps nothing about a book: FileKit says where to
 * begin and which bookmarks there are, and lends an address; every turn of a page and every bookmark is told there.
 */
class BookActivity : Activity() {

    private lateinit var ui: Context
    private lateinit var stage: FrameLayout
    private lateinit var view: BookView
    private lateinit var message: LinearLayout
    private lateinit var top: View
    private lateinit var bottom: View
    private lateinit var where: TextView
    private lateinit var returning: TextView
    private lateinit var lists: BookLists
    private lateinit var seek: SeekBar
    private lateinit var smaller: TextView
    private lateinit var larger: TextView
    private lateinit var marker: ImageButton

    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var closed = false
    /** Goes up with each size of the screen or the text, so that late pages are dropped. */
    @Volatile private var turn = 0

    private var book: Epub? = null
    private var pages: BookPages? = null
    private val sizes = HashMap<String, Pair<Int, Int>?>() // only on the worker
    /** Where the reader is. It moves only with a turned page: another size of the text must not push it back a little each time. */
    private var place = 0
    private var jumping = false
    /** The places that were left through the contents, a link or the search, and the turns since the last one. */
    private val left = ArrayList<Int>()
    private var turns = 0
    private var found: Hit? = null
    /** Places like [place]; null if this FileKit cannot keep any. */
    private var marks: List<Int>? = null
    private val sleepy = Runnable { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uri = intent.data ?: return finish()
        place = savedInstanceState?.getInt(KEY_PLACE) ?: intent.getIntExtra(Protocol.EXTRA_SPOT, 0)
        marks = (savedInstanceState ?: intent.extras)?.getIntArray(Protocol.EXTRA_MARKS)?.sorted()
        ui = themed()
        paintWindow(ui)
        setContentView(build(uri))
        if (!ui.isDark) @Suppress("DEPRECATION") {
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        worker.execute {
            val read = runCatching { load(uri) }
            runOnUiThread {
                if (closed) read.getOrNull()?.close()
                else read.fold({ book = it; divide() }, ::fail)
            }
        }
    }

    /** A ZIP is read from its end, which a lent file may not allow: so from a copy, gone from the folder at once. */
    private fun load(uri: Uri): Epub {
        val copy = File.createTempFile("book", null, cacheDir)
        try {
            (contentResolver.openInputStream(uri) ?: throw FileNotFoundException()).use { input -> copy.outputStream().use { input.copyTo(it) } }
            return Epub(copy) { closed }
        } finally {
            copy.delete()
        }
    }

    /** Makes the pages for this screen and size of text. */
    private fun divide() {
        val book = book ?: return
        if (closed || stage.width == 0 || stage.height == 0) return // comes again with the size
        val mine = ++turn
        val metrics = ui.resources.displayMetrics
        @Suppress("DEPRECATION")
        val set = Setting(stage.width, stage.height, metrics.density, SIZES[size] * metrics.scaledDensity, ui.tint(R.color.text), ui.tint(R.color.accent_text), ui.tint(R.color.accent_bg))
        view.show(null, 0)
        message.visibility = View.VISIBLE
        worker.execute {
            if (mine != turn) return@execute
            val made = runCatching { BookPages(book, set, sizes) { mine != turn } }
            runOnUiThread { if (mine == turn && !closed) made.fold(::start, ::fail) }
        }
    }

    private fun start(made: BookPages) {
        val first = pages == null
        pages = made
        made.found = found
        message.visibility = View.GONE
        seek.max = made.count - 1
        val page = made.pageAt(place)
        view.show(made, page)
        showWhere(page)
        showMark(page)
        seek.progress = page
        showBars(top.visibility == View.VISIBLE)
        tell(page)
        if (first && made.count > 1) tellCover()
        lists.refresh()
    }

    private fun turned(page: Int) {
        place = pages?.placeOf(page) ?: return
        if (!jumping) {
            // Someone who reads on does not want to go back any more.
            if (++turns == 3) left.clear()
            showBars(false)
        }
        showWhere(page)
        showMark(page)
        seek.progress = page
        tell(page)
    }

    // --- Somewhere else in the book, and back ------------------------------------------------

    /** To the exact [to], with [hit] marked on its page. */
    private fun leap(to: Int, hit: Hit? = null) {
        left += place
        turns = 0
        land(to, hit)
    }

    private fun goBack() {
        if (left.isNotEmpty()) land(left.removeAt(left.lastIndex), null)
    }

    private fun land(to: Int, hit: Hit?) {
        val pages = pages ?: return
        place = to
        found = hit
        pages.found = hit
        val page = pages.pageAt(to)
        view.show(pages, page)
        showWhere(page)
        showMark(page)
        seek.progress = page
        tell(page)
        showBars(false)
        showReturn(true)
    }

    // --- Bookmarks ---------------------------------------------------------------------------

    /** Those on [page]: with smaller text there can be more than one. */
    private fun marksOn(page: Int): List<Int> = pages?.let { pages -> marks?.filter { pages.pageAt(it) == page } }.orEmpty()

    private fun toggleMark() {
        val here = marksOn(view.page)
        if (here.isEmpty()) mark(pages?.placeOf(view.page) ?: return, true) else here.forEach { mark(it, false) }
    }

    private fun mark(at: Int, set: Boolean) {
        val now = marks ?: return
        if (set && now.size >= MAX_MARKS) return
        marks = if (set) (now + at).distinct().sorted() else now - at
        send(ContentValues().apply { put(Protocol.PLACE_MARK, at); put(Protocol.PLACE_MARKED, set) })
        showMark(view.page)
    }

    private fun showMark(page: Int) {
        val set = marksOn(page).isNotEmpty()
        marker.setImageResource(if (set) R.drawable.ic_bookmark else R.drawable.ic_bookmark_add)
        marker.imageTintList = ColorStateList.valueOf(ui.tint(if (set) R.color.accent_text else R.color.text))
        marker.contentDescription = ui.getString(if (set) R.string.book_unmark else R.string.book_mark)
        marker.visibility = if (marks != null && (pages?.count ?: 0) > 1) View.VISIBLE else View.GONE
    }

    private fun showReturn(shown: Boolean) {
        val to = left.lastOrNull()?.let { pages?.pageAt(it) }
        returning.visibility = if (shown && to != null) View.VISIBLE else View.GONE
        if (to != null) returning.text = ui.getString(R.string.book_return, to + 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            lists.isOpen -> lists.close()
            left.isNotEmpty() -> goBack()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    // --- What FileKit is told ----------------------------------------------------------

    private val told: Uri? get() = @Suppress("DEPRECATION") intent.getParcelableExtra(Protocol.EXTRA_PLACE)

    private fun tell(page: Int) {
        val count = pages?.count ?: return
        // A single page has no place to go on at.
        if (count < 2) return
        send(ContentValues().apply {
            put(Protocol.PLACE_PAGE, page)
            put(Protocol.PLACE_PAGES, count)
            put(Protocol.PLACE_SPOT, place)
        })
    }

    private fun tellCover() {
        val book = book ?: return
        val name = book.cover ?: return
        worker.execute {
            val data = runCatching {
                val picture = book.bytes(name)?.let { BookPages.small(it, COVER) } ?: return@execute
                val small = Bitmap.createScaledBitmap(picture, COVER, maxOf(1, minOf(COVER * 3, picture.height * COVER / picture.width)), true)
                ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
            }.getOrNull() ?: return@execute
            send(ContentValues().apply { put(Protocol.PLACE_COVER, data) })
        }
    }

    private fun send(values: ContentValues) {
        val to = told ?: return
        val resolver = applicationContext.contentResolver
        // FileKit may be gone; reading goes on.
        TELLER.execute { runCatching { resolver.update(to, values, null, null) } }
    }

    // --- Screen ------------------------------------------------------------------------

    private fun build(uri: Uri): View {
        val title = text(17f, R.color.text).apply {
            text = nameOf(uri).replace(Regex("\\.epub$", RegexOption.IGNORE_CASE), "")
            setTypeface(typeface, Typeface.BOLD)
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.END
        }
        smaller = sizeButton("A−", R.string.text_smaller, -1)
        larger = sizeButton("A+", R.string.text_larger, 1)
        marker = iconButton(R.drawable.ic_bookmark_add, R.string.book_mark) { toggleMark() }.apply { visibility = View.GONE }
        top = LinearLayout(ui).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setBackgroundColor(ui.tint(R.color.bg))
            isClickable = true
            addView(iconButton(R.drawable.ic_back, R.string.back) { finish() })
            addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(marker)
            addView(smaller)
            addView(larger)
            addView(iconButton(R.drawable.ic_open_with, R.string.open_with) { openWith(ui, uri, "application/epub+zip") })
        }
        where = text(15f, R.color.accent_text).apply { setPadding(dp(12), dp(12), dp(12), dp(12)) }
        seek = SeekBar(ui).apply {
            contentDescription = ui.getString(R.string.position)
            progressTintList = ColorStateList.valueOf(ui.tint(R.color.accent_text))
            thumbTintList = ColorStateList.valueOf(ui.tint(R.color.accent_text))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                private var held = false
                override fun onProgressChanged(bar: SeekBar, value: Int, byPerson: Boolean) {
                    // The page changes when the finger is lifted; arrow keys have no finger.
                    if (byPerson) if (held) showWhere(value) else jump(value)
                }
                override fun onStartTrackingTouch(bar: SeekBar) { held = true }
                override fun onStopTrackingTouch(bar: SeekBar) { held = false; jump(bar.progress) }
            })
        }
        bottom = LinearLayout(ui).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(ui.tint(R.color.bg))
            isClickable = true
            visibility = View.GONE
            addView(iconButton(R.drawable.ic_contents, if (marks != null) R.string.book_lists else R.string.book_contents) { lists.showWays() })
            addView(iconButton(R.drawable.ic_search, R.string.book_search) { lists.showSearch() })
            addView(seek, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(where)
        }
        message = LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(64), dp(32), dp(64))
            addView(ProgressBar(ui))
        }
        view = BookView(ui, { if (!closed) worker.execute(it) }, onTap = { showBars(top.visibility != View.VISIBLE) },
            onLink = { link -> book?.placeOf(link)?.let { leap(it) } }, onTurn = ::turned)
        returning = text(15f, R.color.on_accent).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            minHeight = dp(48)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(ui.tint(R.color.accent)) }
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { goBack() }
        }
        lists = BookLists(this, ui, place = { place }, book = { book }, pageOf = { pages?.pageAt(it) ?: 0 },
            marks = { marks }, onPick = ::leap, onUnmark = { mark(it, false) })
        stage = FrameLayout(ui).apply {
            val wide = FrameLayout.LayoutParams.MATCH_PARENT
            val high = FrameLayout.LayoutParams.WRAP_CONTENT
            addView(view, FrameLayout.LayoutParams(wide, wide))
            addView(message, FrameLayout.LayoutParams(wide, wide))
            addView(this@BookActivity.top, FrameLayout.LayoutParams(wide, high, Gravity.TOP))
            addView(this@BookActivity.bottom, FrameLayout.LayoutParams(wide, high, Gravity.BOTTOM))
            addView(returning, FrameLayout.LayoutParams(high, high, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(72) })
            addView(lists.view, FrameLayout.LayoutParams(wide, wide))
            addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob -> if (r - l != or - ol || b - t != ob - ot) post { divide() } }
        }
        showSize()
        return stage
    }

    /** From the bar: it stays, for another try. */
    private fun jump(page: Int) {
        jumping = true
        view.goTo(page)
        jumping = false
        showWhere(page)
    }

    private fun showWhere(page: Int) {
        where.text = "${page + 1} / ${pages?.count ?: 0}"
    }

    private fun showBars(shown: Boolean) {
        top.visibility = if (shown) View.VISIBLE else View.GONE
        bottom.visibility = if (shown && (pages?.count ?: 0) > 1) View.VISIBLE else View.GONE
        showReturn(shown)
    }

    private fun fail(problem: Throwable) {
        message.removeAllViews()
        message.visibility = View.VISIBLE
        message.addView(text(16f, R.color.text).apply {
            text = ui.getString(if (problem is EpubLocked) R.string.book_locked else R.string.book_broken)
            gravity = Gravity.CENTER
        })
        smaller.visibility = View.GONE
        larger.visibility = View.GONE
    }

    /** The size of the text is a setting of this screen, for all books. */
    private var size: Int
        get() = getPreferences(MODE_PRIVATE).getInt(KEY_SIZE, 1).coerceIn(SIZES.indices)
        set(value) = getPreferences(MODE_PRIVATE).edit().putInt(KEY_SIZE, value).apply()

    private fun sizeButton(label: String, said: Int, by: Int) = text(17f, R.color.text).apply {
        text = label
        contentDescription = ui.getString(said)
        gravity = Gravity.CENTER
        minWidth = dp(48)
        minHeight = dp(48)
        isFocusable = true
        setOnClickListener {
            size = (size + by).coerceIn(SIZES.indices)
            showSize()
            divide()
        }
    }

    private fun showSize() {
        for ((button, on) in listOf(smaller to (size > 0), larger to (size < SIZES.lastIndex))) {
            button.isEnabled = on
            button.alpha = if (on) 1f else 0.35f
        }
    }

    private fun dp(value: Int) = (value * ui.resources.displayMetrics.density).toInt()

    private fun text(size: Float, color: Int) = TextView(ui).apply {
        textSize = size
        setTextColor(ui.tint(color))
    }

    private fun iconButton(icon: Int, label: Int, run: () -> Unit) = ImageButton(ui).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(ui.tint(R.color.text))
        contentDescription = ui.getString(label)
        background = null
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setOnClickListener { run() }
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        val by = when (code) {
            KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_SPACE -> 1
            KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_DPAD_LEFT -> -1
            else -> 0
        }
        if (by == 0 || pages == null || seek.isFocused || lists.isOpen) return super.onKeyDown(code, event)
        view.turn(by)
        return true
    }

    // --- The screen stays on while someone reads, not all night ----------------------------

    private fun awake() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.removeCallbacks(sleepy)
        window.decorView.postDelayed(sleepy, AWAKE)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) awake()
        return super.dispatchTouchEvent(event)
    }

    override fun onResume() {
        super.onResume()
        awake()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt(KEY_PLACE, place)
        marks?.let { out.putIntArray(Protocol.EXTRA_MARKS, it.toIntArray()) }
    }

    override fun onDestroy() {
        window.decorView.removeCallbacks(sleepy)
        closed = true
        turn++
        if (::lists.isInitialized) lists.end()
        // After what still reads from it.
        book?.let { worker.execute { it.close() } }
        worker.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val KEY_PLACE = "place"
        const val KEY_SIZE = "text_size"
        const val COVER = 320
        /** As many as FileKit keeps. */
        const val MAX_MARKS = 1000
        const val AWAKE = 10 * 60 * 1000L
        /** Of the text, in sp. */
        val SIZES = listOf(14, 17, 20, 24, 30)

        /** One thread, so that the last page turned to is the one that stays. */
        val TELLER = Executors.newSingleThreadExecutor()
    }
}
