package id.filekit.app

import android.app.AlertDialog
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import id.filekit.app.core.books.Book
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.bookRow
import id.filekit.app.ui.cardBackground
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.topBar

/** "Continue reading": every book that was opened, the last one first (spec/READER.md). */
class BooksActivity : BaseActivity() {

    private val books by lazy { ReaderActivity.books(this) }
    private var shown = emptyList<Book>()

    private val rows = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val book = shown[position]
            return bookRow(books, book, onOpen = { ReaderActivity.open(this@BooksActivity, book) }, onRemove = { confirmRemove(book) })
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val empty = TextView(this).apply {
            setText(R.string.books_empty)
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.muted))
            background = cardBackground()
            setPadding(dp(16), dp(32), dp(16), dp(32))
        }
        val list = ListView(this).apply {
            adapter = rows
            divider = null
            background = cardBackground()
            clipToOutline = true
            emptyView = empty
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(getString(R.string.tool_books), wordmark = false) { finish() })
            addView(FrameLayout(context).apply {
                setPadding(dp(16), 0, dp(16), dp(16))
                val wide = FrameLayout.LayoutParams.MATCH_PARENT
                val high = FrameLayout.LayoutParams.WRAP_CONTENT
                addView(empty, FrameLayout.LayoutParams(wide, high))
                addView(list, FrameLayout.LayoutParams(wide, high))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    override fun onResume() {
        super.onResume()
        show()
    }

    private fun show() {
        shown = books.list()
        rows.notifyDataSetChanged()
    }

    private fun confirmRemove(book: Book) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.book_remove_confirm, book.title))
            .setPositiveButton(R.string.book_remove) { _, _ -> books.remove(book.id); show() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
