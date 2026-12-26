package id.filekit.app.plugin.viewer

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.concurrent.Executors

/** The contents of a book, and the search in it: a list over the page. A pick closes it. */
internal class BookLists(
    private val activity: Activity,
    private val ui: Context,
    private val place: () -> Int,
    private val book: () -> Epub?,
    private val pageOf: (Int) -> Int,
    private val onPick: (Int, Hit?) -> Unit,
) {
    private class Row(val text: CharSequence, val place: Int, val depth: Int, val here: Boolean, val hit: Hit?)

    private var rows = emptyList<Row>()
    private var searching = false
    /** Goes up with each search, so that an earlier one stops. */
    @Volatile private var turn = 0
    private val finder = Executors.newSingleThreadExecutor()

    val isOpen get() = view.visibility == View.VISIBLE

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val row = rows[position]
            val line = old as? LinearLayout ?: LinearLayout(ui).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                addView(label(16f, R.color.text), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(label(14f, R.color.muted).apply { setPadding(dp(16), 0, 0, 0) })
            }
            line.setPadding(dp(20 + 18 * minOf(row.depth, 4)), dp(10), dp(20), dp(10))
            (line.getChildAt(0) as TextView).apply {
                text = row.text
                setTextColor(ui.tint(if (row.here) R.color.accent_text else R.color.text))
                setTypeface(null, if (row.here) Typeface.BOLD else Typeface.NORMAL)
            }
            (line.getChildAt(1) as TextView).text = (pageOf(row.place) + 1).toString()
            return line
        }
    }

    private val title = label(17f, R.color.text).apply { setTypeface(typeface, Typeface.BOLD) }
    private val field: EditText = EditText(ui).apply {
        hint = ui.getString(R.string.book_search)
        setHintTextColor(ui.tint(R.color.muted))
        setTextColor(ui.tint(R.color.text))
        backgroundTintList = ColorStateList.valueOf(ui.tint(R.color.accent_text))
        inputType = InputType.TYPE_CLASS_TEXT
        imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        setSingleLine()
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable) { removeCallbacks(look); postDelayed(look, 300) }
        })
        setOnEditorActionListener { _, _, _ -> keyboard(false); true }
    }
    private val look: Runnable = Runnable { search(field.text.toString().trim()) }
    private val note = label(15f, R.color.muted).apply { gravity = Gravity.CENTER; setPadding(dp(32), dp(32), dp(32), dp(32)) }
    private val list: ListView = ListView(ui).apply {
        adapter = this@BookLists.adapter
        divider = null
        setOnItemClickListener { _, _, at, _ -> rows.getOrNull(at)?.let { close(); onPick(it.place, it.hit) } }
        setOnScrollListener(object : AbsListView.OnScrollListener {
            // The keyboard lies over the last lines.
            override fun onScrollStateChanged(list: AbsListView, state: Int) { if (state == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) keyboard(false) }
            override fun onScroll(list: AbsListView, first: Int, shown: Int, all: Int) = Unit
        })
    }

    val view: LinearLayout = LinearLayout(ui).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(ui.tint(R.color.bg))
        isClickable = true // nothing goes through to the page
        visibility = View.GONE
        addView(LinearLayout(ui).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(16), dp(4))
            addView(ImageButton(ui).apply {
                setImageResource(R.drawable.ic_back)
                imageTintList = ColorStateList.valueOf(ui.tint(R.color.text))
                contentDescription = ui.getString(R.string.back)
                background = null
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setOnClickListener { close() }
            })
            val wide = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            addView(title, wide)
            addView(field, LinearLayout.LayoutParams(wide))
        })
        addView(FrameLayout(ui).apply {
            addView(list)
            addView(note)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun showContents() {
        searching = false
        title.text = ui.getString(R.string.book_contents)
        open()
        val entries = book()?.contents.orEmpty()
        val here = entries.indexOfLast { it.place <= place() }
        show(entries.mapIndexed { i, it -> Row(it.title, it.place, it.depth, i == here, null) }, R.string.book_no_contents)
        list.setSelection(maxOf(0, here - 3))
    }

    /** With the last search still there. */
    fun showSearch() {
        searching = true
        open()
        search(field.text.toString().trim())
        field.requestFocus()
        field.selectAll()
        field.post { keyboard(true) }
    }

    /** The pages have other numbers now. */
    fun refresh() = adapter.notifyDataSetChanged()

    fun close() {
        turn++
        field.removeCallbacks(look)
        keyboard(false)
        view.visibility = View.GONE
        hideOthers(false)
    }

    /** With the screen. */
    fun end() {
        close()
        finder.shutdown()
    }

    private fun open() {
        title.visibility = if (searching) View.GONE else View.VISIBLE
        field.visibility = if (searching) View.VISIBLE else View.GONE
        view.visibility = View.VISIBLE
        hideOthers(true)
    }

    /** A screen reader must not find the page under the list. */
    private fun hideOthers(hidden: Boolean) {
        val all = view.parent as? ViewGroup ?: return
        for (i in 0 until all.childCount) if (all.getChildAt(i) !== view) all.getChildAt(i).importantForAccessibility =
            if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    private fun search(words: String) {
        val mine = ++turn
        val book = book() ?: return
        if (words.length < 2) return show(emptyList(), null)
        finder.execute {
            val hits = book.find(words) { mine != turn }
            activity.runOnUiThread {
                if (mine != turn || !searching) return@runOnUiThread
                show(hits.map { Row(marked(it), it.place, 0, false, it) }, R.string.book_not_found)
                list.setSelection(0)
            }
        }
    }

    private fun marked(hit: Hit) = SpannableString(hit.text).apply {
        val to = minOf(length, hit.at + hit.length)
        setSpan(StyleSpan(Typeface.BOLD), hit.at, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        setSpan(ForegroundColorSpan(ui.tint(R.color.accent_text)), hit.at, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun show(now: List<Row>, ifNone: Int?) {
        rows = now
        adapter.notifyDataSetChanged()
        note.text = if (now.isEmpty() && ifNone != null) ui.getString(ifNone) else ""
    }

    private fun keyboard(shown: Boolean) {
        val keys = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        if (shown) keys.showSoftInput(field, 0) else keys.hideSoftInputFromWindow(field.windowToken, 0)
    }

    private fun label(size: Float, color: Int) = TextView(ui).apply {
        textSize = size
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(ui.tint(color))
    }

    private fun dp(value: Int) = (value * ui.resources.displayMetrics.density).toInt()
}
