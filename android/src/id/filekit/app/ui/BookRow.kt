package id.filekit.app.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.books.Book
import id.filekit.app.core.books.Books

/** A book with its cover, "Page 87 of 240" and when it was last read; a tap goes on reading. */
fun Context.bookRow(books: Books, book: Book, onOpen: () -> Unit, onRemove: (() -> Unit)? = null) = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL
    setPadding(dp(12), dp(10), dp(if (onRemove == null) 12 else 4), dp(10))
    isClickable = true
    isFocusable = true
    showTouch()
    setOnClickListener { onOpen() }
    addView(ImageView(context).apply {
        val cover = books.cover(book.id).takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) }
        if (cover != null) setImageBitmap(cover) else setImageResource(R.drawable.ic_tool_book)
        scaleType = if (cover != null) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.CENTER_INSIDE
        background = rounded(color(R.color.panel2), 6, color(R.color.border))
        clipToOutline = true
    }, LinearLayout.LayoutParams(dp(48), dp(66)))
    addView(LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), 0, 0, 0)
        addView(TextView(context).apply {
            text = book.title
            textSize = 15f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text))
        })
        addView(TextView(context).apply {
            text = getString(R.string.book_page, book.page + 1, book.pages)
            textSize = 14f
            setTextColor(color(R.color.accent_text))
            setPadding(0, dp(2), 0, 0)
        })
        addView(TextView(context).apply {
            val now = System.currentTimeMillis()
            text = if (now - book.at in 0 until DateUtils.MINUTE_IN_MILLIS) getString(R.string.book_just_now)
            else DateUtils.getRelativeTimeSpanString(book.at, now, DateUtils.MINUTE_IN_MILLIS)
            textSize = 12f
            setTextColor(color(R.color.muted))
        })
    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    if (onRemove != null) addView(iconButton(R.drawable.ic_close, getString(R.string.book_remove)) { onRemove() })
}
