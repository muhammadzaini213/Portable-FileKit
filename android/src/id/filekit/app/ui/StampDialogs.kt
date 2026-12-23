package id.filekit.app.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.pdf.PdfRender
import id.filekit.app.core.pdf.PdfStamp
import id.filekit.app.core.pdf.RedactBox
import id.filekit.app.core.pdf.Redaction
import id.filekit.app.core.pdf.Stamp
import id.filekit.app.core.pdf.StampHorizontal
import id.filekit.app.core.pdf.StampVertical
import java.io.File

// Page numbers, a watermark of text or a picture, redaction and a drawn signature for many PDFs at
// once (#40), with the options of pdf.js and redact.js in the desktop app.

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

/** The longest side of the picture of a watermark; a larger one is made smaller. */
private const val PICTURE_SIDE = 2000

/** A picture file as pixels for a watermark, at most [PICTURE_SIDE] wide and high; null if it cannot be read. */
private fun picturePixels(file: File): Triple<IntArray, Int, Int>? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > PICTURE_SIDE * 2) sample *= 2
    var bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest > PICTURE_SIDE) {
        val scale = PICTURE_SIDE.toDouble() / longest
        bitmap = Bitmap.createScaledBitmap(bitmap, maxOf(1, (bitmap.width * scale).toInt()), maxOf(1, (bitmap.height * scale).toInt()), true)
    }
    val pixels = IntArray(bitmap.width * bitmap.height)
    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    return Triple(pixels, bitmap.width, bitmap.height)
}

/** A watermark: text (size, colour) or a picture chosen with the PDFs (width), then opacity, angle and pages. */
class WatermarkDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, watermark: Stamp) -> Unit,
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
        val registry = Registry.get(a)
        val picture = files.firstOrNull { it.isFile && registry.formatOf(it)?.kind == "image" }
        // A picture chosen together with the PDFs is most likely what should go on them.
        var ofPicture = picture != null
        val width = stampField(a, "50", true)
        val textPart = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; visibility = if (ofPicture) View.GONE else View.VISIBLE }
        val picturePart = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; visibility = if (ofPicture) View.VISIBLE else View.GONE }
        val note = stampNote(a, if (ofPicture) R.string.stamp_picture_note else R.string.stamp_watermark_note)
        if (picture == null) a.skippedNote(files.size - pdfs.size, R.plurals.pdf_only_skipped)?.let(body::addView)
        else {
            body.addView(a.sectionLabel(a.getString(R.string.stamp_kind)))
            body.addView(a.chipGroup(listOf(a.getString(R.string.stamp_kind_text), a.getString(R.string.stamp_kind_picture, picture.name)), 1) {
                ofPicture = it == 1
                textPart.visibility = if (ofPicture) View.GONE else View.VISIBLE
                picturePart.visibility = if (ofPicture) View.VISIBLE else View.GONE
                note.setText(if (ofPicture) R.string.stamp_picture_note else R.string.stamp_watermark_note)
            })
        }
        body.addView(textPart)
        body.addView(picturePart)
        picturePart.addView(a.sectionLabel(a.getString(R.string.stamp_picture_width)))
        picturePart.addView(width)
        textPart.addView(a.sectionLabel(a.getString(R.string.stamp_text)))
        textPart.addView(text)
        textPart.addView(a.sectionLabel(a.getString(R.string.stamp_size)))
        textPart.addView(size)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_opacity)))
        body.addView(opacity)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_angle)))
        body.addView(a.chipGroup(listOf(a.getString(R.string.stamp_angle_diagonal), a.getString(R.string.stamp_angle_flat)), 0) {
            diagonal = it == 0
        })
        textPart.addView(a.sectionLabel(a.getString(R.string.stamp_colour)))
        textPart.addView(a.chipGroup(colourNames.map(a::getString), colour) { colour = it })
        body.addView(a.sectionLabel(a.getString(R.string.stamp_pages)))
        body.addView(pages)
        body.addView(note)
        val title = a.resources.getQuantityString(R.plurals.stamp_watermark_title, pdfs.size, pdfs.size)
        show(a, title, body, R.string.stamp_watermark_go) {
            val words = text.text.toString().trim()
            val range = pages.text.toString().trim()
            if (ofPicture && picture != null) {
                val part = whole(a, width, 5, 100)
                val percent = whole(a, opacity, 5, 100)
                if (range.isNotEmpty() && PdfStamp.chosenPages(range, 0) == null) pages.error = a.getString(R.string.job_error_stamp_bad_pages)
                else if (part != null && percent != null) {
                    val (pixels, w, h) = picturePixels(picture) ?: run {
                        Toast.makeText(a, R.string.stamp_picture_unreadable, Toast.LENGTH_LONG).show()
                        return@show false
                    }
                    onApply(pdfs, Stamp.Picture(pixels, w, h, part / 100.0, percent / 100.0, if (diagonal) 45.0 else 0.0, range))
                    return@show true
                }
                return@show false
            }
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

// --- Redaction ------------------------------------------------------------------------

/** A page of a PDF on which boxes are dragged out; a tap on a box takes it away. */
@SuppressLint("ViewConstructor")
private class RedactPageView(context: Context) : View(context) {
    var page: Bitmap? = null
        set(value) { field = value; requestLayout(); invalidate() }
    /** The boxes of the page shown, as parts of it from the top left. */
    var boxes: MutableList<RectF> = ArrayList()
        set(value) { field = value; invalidate() }
    var changed: () -> Unit = {}
    private var from: Pair<Float, Float>? = null
    private var to: Pair<Float, Float>? = null
    private val fill = Paint().apply { color = Color.argb(184, 0, 0, 0) }
    private val edge = Paint().apply { style = Paint.Style.STROKE; strokeWidth = context.dp(2).toFloat(); color = context.color(R.color.accent) }
    private val paper = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val p = page
        val h = if (p == null) w else (w.toLong() * p.height / maxOf(p.width, 1)).toInt()
        setMeasuredDimension(w, minOf(h, context.dp(520)))
    }

    /** Where the page is drawn inside the view. */
    private fun frame(): RectF {
        val p = page ?: return RectF(0f, 0f, width.toFloat(), height.toFloat())
        val scale = minOf(width.toFloat() / p.width, height.toFloat() / p.height)
        val w = p.width * scale
        val h = p.height * scale
        val left = (width - w) / 2
        return RectF(left, 0f, left + w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val f = frame()
        canvas.drawColor(Color.TRANSPARENT)
        page?.let { canvas.drawBitmap(it, null, f, paper) } ?: canvas.drawRect(f, Paint().apply { color = Color.WHITE })
        fun shown(b: RectF) = RectF(f.left + b.left * f.width(), f.top + b.top * f.height(), f.left + b.right * f.width(), f.top + b.bottom * f.height())
        for (b in boxes) { val r = shown(b); canvas.drawRect(r, fill); canvas.drawRect(r, edge) }
        val a = from; val b = to
        if (a != null && b != null) canvas.drawRect(shown(part(a, b)), edge)
    }

    private fun at(e: MotionEvent): Pair<Float, Float> {
        val f = frame()
        return ((e.x - f.left) / f.width()).coerceIn(0f, 1f) to ((e.y - f.top) / f.height()).coerceIn(0f, 1f)
    }

    private fun part(a: Pair<Float, Float>, b: Pair<Float, Float>) =
        RectF(minOf(a.first, b.first), minOf(a.second, b.second), maxOf(a.first, b.first), maxOf(a.second, b.second))

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent.requestDisallowInterceptTouchEvent(true); from = at(e); to = from }
            MotionEvent.ACTION_MOVE -> { to = at(e); invalidate() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val a = from ?: return true
                val r = part(a, at(e))
                from = null; to = null
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    if (r.width() > 0.01f && r.height() > 0.01f) boxes.add(r)
                    else boxes.lastOrNull { it.contains(a.first, a.second) }?.let { boxes.remove(it) }
                    changed()
                }
                invalidate()
            }
        }
        return true
    }
}

/** Words to find and boxes on the pages of the first PDF; what is under them is taken out of each PDF. */
class RedactDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, redaction: Redaction) -> Unit,
) {
    fun start(files: List<File>) {
        val a = activity
        val pdfs = pdfsOf(a, files)
        if (pdfs.isEmpty()) return Toast.makeText(a, R.string.pdf_only_none, Toast.LENGTH_LONG).show()
        val descriptor = try { ParcelFileDescriptor.open(pdfs[0], ParcelFileDescriptor.MODE_READ_ONLY) } catch (e: Exception) { null }
        val renderer = descriptor?.let { try { synchronized(PdfRender.LOCK) { PdfRenderer(it) } } catch (e: Exception) { null } }
        if (renderer == null) { descriptor?.close(); return Toast.makeText(a, R.string.job_error_pdf_unreadable, Toast.LENGTH_LONG).show() }
        val count = renderer.pageCount
        val boxes = HashMap<Int, MutableList<RectF>>()
        var index = 0
        val body = stampBody(a)
        val words = stampField(a, "", false, a.getString(R.string.redact_words_hint)).apply {
            isSingleLine = false
            minLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        val view = RedactPageView(a)
        val label = TextView(a).apply { setTextColor(a.color(R.color.muted)); textSize = 13f; setPadding(a.dp(8), 0, a.dp(8), 0) }
        val every = Switch(a).apply {
            setText(R.string.redact_every_page)
            textSize = 15f
            setTextColor(a.color(R.color.text))
            setPadding(a.dp(4), a.dp(14), 0, a.dp(2))
        }
        fun total() = boxes.values.sumOf { it.size }
        fun turn(to: Int) {
            index = to.coerceIn(0, count - 1)
            label.text = a.getString(R.string.redact_page_of, index + 1, count, a.resources.getQuantityString(R.plurals.redact_box_count, total(), total()))
            val bitmap = synchronized(PdfRender.LOCK) {
                renderer.openPage(index).use { page ->
                    val scale = 1000f / maxOf(page.width, 1)
                    Bitmap.createBitmap(1000, maxOf(1, (page.height * scale).toInt()), Bitmap.Config.ARGB_8888).also {
                        it.eraseColor(Color.WHITE)
                        page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            }
            view.page = bitmap
            view.boxes = boxes.getOrPut(index) { ArrayList() }
        }
        view.changed = { turn(index) }
        val nav = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, a.dp(6), 0, a.dp(6))
            addView(Button(a).apply { text = "‹"; contentDescription = a.getString(R.string.redact_previous); setOnClickListener { turn(index - 1) } })
            addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(a).apply { text = "›"; contentDescription = a.getString(R.string.redact_next); setOnClickListener { turn(index + 1) } })
        }
        a.skippedNote(files.size - pdfs.size, R.plurals.pdf_only_skipped)?.let(body::addView)
        body.addView(a.sectionLabel(a.getString(R.string.redact_words)))
        body.addView(words)
        body.addView(a.sectionLabel(a.getString(R.string.redact_boxes)))
        body.addView(nav)
        body.addView(view)
        body.addView(every)
        body.addView(stampNote(a, R.string.redact_every_page_hint))
        body.addView(stampNote(a, if (pdfs.size > 1) R.string.redact_note_many else R.string.redact_note))
        turn(0)
        val title = a.resources.getQuantityString(R.plurals.redact_title, pdfs.size, pdfs.size)
        val dialog = AlertDialog.Builder(a)
            .setTitle(title)
            .setView(ScrollView(a).apply { addView(body) })
            .setPositiveButton(R.string.redact_go, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { synchronized(PdfRender.LOCK) { renderer.close() }; descriptor.close() }
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val list = words.text.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }
            val all = boxes.flatMap { (page, list) ->
                list.map { RedactBox(if (every.isChecked) 0 else page + 1, it.left.toDouble(), it.top.toDouble(), it.width().toDouble(), it.height().toDouble()) }
            }
            if (list.isEmpty() && all.isEmpty()) { words.error = a.getString(R.string.job_error_redact_empty); return@setOnClickListener }
            onApply(pdfs, Redaction(all, list))
            dialog.dismiss()
        }
    }
}

// --- Signature ------------------------------------------------------------------------

/** Where a drawn signature is kept: strokes split by ";", points by " ", as "x,y". The same as in the desktop app. */
object SavedSignature {
    private const val PREFS = "stamps"
    private const val KEY = "signature"

    fun text(strokes: List<List<Pair<Double, Double>>>) =
        strokes.joinToString(";") { s -> s.joinToString(" ") { "${Math.round(it.first)},${Math.round(it.second)}" } }

    fun strokes(text: String?): List<List<Pair<Double, Double>>> = (text ?: "").split(';').map { s ->
        s.trim().split(Regex("\\s+")).mapNotNull { p ->
            val xy = p.split(',').mapNotNull { it.toDoubleOrNull() }
            if (xy.size == 2) xy[0] to xy[1] else null
        }
    }.filter { it.isNotEmpty() }

    fun load(c: Context) = strokes(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))
    fun save(c: Context, strokes: List<List<Pair<Double, Double>>>?) {
        val edit = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (strokes == null) edit.remove(KEY) else edit.putString(KEY, text(strokes))
        edit.apply()
    }
}

/** A pad to draw on with a finger; its points are in a box 440 × 150 wide, as on the desktop. */
@SuppressLint("ViewConstructor")
private class SignaturePad(context: Context, start: List<List<Pair<Double, Double>>>) : View(context) {
    val strokes: MutableList<MutableList<Pair<Double, Double>>> = start.map { it.toMutableList() }.toMutableList()
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = Color.rgb(29, 29, 27)
    }

    init { background = context.rounded(Color.WHITE, 10, context.color(R.color.border)) }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        setMeasuredDimension(w, w * 150 / 440)
    }

    fun clear() { strokes.clear(); invalidate() }

    override fun onDraw(canvas: Canvas) {
        val k = width / 440f
        ink.strokeWidth = 3 * k
        for (s in strokes) {
            val pts = if (s.size == 1) listOf(s[0], s[0]) else s
            for (i in 1 until pts.size) canvas.drawLine(pts[i - 1].first.toFloat() * k, pts[i - 1].second.toFloat() * k, pts[i].first.toFloat() * k, pts[i].second.toFloat() * k, ink)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val k = 440.0 / maxOf(width, 1)
        val p = e.x * k to e.y * k
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { parent.requestDisallowInterceptTouchEvent(true); strokes.add(mutableListOf(p)) }
            MotionEvent.ACTION_MOVE -> strokes.lastOrNull()?.add(p)
        }
        invalidate()
        return true
    }
}

/** A drawn signature: pad, remember it, position, width, margin, ink and pages (the last by default). */
class SignDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, signature: Stamp.Signature) -> Unit,
) {
    fun start(files: List<File>) {
        val a = activity
        val pdfs = pdfsOf(a, files)
        if (pdfs.isEmpty()) return Toast.makeText(a, R.string.pdf_only_none, Toast.LENGTH_LONG).show()
        val positions = listOf(
            R.string.stamp_top_left, R.string.stamp_top_centre, R.string.stamp_top_right,
            R.string.stamp_bottom_left, R.string.stamp_bottom_centre, R.string.stamp_bottom_right,
        )
        val inks = listOf(0x000000, PdfStamp.COLOURS.getValue("blue"))
        var position = 5
        var ink = 0
        val body = stampBody(a)
        val pad = SignaturePad(a, SavedSignature.load(a))
        val width = stampField(a, "50", true)
        val margin = stampField(a, "15", true)
        val pages = stampField(a, "", false, a.getString(R.string.sign_pages_last))
        val remember = Switch(a).apply {
            setText(R.string.sign_remember)
            isChecked = true
            textSize = 15f
            setTextColor(a.color(R.color.text))
            setPadding(a.dp(4), a.dp(14), 0, a.dp(2))
        }
        a.skippedNote(files.size - pdfs.size, R.plurals.pdf_only_skipped)?.let(body::addView)
        body.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(a.sectionLabel(a.getString(R.string.sign_draw)), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(Button(a).apply { setText(R.string.sign_clear); setOnClickListener { pad.clear() } })
        })
        body.addView(pad)
        body.addView(remember)
        body.addView(stampNote(a, R.string.sign_remember_hint))
        body.addView(a.sectionLabel(a.getString(R.string.stamp_position)))
        body.addView(a.chipGroup(positions.map(a::getString), position) { position = it })
        body.addView(a.sectionLabel(a.getString(R.string.sign_width)))
        body.addView(width)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_margin)))
        body.addView(margin)
        body.addView(a.sectionLabel(a.getString(R.string.stamp_colour)))
        body.addView(a.chipGroup(listOf(a.getString(R.string.stamp_colour_black), a.getString(R.string.stamp_colour_blue)), ink) { ink = it })
        body.addView(a.sectionLabel(a.getString(R.string.stamp_pages)))
        body.addView(pages)
        body.addView(stampNote(a, R.string.sign_note))
        val title = a.resources.getQuantityString(R.plurals.sign_title, pdfs.size, pdfs.size)
        show(a, title, body, R.string.sign_go) {
            val strokes = pad.strokes.map { it.toList() }
            val range = pages.text.toString().trim()
            val mm = whole(a, width, 10, 200)
            val edge = whole(a, margin, 0, 100)
            when {
                PdfStamp.signatureBounds(strokes) == null -> Toast.makeText(a, R.string.job_error_sign_empty, Toast.LENGTH_LONG).show()
                range.isNotEmpty() && PdfStamp.chosenPages(range, 0) == null -> pages.error = a.getString(R.string.job_error_stamp_bad_pages)
                mm != null && edge != null -> {
                    SavedSignature.save(a, if (remember.isChecked) strokes else null)
                    onApply(pdfs, Stamp.Signature(
                        strokes = strokes,
                        vertical = if (position < 3) StampVertical.TOP else StampVertical.BOTTOM,
                        horizontal = StampHorizontal.values()[position % 3],
                        width = mm * POINTS_PER_MM,
                        margin = edge * POINTS_PER_MM,
                        color = inks[ink],
                        pages = range,
                    ))
                    return@show true
                }
            }
            false
        }
    }
}

