package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.FileOps
import id.filekit.app.core.FolderFiles
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.media.FrameFormat
import id.filekit.app.core.media.FramePick
import id.filekit.app.core.media.FramePlan
import id.filekit.app.core.media.MediaOps
import java.io.File
import java.util.Locale

// Export frames and Slideshow (#41), with the same options as desktop/src/frames.js.

private fun Activity.frameBody() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(dp(20), dp(4), dp(20), dp(8))
}

private fun Activity.frameMuted(text: String, top: Int = 8) = TextView(this).apply {
    this.text = text
    textSize = 13f
    setTextColor(color(R.color.muted))
    setPadding(dp(4), dp(top), 0, dp(4))
}

private fun Activity.frameInput(hint: String, decimal: Boolean, value: String = "") = EditText(this).apply {
    inputType = InputType.TYPE_CLASS_NUMBER or (if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
    isSingleLine = true
    this.hint = hint
    setText(value)
    setTextColor(color(R.color.text))
    setHintTextColor(color(R.color.muted))
}

/** "1:05" for a length in microseconds. */
private fun frameTime(us: Long): String {
    val seconds = (us + 500_000L) / 1_000_000L
    return "%d:%02d".format(Locale.US, seconds / 60, seconds % 60)
}

private fun String.seconds(): Double? = trim().replace(',', '.').toDoubleOrNull()

/** Cards with a title and a hint, one of them chosen, like the quality cards of the media tools. */
private fun Activity.optionCards(items: List<Pair<String, String?>>, selected: Int, onSelect: (Int) -> Unit): LinearLayout {
    val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val cards = items.mapIndexed { i, (title, hint) ->
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addView(TextView(this@optionCards).apply {
                text = title
                textSize = 15f
                setTextColor(color(R.color.text))
                setTypeface(typeface, Typeface.BOLD)
            })
            if (hint != null) addView(frameMuted(hint, top = 0))
        }.also { box.addView(it, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) }) }
    }
    fun select(index: Int) {
        cards.forEachIndexed { i, card -> card.isSelected = i == index; styleSelectable(card, 12) }
        onSelect(index)
    }
    cards.forEachIndexed { i, card -> card.setOnClickListener { select(i) } }
    select(selected)
    return box
}

/** Export frames: every few seconds, a number spread evenly, or every frame of a part; PNG or JPG. */
class FramesDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, pick: FramePick, everyUs: Long, count: Int, startUs: Long, endUs: Long, format: FrameFormat) -> Unit,
) {
    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val videos = files.filter { it.isFile && registry.formatOf(it)?.kind == "video" }
        if (videos.isEmpty()) return Toast.makeText(activity, R.string.frames_none, Toast.LENGTH_LONG).show()
        val ctx = activity
        val body = ctx.frameBody()
        ctx.skippedNote(files.size - videos.size, R.plurals.media_skipped)?.let(body::addView)
        val durationUs = videos.singleOrNull()?.let { MediaOps.durationUs(it) } ?: 0L
        if (durationUs > 0) body.addView(ctx.frameMuted(ctx.getString(R.string.video_length, frameTime(durationUs))))

        val every = ctx.frameInput(ctx.getString(R.string.frames_every_input), decimal = true, value = "1")
        val count = ctx.frameInput(ctx.getString(R.string.frames_count_input), decimal = false, value = "10")
        val start = ctx.frameInput(ctx.getString(R.string.video_trim_start), decimal = true)
        val end = ctx.frameInput(ctx.getString(R.string.video_trim_end), decimal = true)
        val range = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; addView(start); addView(end) }
        var pick = FramePick.EVERY
        body.addView(ctx.sectionLabel(ctx.getString(R.string.frames_which)))
        body.addView(ctx.optionCards(listOf(
            ctx.getString(R.string.frames_every) to ctx.getString(R.string.frames_every_hint),
            ctx.getString(R.string.frames_count) to ctx.getString(R.string.frames_count_hint),
            ctx.getString(R.string.frames_range) to ctx.getString(R.string.frames_range_hint),
        ), 0) { i ->
            pick = FramePick.values()[i]
            every.visibility = if (pick == FramePick.EVERY) View.VISIBLE else View.GONE
            count.visibility = if (pick == FramePick.COUNT) View.VISIBLE else View.GONE
            range.visibility = if (pick == FramePick.RANGE) View.VISIBLE else View.GONE
        })
        body.addView(every)
        body.addView(count)
        body.addView(range)

        var format = FrameFormat.PNG
        body.addView(ctx.sectionLabel(ctx.getString(R.string.frames_format)))
        body.addView(ctx.chipGroup(listOf("PNG", "JPG"), 0) { i -> format = FrameFormat.values()[i] })
        body.addView(ctx.frameMuted(ctx.getString(R.string.frames_note)))

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.frames_title, videos.size, videos.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.frames_go, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            var everyUs = 0L
            var number = 0
            var startUs = 0L
            var endUs = 0L
            when (pick) {
                FramePick.EVERY -> {
                    val s = every.text.toString().seconds()
                    if (s == null || s < 0.04) { every.error = ctx.getString(R.string.frames_error_every); return@setOnClickListener }
                    if (durationUs > 0 && durationUs / (s * 1_000_000) > FramePlan.MAX_FRAMES) {
                        every.error = ctx.getString(R.string.job_error_frames_too_many); return@setOnClickListener
                    }
                    everyUs = (s * 1_000_000).toLong()
                }
                FramePick.COUNT -> {
                    number = count.text.toString().trim().toIntOrNull() ?: 0
                    if (number !in 1..FramePlan.MAX_FRAMES) { count.error = ctx.getString(R.string.frames_error_count); return@setOnClickListener }
                }
                FramePick.RANGE -> {
                    val from = if (start.text.isBlank()) 0.0 else start.text.toString().seconds()
                    val to = if (end.text.isBlank()) 0.0 else end.text.toString().seconds()
                    if (from == null || to == null || from < 0 || to < 0 || to > 0 && to <= from) {
                        end.error = ctx.getString(R.string.video_trim_error); return@setOnClickListener
                    }
                    if (durationUs > 0 && from * 1_000_000 >= durationUs) {
                        start.error = ctx.getString(R.string.video_trim_range, frameTime(durationUs)); return@setOnClickListener
                    }
                    startUs = (from * 1_000_000).toLong()
                    endUs = (to * 1_000_000).toLong()
                }
            }
            dialog.dismiss()
            onApply(videos, pick, everyUs, number, startUs, endUs, format)
        }
    }
}

/** Slideshow: the pictures in an order, seconds each, a size and fit, MP4 or WebM, and a song from the selection. */
class SlideshowDialog(
    private val activity: Activity,
    private val onApply: (pictures: List<File>, audio: File?, seconds: Double, width: Int, height: Int, cover: Boolean, webm: Boolean) -> Unit,
) {
    private val sizes = listOf(
        Triple(1920, 1080, R.string.slideshow_landscape),
        Triple(1280, 720, R.string.slideshow_hd),
        Triple(1080, 1920, R.string.slideshow_portrait),
        Triple(1080, 1080, R.string.slideshow_square),
    )

    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val kinds = files.associateWith { if (it.isFile) registry.formatOf(it)?.kind else null }
        if (!MediaOps.CAN_MAKE_VIDEO) return Toast.makeText(activity, R.string.video_needs_android, Toast.LENGTH_LONG).show()
        val pictures = files.filter { kinds[it] == "image" }.toMutableList()
        val sounds = files.filter { kinds[it] == "audio" || kinds[it] == "video" }
        if (pictures.isEmpty()) return Toast.makeText(activity, R.string.slideshow_none, Toast.LENGTH_LONG).show()
        val ctx = activity
        val body = ctx.frameBody()
        ctx.skippedNote(files.size - pictures.size - sounds.size, R.plurals.media_skipped)?.let(body::addView)

        // --- Order ---
        val nameOf = FolderFiles.names(pictures)
        val rows = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val total = ctx.frameMuted("")
        val seconds = ctx.frameInput(ctx.getString(R.string.slideshow_seconds), decimal = true, value = "3")
        fun length() {
            val each = seconds.text.toString().seconds() ?: 0.0
            total.text = if (each > 0) ctx.getString(R.string.video_length, frameTime((each * pictures.size * 1_000_000).toLong())) else ""
        }
        fun show() {
            rows.removeAllViews()
            pictures.forEachIndexed { at, file ->
                rows.addView(LinearLayout(ctx).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(TextView(ctx).apply {
                        text = "${at + 1}. ${nameOf(file)}"
                        textSize = 14f
                        maxLines = 2
                        setTextColor(ctx.color(R.color.text))
                    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    fun action(sign: String, description: Int, run: () -> Unit) = addView(TextView(ctx).apply {
                        text = sign
                        contentDescription = ctx.getString(description)
                        textSize = 20f
                        gravity = Gravity.CENTER
                        minWidth = ctx.dp(40)
                        minHeight = ctx.dp(44)
                        setTextColor(ctx.color(R.color.accent_text))
                        setOnClickListener { run(); show() }
                    })
                    action("↑", R.string.pdf_move_up) { if (at > 0) pictures.add(at - 1, pictures.removeAt(at)) }
                    action("↓", R.string.pdf_move_down) { if (at < pictures.size - 1) pictures.add(at + 1, pictures.removeAt(at)) }
                    action("✕", R.string.sheet_remove) {
                        if (pictures.size == 1) Toast.makeText(ctx, R.string.sheet_keep_one, Toast.LENGTH_SHORT).show()
                        else pictures.removeAt(at)
                    }
                })
            }
            length()
        }
        body.addView(ctx.sectionLabel(ctx.getString(R.string.slideshow_order)))
        if (pictures.size > 1) {
            val chips = listOf(R.string.sheet_sort, R.string.slideshow_by_date, R.string.sheet_reverse).map(ctx::getString)
            body.addView(ctx.toggleChips(chips) { i, _ ->
                when (i) {
                    0 -> pictures.sortWith { a, b -> FileOps.compareNames(nameOf(a), nameOf(b)) }
                    1 -> pictures.sortBy { it.lastModified() }
                    else -> pictures.reverse()
                }
                show()
            })
        }
        body.addView(rows)

        // --- Settings ---
        body.addView(seconds)
        seconds.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = length()
        })
        body.addView(total)
        var size = sizes[0]
        body.addView(ctx.sectionLabel(ctx.getString(R.string.slideshow_size)))
        body.addView(ctx.optionCards(sizes.map { ctx.getString(it.third) to null }, 0) { size = sizes[it] })
        var cover = false
        body.addView(ctx.sectionLabel(ctx.getString(R.string.slideshow_fit)))
        body.addView(ctx.optionCards(listOf(
            ctx.getString(R.string.slideshow_contain) to ctx.getString(R.string.slideshow_contain_hint),
            ctx.getString(R.string.slideshow_cover) to ctx.getString(R.string.slideshow_cover_hint),
        ), 0) { cover = it == 1 })
        var webm = false
        body.addView(ctx.sectionLabel(ctx.getString(R.string.slideshow_format)))
        body.addView(ctx.chipGroup(listOf(ctx.getString(R.string.slideshow_mp4), ctx.getString(R.string.slideshow_webm)), 0) { webm = it == 1 })
        // A song selected with the pictures is meant for them.
        var audio = sounds.firstOrNull()
        body.addView(ctx.sectionLabel(ctx.getString(R.string.slideshow_audio)))
        if (sounds.isEmpty()) body.addView(ctx.frameMuted(ctx.getString(R.string.slideshow_audio_hint)))
        else body.addView(ctx.optionCards(sounds.map { it.name to null } + (ctx.getString(R.string.slideshow_silent) to null), 0) {
            audio = sounds.getOrNull(it)
        })
        show()

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.slideshow_title, pictures.size, pictures.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.slideshow_go, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val each = seconds.text.toString().seconds()
            if (each == null || each < 0.5 || each > 60) {
                seconds.error = ctx.getString(R.string.slideshow_error_seconds)
                return@setOnClickListener
            }
            dialog.dismiss()
            onApply(pictures.toList(), audio, each, size.first, size.second, cover, webm)
        }
    }
}
