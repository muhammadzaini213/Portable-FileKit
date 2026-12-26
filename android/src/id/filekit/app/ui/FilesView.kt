package id.filekit.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.FileEntry
import id.filekit.app.core.FileRepository
import id.filekit.app.core.archive.ArchiveOps
import id.filekit.app.core.compress.CompressAllTask
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.meta.Metadata
import id.filekit.app.core.viewer.Viewer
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
    private val onTransfer: (sources: List<File>, destination: File, move: Boolean) -> Unit,
    /** A tool started on the selection: an id of Tools, or "folders" for the files inside folders. */
    private val onTool: (toolId: String, files: List<File>) -> Unit,
) : LinearLayout(context) {

    private val repository = FileRepository()
    private val adapter = FileListAdapter(context)

    var current: File = start
        private set

    val isSelecting get() = adapter.selected.isNotEmpty()

    /** Items picked for Copy or Move, waiting for "Paste here" in another folder. */
    private var pending: Pair<List<File>, Boolean>? = null
    val isPasting get() = pending != null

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
        // Six buttons leave little room on a small screen: smaller letters, never half a word.
        gravity = Gravity.CENTER_VERTICAL
        maxLines = 1
        if (Build.VERSION.SDK_INT >= 26) setAutoSizeTextTypeUniformWithConfiguration(9, 15, 1, TypedValue.COMPLEX_UNIT_SP)
        else textSize = 12f
    }
    private fun barAction(icon: Int, label: Int, run: () -> Unit): View =
        context.iconButton(icon, context.getString(label)) { run() }
            .apply { imageTintList = ColorStateList.valueOf(context.color(R.color.on_accent)) }

    private lateinit var moreButton: View

    private val selectionBar: LinearLayout = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = context.rounded(context.color(R.color.accent), 14)
        setPadding(context.dp(4), context.dp(2), context.dp(4), context.dp(2))
        visibility = GONE
        val action = ::barAction
        addView(action(R.drawable.ic_close, R.string.close) { clearSelection() })
        addView(countView, LayoutParams(0, context.dp(48), 1f))
        addView(action(R.drawable.ic_copy, R.string.copy) { startPaste(move = false) })
        addView(action(R.drawable.ic_move, R.string.move) { startPaste(move = true) })
        addView(action(R.drawable.ic_tool_convert, R.string.convert) { onTool("convert", selectedFiles()) })
        addView(action(R.drawable.ic_delete, R.string.delete) {
            actions.moveToTrash(selectedFiles()) { clearSelection(); refresh() }
        })
        moreButton = action(R.drawable.ic_more, R.string.more) { showMore() }
        addView(moreButton)
    }

    private val pasteText = TextView(context).apply {
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(context.color(R.color.on_accent))
        setPadding(context.dp(4), 0, context.dp(8), 0)
    }

    private val pasteBar: LinearLayout = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = context.rounded(context.color(R.color.accent), 14)
        setPadding(context.dp(4), context.dp(2), context.dp(4), context.dp(2))
        visibility = GONE
        addView(barAction(R.drawable.ic_close, R.string.close) { cancelPaste() })
        addView(pasteText, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(context).apply {
            text = context.getString(R.string.paste_here)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(context.color(R.color.accent))
            background = context.rounded(context.color(R.color.on_accent), 10)
            setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(10))
            isClickable = true
            setOnClickListener { paste() }
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, context.dp(4), context.dp(4), context.dp(4))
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
                    else -> actions.open(File(entry.path), this@FilesView.adapter.files())
                }
            }
            setOnItemLongClickListener { _, _, position, _ ->
                // While a copy/move waits for its destination, taps only navigate.
                if (!isPasting) toggle(this@FilesView.adapter.getItem(position))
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
        addView(pasteBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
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
        onSelectionChanged(count > 0 || isPasting)
    }

    private fun showMore() {
        val files = selectedFiles()
        val single = files.singleOrNull()
        val registry = Registry.get(context)
        // A tool is offered if at least one file fits it; its dialog says what it skips.
        val formats = files.mapNotNull { registry.formatOf(it) }
        val pdfCount = formats.count { it.id == "pdf" }
        val hasImage = formats.any { it.kind == "image" }
        val hasArchive = formats.any { it.kind == "archive" && ArchiveOps.formatOf(it.id) != null }
        val hasAudio = formats.any { it.kind == "audio" }
        val hasVideo = formats.any { it.kind == "video" }
        PopupMenu(context, moreButton).apply {
            menu.add(0, 1, 0, R.string.select_all)
            if (files.any { it.isDirectory }) menu.add(0, 18, 1, R.string.tool_folders)
            else {
                if (files.any { CompressAllTask.partOf(registry, it) != null }) menu.add(0, 5, 1, R.string.tool_compress)
                if (hasImage) {
                    menu.add(0, 4, 1, R.string.tool_images)
                    menu.add(0, 6, 1, R.string.tool_images_to_pdf)
                }
                if (pdfCount >= 2) menu.add(0, 7, 1, R.string.tool_merge_pdf)
                if (pdfCount == 1) {
                    menu.add(0, 8, 1, R.string.tool_split_pdf)
                    menu.add(0, 9, 1, R.string.tool_pdf_pages)
                }
                if (pdfCount >= 1) {
                    menu.add(0, 10, 1, R.string.tool_pdf_to_images)
                    menu.add(0, 16, 1, R.string.tool_protect_pdf)
                    menu.add(0, 17, 1, R.string.tool_unlock_pdf)
                    menu.add(0, 19, 1, R.string.tool_number_pdf)
                    menu.add(0, 20, 1, R.string.tool_watermark_pdf)
                    menu.add(0, 30, 1, R.string.tool_redact_pdf)
                    menu.add(0, 31, 1, R.string.tool_sign_pdf)
                }
                if (hasAudio) menu.add(0, 13, 2, R.string.tool_audio)
                if (hasVideo) menu.add(0, 14, 2, R.string.tool_video)
                if (hasVideo) menu.add(0, 23, 2, R.string.tool_frames)
                if (hasImage) menu.add(0, 24, 2, R.string.tool_slideshow)
                if (formats.any { Metadata.supports(it.id) }) menu.add(0, 15, 2, R.string.tool_metadata)
                if (pdfCount >= 1 || hasImage) menu.add(0, 21, 2, R.string.tool_ocr)
                if (hasImage) menu.add(0, 22, 2, R.string.tool_scan)
                if (hasImage) menu.add(0, 25, 2, R.string.tool_read_codes)
            }
            menu.add(0, 11, 2, R.string.archive_menu)
            if (hasArchive && files.none { it.isDirectory }) menu.add(0, 12, 2, R.string.tool_extract)
            menu.add(0, 3, 2, R.string.share)
            menu.add(0, 42, 2, R.string.transfer_send)
            if (single != null && Viewer.kindOf(registry, single) != null) {
                // Without the plugin a tap already opens another app, so the menu offers the plugin.
                if (registry.installed[Viewer.PLUGIN]?.compatible == true) menu.add(0, 40, 2, R.string.open_with)
                else menu.add(0, 41, 2, R.string.view_in_filekit)
            }
            if (single != null && Viewer.isEpub(single)) {
                if (Viewer.readsBooks(context)) menu.add(0, 40, 2, R.string.open_with) else menu.add(0, 41, 2, R.string.view_in_filekit)
            }
            if (single != null && pdfCount == 1) menu.add(0, 40, 2, R.string.open_with)
            menu.add(0, 2, 3, R.string.rename)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> { adapter.selectAll(); onSelection() }
                    2 -> if (single != null) actions.rename(single) { clearSelection(); refresh() }
                    else RenameDialog(context as android.app.Activity) { clearSelection(); refresh() }.start(files)
                    3 -> actions.share(files)
                    40 -> single?.let(actions::openWith)
                    42 -> onTool("transfer", files)
                    41 -> PluginSheet(context as android.app.Activity).show(Viewer.PLUGIN)
                    4 -> onTool("images", files)
                    5 -> onTool("compress", files)
                    6 -> onTool("images_to_pdf", files)
                    7 -> onTool("merge_pdf", files)
                    8 -> onTool("split_pdf", files)
                    9 -> onTool("pdf_pages", files)
                    10 -> onTool("pdf_to_images", files)
                    11 -> onTool("zip", files)
                    12 -> onTool("extract", files)
                    13 -> onTool("audio", files)
                    14 -> onTool("video", files)
                    15 -> onTool("metadata", files)
                    16 -> onTool("protect_pdf", files)
                    17 -> onTool("unlock_pdf", files)
                    18 -> onTool("folders", files)
                    19 -> onTool("number_pdf", files)
                    20 -> onTool("watermark_pdf", files)
                    30 -> onTool("redact_pdf", files)
                    31 -> onTool("sign_pdf", files)
                    21 -> onTool("ocr", files)
                    22 -> onTool("scan", files)
                    23 -> onTool("frames", files)
                    24 -> onTool("slideshow", files)
                    25 -> onTool("read_codes", files)
                }
                true
            }
        }.show()
    }

    // --- Copy / move: pick items, go to the folder, paste ----------------------

    private fun startPaste(move: Boolean) {
        val files = selectedFiles()
        if (files.isEmpty()) return
        pending = files to move
        val res = if (move) R.plurals.paste_move else R.plurals.paste_copy
        pasteText.text = context.resources.getQuantityString(res, files.size, files.size)
        adapter.clearSelection()
        pasteBar.visibility = VISIBLE
        onSelection()
    }

    fun cancelPaste() {
        pending = null
        pasteBar.visibility = GONE
        onSelection()
    }

    private fun paste() {
        val (files, move) = pending ?: return
        cancelPaste()
        onTransfer(files, current, move)
    }
}
