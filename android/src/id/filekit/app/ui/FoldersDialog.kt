package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.FolderFiles
import id.filekit.app.core.Tools
import id.filekit.app.core.archive.ArchiveOps
import id.filekit.app.core.compress.CompressAllTask
import id.filekit.app.core.convert.Format
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.meta.Metadata
import java.io.File

/**
 * Tools for everything inside the selected folders: counts the files, then offers the tools that
 * fit each kind, with the number of files they will use.
 */
class FoldersDialog(private val activity: Activity, private val onTool: (id: String, files: List<File>) -> Unit) {

    private class Kind(val title: Int, val files: List<File>, val tools: List<String>)

    fun start(selected: List<File>) {
        val ctx = activity
        val about = TextView(ctx).apply {
            textSize = 13f
            setTextColor(ctx.color(R.color.muted))
            setPadding(ctx.dp(4), ctx.dp(8), 0, 0)
        }
        val kinds = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val subfolders = Switch(ctx).apply {
            setText(R.string.folders_sub)
            isChecked = true
            textSize = 15f
            setTextColor(ctx.color(R.color.text))
            setPadding(ctx.dp(4), ctx.dp(8), 0, ctx.dp(2))
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(4), ctx.dp(20), ctx.dp(8))
            addView(subfolders)
            addView(about)
            addView(kinds)
            addView(TextView(ctx).apply {
                setText(R.string.folders_note)
                textSize = 13f
                setTextColor(ctx.color(R.color.muted))
                setPadding(ctx.dp(4), ctx.dp(16), 0, 0)
            })
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.tool_folders)
            .setView(ScrollView(ctx).apply { addView(body) })
            .setNegativeButton(android.R.string.cancel, null)
            .show()

        fun show(found: FolderFiles, list: List<Kind>) {
            val skipped = found.files.size - list.flatMap { it.files }.toSet().size
            fun count(id: Int, n: Int) = if (n == 0) null else ctx.resources.getQuantityString(id, n, n)
            about.text = listOfNotNull(
                count(R.plurals.folders_found, found.files.size) ?: ctx.getString(R.string.folders_none),
                count(R.plurals.folders_skipped, skipped),
                count(R.plurals.folders_links, found.links),
                count(R.plurals.folders_unreadable, found.unreadable),
                if (found.more) ctx.getString(R.string.folders_more, found.files.size) else null,
            ).joinToString(" · ")
            kinds.removeAllViews()
            for (kind in list) {
                kinds.addView(ctx.sectionLabel(ctx.resources.getQuantityString(kind.title, kind.files.size, kind.files.size)))
                for (id in kind.tools) kinds.addView(row(id) {
                    dialog.dismiss()
                    onTool(id, kind.files)
                })
            }
        }

        var latest = 0
        fun count() {
            val turn = ++latest
            kinds.removeAllViews()
            about.setText(R.string.folders_reading)
            val deep = subfolders.isChecked
            Thread {
                val found = FolderFiles.find(selected, deep)
                val list = kinds(Registry.get(ctx), found.files)
                ctx.runOnUiThread { if (dialog.isShowing && turn == latest) show(found, list) }
            }.start()
        }
        subfolders.setOnCheckedChangeListener { _, _ -> count() }
        count()
    }

    private fun kinds(registry: Registry, files: List<File>): List<Kind> {
        val formats = files.associateWith(registry::formatOf)
        fun those(fits: (Format) -> Boolean) = files.filter { formats[it]?.let(fits) == true }
        val images = those { it.kind == "image" }
        val pdfs = those { it.id == "pdf" }
        val audio = those { it.kind == "audio" }
        val videos = those { it.kind == "video" }
        val compressible = files.filterTo(LinkedHashSet()) { CompressAllTask.partOf(registry, it) != null }
        // Everything in one job, if there is more than one kind; else the row of the kind has the tool.
        val mixed = listOf(images, pdfs, audio, videos).none { it.toSet().containsAll(compressible) }
        return listOf(
            Kind(R.plurals.folders_images, images, listOfNotNull("convert", "compress".takeIf { images.any(compressible::contains) }, "images", "images_to_pdf", "slideshow")),
            Kind(R.plurals.folders_pdfs, pdfs, (if (pdfs.size == 1) listOf("split_pdf", "pdf_pages") else listOf("merge_pdf")) +
                listOf("pdf_to_images", "compress", "protect_pdf", "unlock_pdf", "number_pdf", "watermark_pdf", "redact_pdf", "sign_pdf")),
            Kind(R.plurals.folders_audio, audio, listOf("audio", "compress")),
            Kind(R.plurals.folders_videos, videos, listOf("video", "frames", "compress")),
            Kind(R.plurals.folders_compressible, if (mixed) compressible.toList() else emptyList(), listOf("compress")),
            Kind(R.plurals.folders_archives, those { it.kind == "archive" && ArchiveOps.formatOf(it.id) != null }, listOf("extract", "convert")),
            Kind(R.plurals.folders_metadata, those { Metadata.supports(it.id) }, listOf("metadata")),
        ).filter { it.files.isNotEmpty() }
    }

    private fun row(id: String, onClick: () -> Unit): TextView {
        val tool = Tools.all.first { it.id == id }
        return TextView(activity).apply {
            setText(tool.name)
            textSize = 15f
            gravity = Gravity.CENTER_VERTICAL
            minHeight = activity.dp(48)
            setTextColor(activity.color(R.color.text))
            setPadding(activity.dp(12), 0, activity.dp(12), 0)
            compoundDrawablePadding = activity.dp(12)
            val icon = activity.getDrawable(tool.icon)?.mutate()?.apply {
                setTint(activity.color(R.color.accent_text))
                setBounds(0, 0, activity.dp(22), activity.dp(22))
            }
            setCompoundDrawablesRelative(icon, null, null, null)
            background = activity.rounded(activity.color(R.color.panel), 10, activity.color(R.color.border))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = activity.dp(6) }
            setOnClickListener { onClick() }
        }
    }
}
