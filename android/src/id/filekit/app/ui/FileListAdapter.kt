package id.filekit.app.ui

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.FileEntry
import id.filekit.app.core.formatSize

/** Plain framework adapter (ListView), so no RecyclerView/AndroidX is needed. */
class FileListAdapter(private val context: Context) : BaseAdapter() {

    private var items: List<FileEntry> = emptyList()

    fun submit(newItems: List<FileEntry>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val row = (convertView as? LinearLayout) ?: createRow()
        val entry = items[position]
        val title = row.getChildAt(0) as TextView
        val subtitle = row.getChildAt(1) as TextView
        title.text = if (entry.isDirectory) "\uD83D\uDCC1  ${entry.name}" else "\uD83D\uDCC4  ${entry.name}"
        subtitle.text = if (entry.isDirectory) context.getString(R.string.folder) else formatSize(entry.sizeBytes)
        return row
    }

    private fun createRow(): LinearLayout {
        val pad = context.dp(16)
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, context.dp(10), pad, context.dp(10))
            addView(TextView(context).apply {
                textSize = 16f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(context.color(R.color.text))
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            addView(TextView(context).apply {
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(context.color(R.color.muted))
            })
        }
    }
}
