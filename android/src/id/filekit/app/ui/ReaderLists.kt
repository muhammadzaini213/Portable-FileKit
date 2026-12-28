package id.filekit.app.ui

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.pdf.PdfChapter

/** The contents and the bookmarks of a PDF: a list over the page. A pick closes it. */
class ReaderLists(
    private val context: Context,
    private val page: () -> Int,
    private val chapters: () -> List<PdfChapter>,
    private val marks: () -> List<Int>,
    private val onPick: (Int) -> Unit,
    private val onUnmark: (Int) -> Unit,
) {
    private class Row(val text: String, val page: Int, val depth: Int, val here: Boolean, val mark: Boolean)

    private var rows = emptyList<Row>()

    val isOpen get() = view.visibility == View.VISIBLE

    private val adapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val line = old as? LinearLayout ?: LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                // Or the cross would take the taps on the whole line.
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                addView(label(16f, R.color.text), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(label(14f, R.color.muted).apply { setPadding(dp(16), 0, 0, 0) })
                addView(context.iconButton(R.drawable.ic_close, context.getString(R.string.book_unmark)) { onUnmark(it.tag as Int); showMarks() })
            }
            val row = rows[position]
            line.setPadding(context.dp(20 + 18 * minOf(row.depth, 4)), context.dp(10), context.dp(if (row.mark) 4 else 20), context.dp(10))
            (line.getChildAt(0) as TextView).apply {
                text = row.text
                setTextColor(color(if (row.here) R.color.accent_text else R.color.text))
                setTypeface(null, if (row.here) Typeface.BOLD else Typeface.NORMAL)
            }
            (line.getChildAt(1) as TextView).text = (row.page + 1).toString()
            line.getChildAt(2).apply { tag = row.page; visibility = if (row.mark) View.VISIBLE else View.GONE }
            return line
        }
    }

    private val contentsTab = tab(R.string.book_contents) { showContents() }
    private val marksTab = tab(R.string.book_marks) { showMarks() }
    private val note = label(15f, R.color.muted).apply { gravity = Gravity.CENTER; setPadding(dp(32), dp(32), dp(32), dp(32)) }
    private val list = ListView(context).apply {
        adapter = this@ReaderLists.adapter
        divider = null
        setOnItemClickListener { _, _, at, _ -> rows.getOrNull(at)?.let { close(); onPick(it.page) } }
    }

    val view: LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(color(R.color.bg))
        isClickable = true // nothing goes through to the page
        visibility = View.GONE
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            addView(context.iconButton(R.drawable.ic_back, context.getString(R.string.back)) { close() })
            addView(contentsTab)
            addView(marksTab)
        })
        addView(FrameLayout(context).apply {
            addView(list)
            addView(note)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    /** The contents, or the bookmarks if the book has none. */
    fun open() {
        view.visibility = View.VISIBLE
        hideOthers(true)
        if (chapters().isEmpty()) showMarks() else showContents()
    }

    fun close() {
        view.visibility = View.GONE
        hideOthers(false)
    }

    private fun showContents() {
        val all = chapters()
        val here = all.indexOfLast { it.page <= page() }
        show(all.mapIndexed { i, it -> Row(it.title, it.page, it.depth, i == here, false) }, contentsTab, R.string.book_no_contents)
        list.setSelection(maxOf(0, here - 3))
    }

    private fun showMarks() {
        val all = chapters()
        show(marks().map { mark ->
            val chapter = all.lastOrNull { it.page <= mark }?.title
            Row(chapter ?: context.getString(R.string.book_mark_page, mark + 1), mark, 0, mark == page(), true)
        }, marksTab, R.string.book_no_marks)
    }

    private fun show(now: List<Row>, tab: TextView, ifNone: Int) {
        rows = now
        adapter.notifyDataSetChanged()
        note.text = if (now.isEmpty()) context.getString(ifNone) else ""
        for (one in listOf(contentsTab, marksTab)) {
            one.isSelected = one === tab
            one.setTextColor(context.color(if (one === tab) R.color.accent_text else R.color.muted))
        }
    }

    /** A screen reader must not find the page under the list. */
    private fun hideOthers(hidden: Boolean) {
        val all = view.parent as? ViewGroup ?: return
        for (i in 0 until all.childCount) if (all.getChildAt(i) !== view) all.getChildAt(i).importantForAccessibility =
            if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    }

    private fun tab(name: Int, run: () -> Unit) = TextView(context).apply {
        setText(name)
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(10), 0, dp(10), 0)
        isFocusable = true
        setOnClickListener { run() }
    }

    private fun dp(value: Int) = context.dp(value)
    private fun color(id: Int) = context.color(id)

    private fun label(size: Float, tint: Int) = TextView(context).apply {
        textSize = size
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(color(tint))
    }
}
