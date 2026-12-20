package id.filekit.app.ui

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.FileEntry
import id.filekit.app.core.FileRepository
import java.io.File

/** Files tab: path bar and folder listing. */
class FilesView(
    context: Context,
    private val root: File,
    start: File,
    private val onFile: (FileEntry) -> Unit,
) : LinearLayout(context) {

    private val repository = FileRepository()
    private val adapter = FileListAdapter(context)

    var current: File = start
        private set

    private val pathView = TextView(context).apply {
        textSize = 12f
        typeface = Typeface.MONOSPACE
        setTextColor(context.color(R.color.accent_text))
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.START
        setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
        background = context.rounded(context.color(R.color.panel), 8, context.color(R.color.border))
    }

    private val emptyView = TextView(context).apply {
        text = context.getString(R.string.empty_folder)
        gravity = Gravity.CENTER
        setTextColor(context.color(R.color.muted))
        setPadding(0, context.dp(48), 0, 0)
    }

    init {
        orientation = VERTICAL
        val list = ListView(context).apply {
            adapter = this@FilesView.adapter
            emptyView = this@FilesView.emptyView
            divider = null
            background = context.cardBackground()
            clipToOutline = true
            setOnItemClickListener { _, _, position, _ ->
                val entry = this@FilesView.adapter.getItem(position)
                if (entry.isDirectory) open(File(entry.path)) else onFile(entry)
            }
        }
        addView(pathView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            setMargins(context.dp(16), 0, context.dp(16), context.dp(12))
        })
        addView(emptyView)
        // Bottom margin leaves room above the bottom bar.
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
            setMargins(context.dp(16), 0, context.dp(16), context.dp(16))
        })
        open(start)
    }

    fun open(dir: File) {
        current = dir
        pathView.text = dir.absolutePath
        // Small folders are fine on the main thread for now; the job engine (#6)
        // takes the heavy work.
        adapter.submit(repository.list(dir))
    }

    fun refresh() = open(current)

    /** Go to the parent folder; false when already at the root. */
    fun up(): Boolean {
        val parent = repository.parentOf(current, root) ?: return false
        open(parent)
        return true
    }
}
