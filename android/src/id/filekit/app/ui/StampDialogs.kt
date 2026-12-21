package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.pdf.PdfStamp
import id.filekit.app.core.pdf.Stamp
import id.filekit.app.core.pdf.StampHorizontal
import id.filekit.app.core.pdf.StampVertical
import java.io.File

// Page numbers and a watermark for many PDFs at once (#40), with the options of pdf.js in the
// desktop app.

private const val POINTS_PER_MM = 72 / 25.4

private fun stampBody(a: Activity) = LinearLayout(a).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(a.dp(20), a.dp(4), a.dp(20), a.dp(8))
}

private fun stampField(a: Activity, value: String, number: Boolean, hint: String = "") = EditText(a).apply {
    inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
    isSingleLine = true
    setText(value)
    this.hint = hint
    setTextColor(a.color(R.color.text))
    setHintTextColor(a.color(R.color.muted))
}

private fun stampNote(a: Activity, text: Int) = TextView(a).apply {
    setText(text)
    textSize = 13f
    setTextColor(a.color(R.color.muted))
    setPadding(a.dp(4), a.dp(12), 0, a.dp(4))
}

private fun pdfsOf(a: Activity, files: List<File>): List<File> {
    val registry = Registry.get(a)
    return files.filter { it.isFile && registry.formatOf(it)?.id == "pdf" }
}

/** A whole number from [field] between [min] and [max]; else the field shows why not. */
private fun whole(a: Activity, field: EditText, min: Int, max: Int): Int? {
    val value = field.text.toString().trim().toIntOrNull()?.takeIf { it in min..max }
    if (value == null) field.error = a.getString(R.string.stamp_bad_number, min, max)
    return value
}

private fun show(a: Activity, title: String, body: LinearLayout, yes: Int, onYes: () -> Boolean) {
    val dialog = AlertDialog.Builder(a)
        .setTitle(title)
        .setView(ScrollView(a).apply { addView(body) })
        .setPositiveButton(yes, null)
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { if (onYes()) dialog.dismiss() }
}

/** Page numbers: position, format, first number, size, margin, and a cover without a number. */
class PageNumbersDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, numbers: Stamp.Numbers) -> Unit,
) {
    fun start(files: List<File>) {
        val a = activity
        val pdfs = pdfsOf(a, files)
        if (pdfs.isEmpty()) return Toast.makeText(a, R.string.pdf_only_none, Toast.LENGTH_LONG).show()
        val positions = listOf(
            R.string.stamp_top_left, R.string.stamp_top_centre, R.string.stamp_top_right,
            R.string.stamp_bottom_left, R.string.stamp_bottom_centre, R.string.stamp_bottom_right,
        )
        val formats = listOf("{n}", "{n} / {total}", a.getString(R.string.stamp_page_template))
        var position = 4
        var format = 0
        val body = stampBody(a)
        val start = stampField(a, "1", true)
        val size = stampField(a, "11", true)
        val margin = stampField(a, "10", true)
        val skip = Switch(a).apply {
            setText(R.string.stamp_skip_first)
            textSize = 15f
            setTextColor(a.color(R.color.text))
            setPadding(a.dp(4), a.dp(14), 0, a.dp(2))
        }
        a.skippedNote(files.size - pdfs.size, R.plurals.pdf_only_skipped)?.let(body::addView)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_position)))
        body.addView(a.chipGroup(positions.map(a::getString), position) { position = it })
        body.addView(a.sectionLabel(a.getString(R.string.stamp_format)))
        body.addView(a.chipGroup(listOf("1", "1 / N", a.getString(R.string.stamp_format_page)), format) { format = it })
        body.addView(a.sectionLabel(a.getString(R.string.stamp_start)))
        body.addView(start)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_size)))
        body.addView(size)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_margin)))
        body.addView(margin)
        body.addView(skip)
        body.addView(stampNote(a, R.string.stamp_skip_first_hint))
        body.addView(stampNote(a, R.string.stamp_note))
        val title = a.resources.getQuantityString(R.plurals.stamp_numbers_title, pdfs.size, pdfs.size)
        show(a, title, body, R.string.stamp_numbers_go) {
            val first = whole(a, start, 0, 99999)
            val points = whole(a, size, 6, 72)
            val mm = whole(a, margin, 0, 100)
            if (first == null || points == null || mm == null) return@show false
            onApply(pdfs, Stamp.Numbers(
                vertical = if (position < 3) StampVertical.TOP else StampVertical.BOTTOM,
                horizontal = StampHorizontal.values()[position % 3],
                format = formats[format],
                start = first.toLong(),
                size = points.toDouble(),
                margin = mm * POINTS_PER_MM,
                skipFirst = skip.isChecked,
            ))
            true
        }
    }
}

/** A watermark: text, size, opacity, angle, colour, and all pages or some. */
class WatermarkDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, watermark: Stamp.Watermark) -> Unit,
) {
    fun start(files: List<File>) {
        val a = activity
        val pdfs = pdfsOf(a, files)
        if (pdfs.isEmpty()) return Toast.makeText(a, R.string.pdf_only_none, Toast.LENGTH_LONG).show()
        val colours = PdfStamp.COLOURS.values.toList()
        val colourNames = listOf(
            R.string.stamp_colour_grey, R.string.stamp_colour_red, R.string.stamp_colour_blue,
            R.string.stamp_colour_green, R.string.stamp_colour_black,
        )
        var colour = 0
        var diagonal = true
        val body = stampBody(a)
        val text = stampField(a, a.getString(R.string.stamp_text_default), false).apply {
            filters = arrayOf(android.text.InputFilter.LengthFilter(200))
        }
        val size = stampField(a, "60", true)
        val opacity = stampField(a, "30", true)
        val pages = stampField(a, "", false, a.getString(R.string.stamp_pages_all))
        a.skippedNote(files.size - pdfs.size, R.plurals.pdf_only_skipped)?.let(body::addView)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_text)))
        body.addView(text)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_size)))
        body.addView(size)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_opacity)))
        body.addView(opacity)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_angle)))
        body.addView(a.chipGroup(listOf(a.getString(R.string.stamp_angle_diagonal), a.getString(R.string.stamp_angle_flat)), 0) {
            diagonal = it == 0
        })
        body.addView(a.sectionLabel(a.getString(R.string.stamp_colour)))
        body.addView(a.chipGroup(colourNames.map(a::getString), colour) { colour = it })
        body.addView(a.sectionLabel(a.getString(R.string.stamp_pages)))
        body.addView(pages)
        body.addView(stampNote(a, R.string.stamp_watermark_note))
        val title = a.resources.getQuantityString(R.plurals.stamp_watermark_title, pdfs.size, pdfs.size)
        show(a, title, body, R.string.stamp_watermark_go) {
            val words = text.text.toString().trim()
            val range = pages.text.toString().trim()
            val points = whole(a, size, 6, 300)
            val percent = whole(a, opacity, 5, 100)
            when {
                words.isEmpty() -> text.error = a.getString(R.string.stamp_text_needed)
                range.isNotEmpty() && PdfStamp.chosenPages(range, 0) == null ->
                    pages.error = a.getString(R.string.job_error_stamp_bad_pages)
                points != null && percent != null -> {
                    onApply(pdfs, Stamp.Watermark(
                        text = words,
                        size = points.toDouble(),
                        opacity = percent / 100.0,
                        angle = if (diagonal) 45.0 else 0.0,
                        color = colours[colour],
                        pages = range,
                    ))
                    return@show true
                }
            }
            false
        }
    }
}
