package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.FileOps
import id.filekit.app.core.FolderFiles
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.pdf.ImagesToPdfTask
import id.filekit.app.core.pdf.PageOrientation
import id.filekit.app.core.pdf.Paper
import id.filekit.app.core.pdf.Sheet
import id.filekit.app.core.pdf.SheetLayout
import id.filekit.app.core.pdf.SheetPage
import id.filekit.app.core.pdf.SheetQuality
import id.filekit.app.core.pdf.Size
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** An image of the dialog. [size] is known once its file has been read. */
private class SheetImage(val file: File, val formatId: String) {
    var turns = 0
    var size = Size(1.0, 1.0)
}

/** Images to PDF: how many images go on a sheet, the paper, and a preview of the pages. */
class SheetsDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, sheet: Sheet, turns: List<Int>, name: String) -> Unit,
) {
    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val images = files.filter { it.isFile }.mapNotNull { file ->
            registry.formatOf(file)?.takeIf { it.kind == "image" }?.let { SheetImage(file, it.id) }
        }
        val skipped = files.size - images.size
        if (images.isEmpty()) return toast(activity.getString(R.string.pdf_images_none))
        Form(images.toMutableList(), skipped).show()
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private inner class Form(private val images: MutableList<SheetImage>, private val skipped: Int) {
        private val ctx = activity
        private val thumbnails = Thumbnails(ctx)
        private var sheet = Sheet()
        private var ownMargin = false
        private var ready = false
        private var valid = false
        private lateinit var dialog: AlertDialog

        private val pages = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        private val about = muted("")
        private val custom = number(sheet.perSheet)
        private val layoutChips = LinearLayout(ctx)
        private val margin = number(MARGIN_ONE)
        private val gap = number(GAP)
        private val name = EditText(ctx).apply {
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setText(ImagesToPdfTask.defaultName(images.first().file, images.size))
            setTextColor(ctx.color(R.color.text))
        }
        private val fillNote = muted(ctx.getString(R.string.sheet_fill_note)).apply { visibility = View.GONE }
        /** Settings that mean nothing for pages as large as their image. */
        private val severalOnly = mutableListOf<View>()

        fun show() {
            val body = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), ctx.dp(8))
            }
            ctx.skippedNote(skipped, R.plurals.pdf_images_skipped)?.let(body::addView)
            body.addView(HorizontalScrollView(ctx).apply {
                background = ctx.rounded(ctx.color(R.color.bg), 12, ctx.color(R.color.border))
                setPadding(ctx.dp(4), ctx.dp(8), ctx.dp(4), ctx.dp(8))
                addView(pages)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, ctx.dp(PREVIEW + 16)))
            body.addView(about)
            body.addView(chip(ctx.getString(R.string.sheet_arrange)) { arrange() })

            section(body, R.string.sheet_per_sheet, severalOnly) { box ->
                custom.visibility = View.GONE
                val labels = PER_SHEET.map { it.toString() } + ctx.getString(R.string.sheet_other)
                box.addView(ctx.chipGroup(labels, 0) { i ->
                    custom.visibility = if (i == PER_SHEET.size) View.VISIBLE else View.GONE
                    if (i < PER_SHEET.size) custom.setText(PER_SHEET[i].toString())
                })
                box.addView(custom)
            }
            section(body, R.string.pdf_page_size) { box ->
                val names = listOf(
                    R.string.pdf_size_a4, R.string.pdf_size_f4, R.string.pdf_size_letter, R.string.pdf_size_legal,
                    R.string.pdf_size_a3, R.string.pdf_size_a5, R.string.pdf_size_fit,
                )
                box.addView(choice(names) { change { copy(paper = Paper.values()[it]) } })
            }

            val more = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
            section(more, R.string.sheet_layout, severalOnly) { it.addView(layoutChips) }
            section(more, R.string.sheet_orientation, severalOnly) { box ->
                val names = listOf(R.string.sheet_auto, R.string.sheet_portrait, R.string.sheet_landscape)
                box.addView(choice(names) { change { copy(orientation = PageOrientation.values()[it]) } })
            }
            section(more, R.string.sheet_fit) { box ->
                box.addView(choice(listOf(R.string.sheet_fit_whole, R.string.sheet_fit_fill)) {
                    fillNote.visibility = if (it == 1) View.VISIBLE else View.GONE
                    change { copy(fill = it == 1) }
                })
                box.addView(fillNote)
            }
            section(more, R.string.sheet_margin) { it.addView(margin) }
            section(more, R.string.sheet_gap, severalOnly) { it.addView(gap) }
            section(more, R.string.sheet_quality) { box ->
                val names = listOf(
                    R.string.sheet_quality_original, R.string.sheet_quality_high, R.string.sheet_quality_medium, R.string.sheet_quality_low,
                )
                box.addView(choice(names) { change { copy(quality = SheetQuality.values()[it]) } })
            }
            section(more, R.string.sheet_name) { it.addView(name) }
            body.addView(chip(ctx.getString(R.string.sheet_more)) {
                more.visibility = if (more.visibility == View.GONE) View.VISIBLE else View.GONE
            })
            body.addView(more)

            custom.onChange { perSheetChanged() }
            margin.onChange { ownMargin = margin.hasFocus() || ownMargin; refresh() }
            gap.onChange { refresh() }
            perSheetChanged()

            dialog = AlertDialog.Builder(ctx)
                .setTitle(ctx.resources.getQuantityString(R.plurals.pdf_images_title, images.size, images.size))
                .setView(ScrollView(ctx).apply { addView(body) })
                .setPositiveButton(R.string.pdf_create, null)
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            dialog.setOnDismissListener { thumbnails.stop() }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { apply() }
            val all = images.toList()
            thumbnails.run({
                all.map { image -> runCatching { ImageCodec.size(image.file, image.formatId) }.getOrNull() }
            }) { sizes ->
                // One that cannot be read keeps its square place; the job names it.
                all.forEachIndexed { i, image -> sizes[i]?.let { (w, h) -> image.size = Size(w.toDouble(), h.toDouble()) } }
                ready = true
                refresh()
            }
            refresh()
        }

        private fun apply() {
            if (!ready || !valid) return
            val text = name.text.toString().trim()
            if (text.isNotEmpty() && !FileOps.isValidName("$text.pdf")) {
                name.error = ctx.getString(R.string.sheet_bad_name)
                return
            }
            dialog.dismiss()
            onApply(images.map { it.file }, sheet, images.map { it.turns }, text)
        }

        private fun change(edit: Sheet.() -> Sheet) {
            sheet = sheet.edit()
            severalOnly.forEach { it.visibility = if (sheet.paper == Paper.FIT) View.GONE else View.VISIBLE }
            refresh()
        }

        private fun perSheetChanged() {
            val n = custom.value(1, SheetLayout.MAX_PER_SHEET) ?: return refresh()
            if (!ownMargin) margin.setText((if (n > 1) MARGIN_MORE else MARGIN_ONE).toString())
            val counts = (1..minOf(n, SheetLayout.MAX_COLUMNS)).toList()
            val labels = listOf(ctx.getString(R.string.sheet_auto)) + counts.map { "$it × ${(n + it - 1) / it}" }
            layoutChips.removeAllViews()
            layoutChips.addView(ctx.chipGroup(labels, 0) { change { copy(columns = it) } })
            change { copy(perSheet = n, columns = 0) }
        }

        private fun refresh() {
            val n = custom.value(1, SheetLayout.MAX_PER_SHEET)
            val m = margin.value(0, SheetLayout.MAX_MARGIN)
            val g = gap.value(0, SheetLayout.MAX_GAP)
            valid = false
            var plan = emptyList<SheetPage>()
            about.text = when {
                !ready -> ctx.getString(R.string.sheet_reading)
                n == null && sheet.paper != Paper.FIT || m == null || g == null -> ctx.getString(R.string.sheet_bad_number)
                else -> try {
                    sheet = sheet.copy(margin = m.toDouble(), gap = g.toDouble())
                    plan = SheetLayout.plan(images.map { it.size.turned(it.turns) }, sheet)
                    valid = true
                    describe(plan)
                } catch (e: SheetLayout.MarginsTooLarge) {
                    ctx.getString(R.string.job_error_margins_too_large)
                }
            }
            pages.removeAllViews()
            val side = when { sheet.perSheet <= 2 -> 384; sheet.perSheet <= 12 -> 192; else -> 128 }
            for (page in plan.take(SHOWN)) {
                pages.addView(PageView(ctx, page, images, sheet.fill, thumbnails, side), LinearLayout.LayoutParams(
                    (ctx.dp(PREVIEW).toLong() * page.width / page.height).toInt().coerceIn(ctx.dp(8), ctx.dp(PREVIEW * 3)), ctx.dp(PREVIEW),
                ).apply { marginStart = ctx.dp(6); marginEnd = ctx.dp(6) })
            }
        }

        private fun describe(plan: List<SheetPage>): String {
            val first = plan.first()
            return listOfNotNull(
                ctx.resources.getQuantityString(R.plurals.sheet_images, images.size, images.size),
                ctx.resources.getQuantityString(R.plurals.sheet_pages, plan.size, plan.size),
                "${first.columns} × ${first.rows}".takeIf { first.columns * first.rows > 1 },
                ctx.getString(R.string.sheet_first, SHOWN).takeIf { plan.size > SHOWN },
            ).joinToString(" · ")
        }

        // --- Order --------------------------------------------------------------------

        /** Order, turns and removing, in a list that only holds the rows on the screen. */
        private fun arrange() {
            val nameOf = FolderFiles.names(images.map { it.file })
            val adapter = object : BaseAdapter() {
                override fun getCount() = images.size
                override fun getItem(position: Int) = images[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, old: View?, parent: ViewGroup?): View {
                    val row = old as? Row ?: Row()
                    row.show(position)
                    return row
                }

                private fun move(from: Int, to: Int) {
                    if (to !in images.indices) return
                    images.add(to, images.removeAt(from))
                    notifyDataSetChanged()
                }

                inner class Row : LinearLayout(ctx) {
                    private var at = 0
                    private val picture = ThumbnailView(ctx, thumbnails)
                    private val label = TextView(ctx).apply {
                        textSize = 14f
                        maxLines = 2
                        setTextColor(ctx.color(R.color.text))
                        setPadding(ctx.dp(8), 0, 0, 0)
                    }

                    init {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(ctx.dp(16), ctx.dp(4), ctx.dp(8), ctx.dp(4))
                        addView(picture, LayoutParams(ctx.dp(48), ctx.dp(48)))
                        addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                        action("↻", R.string.pdf_rotate) { images[at].let { it.turns = (it.turns + 1) % 4 }; notifyDataSetChanged() }
                        action("↑", R.string.pdf_move_up) { move(at, at - 1) }
                        action("↓", R.string.pdf_move_down) { move(at, at + 1) }
                        action("✕", R.string.sheet_remove) {
                            if (images.size == 1) toast(ctx.getString(R.string.sheet_keep_one))
                            else { images.removeAt(at); notifyDataSetChanged() }
                        }
                    }

                    fun show(position: Int) {
                        at = position
                        label.text = nameOf(images[position].file)
                        picture.show(images[position])
                    }

                    private fun action(sign: String, description: Int, run: () -> Unit) = addView(TextView(ctx).apply {
                        text = sign
                        contentDescription = ctx.getString(description)
                        textSize = 20f
                        gravity = Gravity.CENTER
                        minWidth = ctx.dp(40)
                        minHeight = ctx.dp(44)
                        setTextColor(ctx.color(R.color.accent_text))
                        setOnClickListener { run() }
                    })
                }
            }
            val list = ListView(ctx).apply { this.adapter = adapter; divider = null }
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(LinearLayout(ctx).apply {
                    setPadding(ctx.dp(16), 0, ctx.dp(16), 0)
                    addView(chip(ctx.getString(R.string.sheet_sort)) {
                        images.sortWith { a, b -> FileOps.compareNames(nameOf(a.file), nameOf(b.file)) }
                        adapter.notifyDataSetChanged()
                    })
                    addView(chip(ctx.getString(R.string.sheet_reverse)) { images.reverse(); adapter.notifyDataSetChanged() })
                })
                addView(list)
            }
            AlertDialog.Builder(ctx)
                .setTitle(R.string.sheet_arrange)
                .setView(box)
                .setPositiveButton(android.R.string.ok, null)
                .setOnDismissListener { refresh() }
                .show()
        }

        // --- Small parts ----------------------------------------------------------------

        private fun section(body: LinearLayout, title: Int, group: MutableList<View>? = null, fill: (LinearLayout) -> Unit) {
            val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
            box.addView(ctx.sectionLabel(ctx.getString(title)))
            fill(box)
            group?.add(box)
            body.addView(box)
        }

        private fun choice(names: List<Int>, onSelect: (Int) -> Unit) = ctx.chipGroup(names.map(ctx::getString), 0, onSelect)

        private fun chip(label: String, onClick: () -> Unit) = TextView(ctx).apply {
            text = label
            textSize = 14f
            setTextColor(ctx.color(R.color.accent_text))
            background = ctx.rounded(ctx.color(R.color.panel), 999, ctx.color(R.color.border))
            setPadding(ctx.dp(14), ctx.dp(8), ctx.dp(14), ctx.dp(8))
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = ctx.dp(8); marginEnd = ctx.dp(8) }
        }

        private fun muted(text: String) = TextView(ctx).apply {
            this.text = text
            textSize = 13f
            setTextColor(ctx.color(R.color.muted))
            setPadding(ctx.dp(4), ctx.dp(6), 0, ctx.dp(2))
        }

        private fun number(value: Int) = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            setText(value.toString())
            setTextColor(ctx.color(R.color.text))
        }

        private fun EditText.value(from: Int, to: Int) = text.toString().toIntOrNull()?.takeIf { it in from..to }

        private fun EditText.onChange(run: () -> Unit) = addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = run()
        })
    }

    private companion object {
        val PER_SHEET = listOf(1, 2, 4, 6, 9, 12)
        /** Pages of the preview, and its height in dp. */
        const val SHOWN = 12
        const val PREVIEW = 180
        /** Millimetres: none around a full page, some around a sheet of images. */
        const val MARGIN_ONE = 0
        const val MARGIN_MORE = 10
        const val GAP = 5
    }
}

/** Small pictures, read one after the other in the background. */
private class Thumbnails(private val activity: Activity) {
    private val worker = Executors.newSingleThreadExecutor()
    private val pictures = object : LruCache<String, Bitmap>(32 shl 20) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val waiting = HashMap<String, MutableSet<View>>()
    private val broken = HashSet<String>()

    /** The picture of [image], or null after which [view] is drawn again once it has been read. */
    fun get(image: SheetImage, side: Int, view: View): Bitmap? {
        val key = "$side ${image.file.path}"
        pictures.get(key)?.let { return it }
        if (key in broken) return null
        waiting[key]?.let { it += view; return null }
        waiting[key] = mutableSetOf(view)
        run({ runCatching { ImageCodec.decode(image.file, image.formatId, side) }.getOrNull() }) { bitmap ->
            if (bitmap == null) broken += key else pictures.put(key, bitmap)
            waiting.remove(key)?.forEach { it.invalidate() }
        }
        return null
    }

    fun <T> run(work: () -> T, done: (T) -> Unit) {
        try {
            worker.execute {
                val result = work()
                activity.runOnUiThread { if (!worker.isShutdown) done(result) }
            }
        } catch (e: RejectedExecutionException) {
            // The dialog is closed.
        }
    }

    fun stop() {
        worker.shutdownNow()
        pictures.evictAll()
    }
}

private val picturePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

/** Draws [bitmap] with quarter [turns] in the middle of [cell]. */
private fun Canvas.picture(bitmap: Bitmap, turns: Int, cell: RectF, fill: Boolean) {
    val size = Size(bitmap.width.toDouble(), bitmap.height.toDouble()).turned(turns)
    val a = cell.width() / size.width
    val b = cell.height() / size.height
    val scale = (if (fill) maxOf(a, b) else minOf(a, b)).toFloat()
    save()
    clipRect(cell)
    translate(cell.centerX(), cell.centerY())
    rotate(turns * 90f)
    scale(scale, scale)
    drawBitmap(bitmap, -bitmap.width / 2f, -bitmap.height / 2f, picturePaint)
    restore()
}

/** One page of the preview. */
private class PageView(
    context: Context,
    private val page: SheetPage,
    images: List<SheetImage>,
    private val fill: Boolean,
    private val thumbnails: Thumbnails,
    private val side: Int,
) : View(context) {
    private val images = page.cells.map { images[it.image] } // the list may change before the next preview
    private val turns = this.images.map { it.turns }
    private val empty = Paint().apply { color = Color.argb(40, 128, 128, 128) }
    private val cell = RectF()

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.WHITE)
        val scale = width.toFloat() / page.width
        val down = height.toFloat() / page.height
        page.cells.forEachIndexed { i, c ->
            cell.set(c.x.toFloat() * scale, c.y.toFloat() * down, (c.x + c.width).toFloat() * scale, (c.y + c.height).toFloat() * down)
            val bitmap = thumbnails.get(images[i], side, this)
            if (bitmap == null) canvas.drawRect(cell, empty) else canvas.picture(bitmap, turns[i], cell, fill)
        }
    }
}

/** The picture in a row of the list. */
private class ThumbnailView(context: Context, private val thumbnails: Thumbnails) : View(context) {
    private var image: SheetImage? = null

    fun show(image: SheetImage) {
        this.image = image
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val image = image ?: return
        val bitmap = thumbnails.get(image, 128, this) ?: return
        canvas.picture(bitmap, image.turns, RectF(0f, 0f, width.toFloat(), height.toFloat()), false)
    }
}
