package id.filekit.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.FileEntry
import id.filekit.app.core.formatSize

/** Plain framework adapter (ListView), so no RecyclerView/AndroidX is needed. */
class FileListAdapter(private val context: Context) : BaseAdapter() {

    private var items: List<FileEntry> = emptyList()

    /** Paths of the selected entries; empty when not in selection mode. */
    val selected = linkedSetOf<String>()

    fun submit(newItems: List<FileEntry>) {
        items = newItems
        selected.retainAll(newItems.map { it.path }.toSet())
        notifyDataSetChanged()
    }

    fun toggle(entry: FileEntry) {
        if (!selected.remove(entry.path)) selected += entry.path
        notifyDataSetChanged()
    }

    fun selectAll() {
        selected += items.map { it.path }
        notifyDataSetChanged()
    }

    fun clearSelection() {
        selected.clear()
        notifyDataSetChanged()
    }

    /** The files of the folder as they are listed, without its folders. */
    fun files(): List<java.io.File> = items.filterNot { it.isDirectory }.map { java.io.File(it.path) }

    fun selectedEntries(): List<FileEntry> = items.filter { it.path in selected }

    override fun getCount() = items.size
    override fun getItem(position: Int) = items[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val row = (convertView as? LinearLayout) ?: createRow()
        val entry = items[position]
        val isSelected = entry.path in selected
        val icon = row.getChildAt(0) as ImageView
        val texts = row.getChildAt(1) as LinearLayout
        icon.setImageResource(
            when {
                isSelected -> R.drawable.ic_check
                entry.isDirectory -> R.drawable.ic_folder
                else -> R.drawable.ic_file
            },
        )
        icon.background = if (isSelected) context.rounded(context.color(R.color.accent), 8) else null
        icon.imageTintList = ColorStateList.valueOf(
            context.color(if (isSelected) R.color.on_accent else R.color.accent_text),
        )
        (texts.getChildAt(0) as TextView).text = entry.name
        (texts.getChildAt(1) as TextView).text =
            if (entry.isDirectory) context.getString(R.string.folder) else formatSize(entry.sizeBytes)
        row.setBackgroundColor(if (isSelected) context.color(R.color.accent_bg) else 0)
        return row
    }

    private fun createRow(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(12), context.dp(10), context.dp(16), context.dp(10))
        addView(ImageView(context).apply {
            setPadding(context.dp(3), context.dp(3), context.dp(3), context.dp(3))
        }, LinearLayout.LayoutParams(context.dp(30), context.dp(30)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), 0, 0, 0)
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
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }
}
