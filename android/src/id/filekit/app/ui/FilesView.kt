package id.filekit.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.FileEntry
import id.filekit.app.core.FileRepository
import java.io.File

/**
 * Files tab: path bar, folder listing and multi-select. Long-press starts selection;
 * while selecting, a tap toggles an item and the selection bar offers the actions.
 */
class FilesView(
    context: Context,
    private val root: File,
    start: File,
    private val actions: FileActions,
    private val onOpenTrash: () -> Unit,
    private val onSelectionChanged: (Boolean) -> Unit,
) : LinearLayout(context) {

    private val repository = FileRepository()
    private val adapter = FileListAdapter(context)

    var current: File = start
        private set

    val isSelecting get() = adapter.selected.isNotEmpty()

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

    private val countView = TextView(context).apply {
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(context.color(R.color.on_accent))
        setPadding(context.dp(4), 0, 0, 0)
    }
    private fun barAction(icon: Int, label: Int, run: () -> Unit): View =
        context.iconButton(icon, context.getString(label)) { run() }
            .apply { imageTintList = ColorStateList.valueOf(context.color(R.color.on_accent)) }

    private val renameButton = barAction(R.drawable.ic_edit, R.string.rename) {
        selectedFiles().singleOrNull()?.let { actions.rename(it) { clearSelection(); refresh() } }
    }

    private val selectionBar: LinearLayout = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = context.rounded(context.color(R.color.accent), 14)
        setPadding(context.dp(4), context.dp(2), context.dp(4), context.dp(2))
        visibility = GONE
        val action = ::barAction
        addView(action(R.drawable.ic_close, R.string.close) { clearSelection() })
        addView(countView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(action(R.drawable.ic_select_all, R.string.select_all) { adapter.selectAll(); onSelection() })
        addView(action(R.drawable.ic_share, R.string.share) { actions.share(selectedFiles()) })
        addView(renameButton)
        addView(action(R.drawable.ic_delete, R.string.delete) {
            actions.moveToTrash(selectedFiles()) { clearSelection(); refresh() }
        })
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
                when {
                    isSelecting -> toggle(entry)
                    entry.isDirectory -> open(File(entry.path))
                    else -> actions.open(File(entry.path))
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                toggle(this@FilesView.adapter.getItem(position))
                true
            }
        }
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(pathView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(context.iconButton(R.drawable.ic_delete, context.getString(R.string.trash)) { onOpenTrash() }
                .apply { imageTintList = ColorStateList.valueOf(context.color(R.color.muted)) })
        }, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            setMargins(context.dp(16), 0, context.dp(4), context.dp(8))
        })
        addView(emptyView)
        addView(list, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f).apply {
            setMargins(context.dp(16), 0, context.dp(16), context.dp(12))
        })
        addView(selectionBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            setMargins(context.dp(12), 0, context.dp(12), context.dp(12))
        })
        open(start)
    }

    fun open(dir: File) {
        current = dir
        pathView.text = dir.absolutePath
        adapter.clearSelection()
        onSelection()
        // Small folders are fine on the main thread for now; the job engine (#6)
        // takes the heavy work.
        adapter.submit(repository.list(dir))
    }

    fun refresh() {
        adapter.submit(repository.list(current))
        onSelection()
    }

    fun clearSelection() {
        adapter.clearSelection()
        onSelection()
    }

    /** Go to the parent folder; false when already at the root. */
    fun up(): Boolean {
        val parent = repository.parentOf(current, root) ?: return false
        open(parent)
        return true
    }

    fun selectedFiles(): List<File> = adapter.selectedEntries().map { File(it.path) }

    private fun toggle(entry: FileEntry) {
        adapter.toggle(entry)
        onSelection()
    }

    private fun onSelection() {
        val count = adapter.selected.size
        selectionBar.visibility = if (count > 0) VISIBLE else GONE
        countView.text = context.getString(R.string.selected_count, count)
        renameButton.visibility = if (count == 1) VISIBLE else GONE
        onSelectionChanged(count > 0)
    }
}
