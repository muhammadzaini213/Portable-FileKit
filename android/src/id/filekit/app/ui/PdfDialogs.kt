package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.compress.CompressOptions
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.pdf.PageEdit
import id.filekit.app.core.pdf.PageRanges
import id.filekit.app.core.pdf.PdfEncrypted
import id.filekit.app.core.pdf.PdfPageSize
import id.filekit.app.core.pdf.PdfRender
import id.filekit.app.core.pdf.PdfUnreadable
import id.filekit.app.core.pdf.SplitPdfTask
import java.io.File
import java.util.concurrent.Executors

private fun pdfMuted(activity: Activity, text: String, top: Int = 8) = TextView(activity).apply {
    this.text = text
    textSize = 13f
    setTextColor(activity.color(R.color.muted))
    setPadding(activity.dp(4), activity.dp(top), 0, activity.dp(4))
}

private fun pdfBody(activity: Activity) = LinearLayout(activity).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(activity.dp(20), activity.dp(4), activity.dp(20), activity.dp(8))
}

private fun pdfSwitch(activity: Activity, label: String, on: Boolean) = Switch(activity).apply {
    text = label
    isChecked = on
    textSize = 15f
    setTextColor(activity.color(R.color.text))
    setPadding(activity.dp(4), activity.dp(14), 0, activity.dp(2))
}

private fun pdfNumber(activity: Activity, hint: String) = EditText(activity).apply {
    inputType = InputType.TYPE_CLASS_NUMBER
    isSingleLine = true
    this.hint = hint
    setTextColor(activity.color(R.color.text))
    setHintTextColor(activity.color(R.color.muted))
}

private fun pdfToast(activity: Activity, text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

private fun isPdf(activity: Activity, file: File) = Registry.get(activity).formatOf(file)?.id == "pdf"

/** Images → PDF: page size choice. */
class PdfImagesToPdfDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, size: PdfPageSize) -> Unit,
) {
    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val images = files.filter { it.isFile && registry.formatOf(it)?.kind == "image" }
        val skipped = files.size - images.size
        if (images.isEmpty()) return pdfToast(activity, activity.getString(R.string.pdf_images_none))
        if (skipped > 0) pdfToast(activity, activity.resources.getQuantityString(R.plurals.pdf_images_skipped, skipped, skipped))
        var size = PdfPageSize.A4
        val body = pdfBody(activity)
        body.addView(pdfMuted(activity, activity.getString(R.string.pdf_images_note)))
        body.addView(activity.sectionLabel(activity.getString(R.string.pdf_page_size)))
        body.addView(activity.chipGroup(listOf(
            activity.getString(R.string.pdf_size_a4),
            activity.getString(R.string.pdf_size_letter),
            activity.getString(R.string.pdf_size_fit),
        ), 0) { size = PdfPageSize.values()[it] })
        AlertDialog.Builder(activity)
            .setTitle(activity.resources.getQuantityString(R.plurals.pdf_images_title, images.size, images.size))
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton(R.string.pdf_create) { _, _ -> onApply(images, size) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/** PDF → images: DPI choice, one PNG per page. */
class PdfToImagesDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, dpi: Int) -> Unit,
) {
    fun start(files: List<File>) {
        val pdfs = files.filter { it.isFile && isPdf(activity, it) }
        val skipped = files.size - pdfs.size
        if (pdfs.isEmpty()) return pdfToast(activity, activity.getString(R.string.pdf_only_none))
        if (skipped > 0) pdfToast(activity, activity.resources.getQuantityString(R.plurals.pdf_only_skipped, skipped, skipped))
        var dpi = 150
        val body = pdfBody(activity)
        body.addView(pdfMuted(activity, activity.getString(R.string.pdf_dpi_note)))
        body.addView(activity.sectionLabel(activity.getString(R.string.pdf_dpi)))
        body.addView(activity.chipGroup(listOf("72", "150", "300"), 1) { dpi = listOf(72, 150, 300)[it] })
        AlertDialog.Builder(activity)
            .setTitle(activity.resources.getQuantityString(R.plurals.pdf_to_images_title, pdfs.size, pdfs.size))
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton(R.string.pdf_convert) { _, _ -> onApply(pdfs, dpi) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/** Merge PDFs in the shown order. */
class MergePdfDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>) -> Unit,
) {
    fun start(files: List<File>) {
        val pdfs = files.filter { it.isFile && isPdf(activity, it) }
        val skipped = files.size - pdfs.size
        if (pdfs.size < 2) return pdfToast(activity, activity.getString(R.string.pdf_merge_none))
        if (skipped > 0) pdfToast(activity, activity.resources.getQuantityString(R.plurals.pdf_only_skipped, skipped, skipped))
        val body = pdfBody(activity)
        body.addView(pdfMuted(activity, activity.getString(R.string.pdf_merge_order)))
        pdfs.forEachIndexed { i, f ->
            body.addView(TextView(activity).apply {
                text = "${i + 1}. ${f.name}"
                textSize = 14f
                setTextColor(activity.color(R.color.text))
                setPadding(activity.dp(4), activity.dp(6), 0, activity.dp(6))
            })
        }
        AlertDialog.Builder(activity)
            .setTitle(activity.resources.getQuantityString(R.plurals.pdf_merge_title, pdfs.size, pdfs.size))
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton(R.string.pdf_merge) { _, _ -> onApply(pdfs) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/** Split one PDF: each page, every N pages, or extract typed ranges. */
class SplitPdfDialog(
    private val activity: Activity,
    private val onApply: (file: File, mode: SplitPdfTask.Mode, pagesPerFile: Int, range: String) -> Unit,
) {
    fun start(files: List<File>) {
        val pdfs = files.filter { it.isFile && isPdf(activity, it) }
        if (pdfs.size != 1) return pdfToast(activity, activity.getString(R.string.pdf_split_one))
        val file = pdfs.first()
        val count = try {
            PdfRender.pageCount(file)
        } catch (e: Exception) {
            return pdfToast(activity, activity.getString(R.string.job_error_pdf_unreadable))
        }
        if (count <= 0) return pdfToast(activity, activity.getString(R.string.job_error_pdf_unreadable))
        var mode = SplitPdfTask.Mode.EACH
        val body = pdfBody(activity)
        body.addView(pdfMuted(activity, activity.resources.getQuantityString(R.plurals.pdf_page_count, count, count)))
        body.addView(activity.sectionLabel(activity.getString(R.string.pdf_split_mode)))
        val everyInput = pdfNumber(activity, activity.getString(R.string.pdf_split_n)).apply {
            setText("2"); visibility = View.GONE
        }
        val rangeInput = pdfNumber(activity, activity.getString(R.string.pdf_split_range_hint)).apply {
            visibility = View.GONE
        }
        body.addView(activity.chipGroup(listOf(
            activity.getString(R.string.pdf_split_each),
            activity.getString(R.string.pdf_split_every),
            activity.getString(R.string.pdf_split_extract),
        ), 0) { i ->
            mode = SplitPdfTask.Mode.values().let { listOf(it[0], it[1], it[2]) }[i]
            everyInput.visibility = if (mode == SplitPdfTask.Mode.EVERY) View.VISIBLE else View.GONE
            rangeInput.visibility = if (mode == SplitPdfTask.Mode.EXTRACT) View.VISIBLE else View.GONE
        })
        body.addView(everyInput)
        body.addView(rangeInput)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.pdf_split_title)
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton(R.string.pdf_split_action, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            when (mode) {
                SplitPdfTask.Mode.EACH -> { dialog.dismiss(); onApply(file, mode, 1, "") }
                SplitPdfTask.Mode.EVERY -> {
                    val n = everyInput.text.toString().toIntOrNull() ?: 0
                    if (n < 1 || n > count) {
                        everyInput.error = activity.getString(R.string.pdf_split_n_error, count)
                        return@setOnClickListener
                    }
                    dialog.dismiss()
                    onApply(file, mode, n, "")
                }
                SplitPdfTask.Mode.EXTRACT -> {
                    val text = rangeInput.text.toString().trim()
                    try {
                        PageRanges.parse(text, count)
                    } catch (e: PageRanges.BadRange) {
                        rangeInput.error = activity.getString(R.string.job_error_pdf_bad_range, count)
                        return@setOnClickListener
                    }
                    dialog.dismiss()
                    onApply(file, mode, 1, text)
                }
            }
        }
    }
}

/** Page editor: thumbnails with rotate, move up/down and delete. */
class PdfEditDialog(
    private val activity: Activity,
    private val onApply: (file: File, edits: List<PageEdit>) -> Unit,
) {
    private class Item(var page: Int, var rotation: Int = 0)

    fun start(files: List<File>) {
        val pdfs = files.filter { it.isFile && isPdf(activity, it) }
        if (pdfs.size != 1) return pdfToast(activity, activity.getString(R.string.pdf_edit_one))
        val file = pdfs.first()
        val count = try {
            PdfRender.pageCount(file)
        } catch (e: Exception) {
            return pdfToast(activity, activity.getString(R.string.job_error_pdf_unreadable))
        }
        if (count <= 0) return pdfToast(activity, activity.getString(R.string.job_error_pdf_unreadable))
        val items = (0 until count).map { Item(it) }.toMutableList()
        val ctx = activity
        val body = pdfBody(ctx)
        body.addView(pdfMuted(ctx, ctx.getString(R.string.pdf_edit_note)))
        val rows = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        body.addView(rows)
        val worker = Executors.newSingleThreadExecutor()

        fun button(label: String, description: String, run: () -> Unit) = TextView(ctx).apply {
            text = label
            contentDescription = description
            textSize = 20f
            gravity = Gravity.CENTER
            minWidth = ctx.dp(44)
            minHeight = ctx.dp(44)
            setTextColor(ctx.color(R.color.accent_text))
            setPadding(ctx.dp(8), ctx.dp(8), ctx.dp(8), ctx.dp(8))
            isClickable = true
            setOnClickListener { run() }
        }

        lateinit var dialog: AlertDialog
        fun rebuild() {
            rows.removeAllViews()
            items.forEachIndexed { index, item ->
                val thumb = ImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    background = ctx.rounded(ctx.color(R.color.panel2), 6, ctx.color(R.color.border))
                    rotation = item.rotation.toFloat()
                }
                val label = TextView(ctx).apply {
                    text = ctx.getString(R.string.pdf_page_n, item.page + 1) +
                        if (item.rotation != 0) "  ↻ ${item.rotation}°" else ""
                    textSize = 14f
                    setTextColor(ctx.color(R.color.text))
                    setPadding(ctx.dp(10), 0, 0, 0)
                }
                val row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, ctx.dp(6), 0, ctx.dp(6))
                    addView(thumb, LinearLayout.LayoutParams(ctx.dp(68), ctx.dp(88)))
                    addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    addView(button("↻", ctx.getString(R.string.pdf_rotate)) {
                        item.rotation = (item.rotation + 90) % 360
                        rebuild()
                    })
                    addView(button("↑", ctx.getString(R.string.pdf_move_up)) {
                        if (index > 0) {
                            val tmp = items[index - 1]; items[index - 1] = item; items[index] = tmp
                            rebuild()
                        }
                    })
                    addView(button("↓", ctx.getString(R.string.pdf_move_down)) {
                        if (index < items.size - 1) {
                            val tmp = items[index + 1]; items[index + 1] = item; items[index] = tmp
                            rebuild()
                        }
                    })
                    addView(button("✕", ctx.getString(R.string.pdf_delete_page)) {
                        items.removeAt(index)
                        rebuild()
                    })
                }
                rows.addView(row)
                val page = item.page
                worker.execute {
                    val bmp: Bitmap? = PdfRender.thumbnail(file, page, 180)
                    ctx.runOnUiThread {
                        if (bmp != null && thumb.parent != null) thumb.setImageBitmap(bmp)
                    }
                }
            }
        }
        rebuild()

        dialog = AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.pdf_edit_title, count, count))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.pdf_apply, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.setOnDismissListener { worker.shutdownNow() }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            if (items.isEmpty()) return@setOnClickListener pdfToast(ctx, ctx.getString(R.string.pdf_keep_page))
            dialog.dismiss()
            onApply(file, items.map { PageEdit(it.page, it.rotation) })
        }
    }
}

/** PDF compression: High / Medium / Low, Remove metadata, Keep original, optional greyscale. */
class PdfCompressDialog(
    private val activity: Activity,
    private val onCompress: (files: List<File>, options: CompressOptions) -> Unit,
) {
    fun start(files: List<File>) {
        val pdfs = files.filter { it.isFile && isPdf(activity, it) }
        val skipped = files.size - pdfs.size
        if (pdfs.isEmpty()) return pdfToast(activity, activity.getString(R.string.pdf_only_none))
        if (skipped > 0) pdfToast(activity, activity.resources.getQuantityString(R.plurals.pdf_only_skipped, skipped, skipped))
        val ctx = activity
        var level = Level.MEDIUM
        val body = pdfBody(ctx)
        body.addView(pdfMuted(ctx, ctx.getString(R.string.pdf_compress_note)))
        body.addView(ctx.sectionLabel(ctx.getString(R.string.compress_level)))
        val cards = mutableMapOf<Level, LinearLayout>()
        val grey = pdfSwitch(ctx, ctx.getString(R.string.pdf_greyscale), false).apply { visibility = View.GONE }
        fun select(l: Level) {
            level = l
            cards.forEach { (k, v) -> v.isSelected = k == l; ctx.styleSelectable(v, 12) }
            grey.visibility = if (l == Level.LOW) View.VISIBLE else View.GONE
        }
        val rows = listOf(
            Triple(Level.HIGH, R.string.compress_high, R.string.compress_high_pdf_hint),
            Triple(Level.MEDIUM, R.string.compress_medium, R.string.compress_medium_pdf_hint),
            Triple(Level.LOW, R.string.compress_low, R.string.compress_low_pdf_hint),
        )
        for ((l, title, hint) in rows) {
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
                addView(TextView(ctx).apply {
                    text = ctx.getString(title)
                    textSize = 15f
                    setTextColor(ctx.color(R.color.text))
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                })
                addView(pdfMuted(ctx, ctx.getString(hint), top = 0))
                setOnClickListener { select(l) }
            }
            cards[l] = card
            body.addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(8) })
        }
        body.addView(grey)
        val strip = pdfSwitch(ctx, ctx.getString(R.string.image_strip), true)
        val keep = pdfSwitch(ctx, ctx.getString(R.string.compress_keep), true)
        body.addView(strip)
        body.addView(keep)
        val keepHint = pdfMuted(ctx, ctx.getString(R.string.compress_keep_on))
        body.addView(keepHint)
        keep.setOnCheckedChangeListener { _, on ->
            keepHint.setText(if (on) R.string.compress_keep_on else R.string.compress_keep_off)
        }
        select(Level.MEDIUM)
        AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.compress_pdf_title, pdfs.size, pdfs.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.compress) { _, _ ->
                onCompress(pdfs, CompressOptions(
                    level = level,
                    stripMetadata = strip.isChecked,
                    keepOriginal = keep.isChecked,
                    greyscale = level == Level.LOW && grey.isChecked,
                ))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
