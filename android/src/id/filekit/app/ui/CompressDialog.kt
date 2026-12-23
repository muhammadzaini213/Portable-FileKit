package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.core.formatSize
import id.filekit.app.R
import id.filekit.app.core.compress.CompressAllTask
import id.filekit.app.core.compress.CompressAllTask.Companion.Part
import id.filekit.app.core.compress.CompressOptions
import id.filekit.app.core.compress.Estimate
import id.filekit.app.core.compress.ImageCompression
import id.filekit.app.core.compress.ImageSettings
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.media.MediaOps
import java.io.File
import java.util.concurrent.Executors

/**
 * The compress sheet (spec/COMPRESSION.md). Images get High / Medium / Low with an estimated
 * size each, Target size and Custom; PDFs have their own sheet; everything else, also mixed,
 * shares one level. All have the Remove metadata / Keep original switches.
 */
class CompressDialog(
    private val activity: Activity,
    private val onCompress: (files: List<File>, options: CompressOptions) -> Unit,
) {

    private enum class Mode { HIGH, MEDIUM, LOW, TARGET, CUSTOM }

    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val kinds = files.filter { it.isFile }.mapNotNull { f -> CompressAllTask.partOf(registry, f)?.let { f to it } }.toMap()
        val usable = kinds.keys.toList()
        val skipped = files.size - usable.size
        when (kinds.values.distinct().singleOrNull()) {
            Part.IMAGE -> show(usable.map { it to registry.formatOf(it)!!.id }, skipped)
            Part.PDF -> PdfCompressDialog(activity, onCompress).start(usable, skipped)
            Part.VIDEO -> if (MediaOps.CAN_MAKE_VIDEO) showMixed(kinds, skipped) else toast(activity.getString(R.string.video_needs_android))
            else -> if (usable.isEmpty()) toast(activity.getString(R.string.compress_none)) else showMixed(kinds, skipped)
        }
    }

    /** One level for everything, for a selection of more than images or PDFs. */
    private fun showMixed(kinds: Map<File, Part>, skipped: Int) {
        val ctx = activity
        val files = kinds.keys.toList()
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(4), ctx.dp(20), ctx.dp(8))
        }
        ctx.skippedNote(skipped, R.plurals.compress_skipped)?.let(body::addView)
        body.addView(muted(listOf(
            Part.IMAGE to R.plurals.folders_images,
            Part.PDF to R.plurals.folders_pdfs,
            Part.AUDIO to R.plurals.folders_audio,
            Part.VIDEO to R.plurals.folders_videos,
        ).mapNotNull { (part, name) ->
            val n = kinds.values.count { it == part }
            if (n == 0) null else ctx.resources.getQuantityString(name, n, n)
        }.joinToString(" · ")))
        body.addView(muted(ctx.getString(R.string.compress_original, size(files.sumOf { it.length() })), top = 0))

        var level = Level.MEDIUM
        body.addView(ctx.sectionLabel(ctx.getString(R.string.compress_level)))
        body.addView(qualityCards(ctx, listOf(R.string.compress_high_hint, R.string.compress_medium_hint, R.string.compress_low_hint)) { level = it }.first)
        if (kinds.values.any { it == Part.AUDIO || it == Part.VIDEO }) body.addView(muted(ctx.getString(R.string.compress_media_note), top = 0))
        if (Part.VIDEO in kinds.values && !MediaOps.CAN_MAKE_VIDEO) body.addView(muted(ctx.getString(R.string.video_needs_android), top = 0))

        val strip = switch(ctx.getString(R.string.image_strip), true)
        val documents = kinds.values.any { it == Part.IMAGE || it == Part.PDF }
        if (documents) {
            body.addView(strip)
            body.addView(muted(ctx.getString(R.string.compress_strip_hint), top = 0))
        }
        val keep = switch(ctx.getString(R.string.compress_keep), true)
        body.addView(keep)
        val keepHint = muted(ctx.getString(R.string.compress_keep_on))
        body.addView(keepHint)
        keep.setOnCheckedChangeListener { _, on -> keepHint.setText(if (on) R.string.compress_keep_on else R.string.compress_keep_off) }

        AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.compress_title, files.size, files.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.compress) { _, _ ->
                onCompress(files, CompressOptions(level = level, stripMetadata = strip.isChecked, keepOriginal = keep.isChecked))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun show(files: List<Pair<File, String>>, skipped: Int) {
        val ctx = activity
        val formats = files.map { it.second }.toSet()
        val original = files.sumOf { it.first.length() }
        var mode = Mode.MEDIUM
        var unitMb = true

        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(4), ctx.dp(20), ctx.dp(8))
        }
        ctx.skippedNote(skipped, R.plurals.compress_skipped)?.let(body::addView)
        body.addView(muted(ctx.getString(R.string.compress_original, size(original))))

        // Mode cards
        val cards = mutableMapOf<Mode, LinearLayout>()
        val estimates = mutableMapOf<Level, TextView>()
        val targetPanel = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val customPanel = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        fun select(m: Mode) {
            mode = m
            cards.forEach { (k, v) -> v.isSelected = k == m; ctx.styleSelectable(v, 12) }
            targetPanel.visibility = if (m == Mode.TARGET) View.VISIBLE else View.GONE
            customPanel.visibility = if (m == Mode.CUSTOM) View.VISIBLE else View.GONE
        }
        val rows = listOf(
            Triple(Mode.HIGH, R.string.compress_high, R.string.compress_high_hint),
            Triple(Mode.MEDIUM, R.string.compress_medium, R.string.compress_medium_hint),
            Triple(Mode.LOW, R.string.compress_low, R.string.compress_low_hint),
            Triple(Mode.TARGET, R.string.compress_target, R.string.compress_target_hint),
            Triple(Mode.CUSTOM, R.string.compress_custom, R.string.compress_custom_hint),
        )
        body.addView(ctx.sectionLabel(ctx.getString(R.string.compress_level)))
        for ((m, title, hint) in rows) {
            val estimate = TextView(ctx).apply {
                textSize = 13f
                setTextColor(ctx.color(R.color.accent_text))
                setTypeface(typeface, Typeface.BOLD)
            }
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(ctx.dp(14), ctx.dp(10), ctx.dp(14), ctx.dp(10))
                addView(LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(ctx).apply {
                        text = ctx.getString(title)
                        textSize = 15f
                        setTextColor(ctx.color(R.color.text))
                        setTypeface(typeface, Typeface.BOLD)
                    })
                    addView(muted(ctx.getString(hint), top = 0))
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                addView(estimate)
                setOnClickListener { select(m) }
            }
            cards[m] = card
            when (m) {
                Mode.HIGH -> estimates[Level.HIGH] = estimate
                Mode.MEDIUM -> estimates[Level.MEDIUM] = estimate
                Mode.LOW -> estimates[Level.LOW] = estimate
                else -> Unit
            }
            body.addView(card, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = ctx.dp(8) })
            if (m == Mode.TARGET) body.addView(targetPanel)
            if (m == Mode.CUSTOM) body.addView(customPanel)
        }

        // Target size
        val targetInput = number(ctx.getString(R.string.compress_target_input)).apply { setText("1") }
        targetPanel.addView(targetInput)
        targetPanel.addView(ctx.chipGroup(listOf("MB", "KB"), 0) { unitMb = it == 0 })
        targetPanel.addView(muted(ctx.getString(R.string.compress_target_note)))

        // Custom
        var quality = 75
        val qualityLabel = TextView(ctx).apply { setTextColor(ctx.color(R.color.text)); textSize = 14f }
        fun showQuality() { qualityLabel.text = ctx.getString(R.string.compress_quality, quality) }
        showQuality()
        if (formats.any { it != "png" }) {
            customPanel.addView(qualityLabel)
            customPanel.addView(SeekBar(ctx).apply {
                max = 99
                progress = quality - 1
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { quality = p + 1; showQuality() }
                    override fun onStartTrackingTouch(s: SeekBar) = Unit
                    override fun onStopTrackingTouch(s: SeekBar) = Unit
                })
            })
        }
        val sideInput = number(ctx.getString(R.string.compress_side_input))
        customPanel.addView(sideInput)
        val colorsInput = number(ctx.getString(R.string.compress_colors_input))
        if ("png" in formats) customPanel.addView(colorsInput)

        // Switches
        val strip = switch(ctx.getString(R.string.image_strip), true)
        val keep = switch(ctx.getString(R.string.compress_keep), true)
        body.addView(strip)
        body.addView(keep)
        val keepHint = muted(ctx.getString(R.string.compress_keep_on))
        body.addView(keepHint)
        keep.setOnCheckedChangeListener { _, on -> keepHint.setText(if (on) R.string.compress_keep_on else R.string.compress_keep_off) }

        select(Mode.MEDIUM)
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.compress_title, files.size, files.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.compress, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()

        // Estimates off the main thread; dropped if the dialog is gone.
        val worker = Executors.newSingleThreadExecutor()
        estimates.values.forEach { it.text = "…" }
        for (level in Level.values()) worker.execute {
            val est = Estimate.total(files) { ImageCompression.preset(level, it) }
            ctx.runOnUiThread { estimates[level]?.text = est?.let { "≈ " + size(it) } ?: "" }
        }
        dialog.setOnDismissListener { worker.shutdownNow() }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val options = when (mode) {
                Mode.HIGH, Mode.MEDIUM, Mode.LOW -> CompressOptions(level = Level.valueOf(mode.name))
                Mode.TARGET -> {
                    val value = targetInput.text.toString().toDoubleOrNull()
                    if (value == null || value <= 0) {
                        targetInput.error = ctx.getString(R.string.compress_target_error)
                        return@setOnClickListener
                    }
                    CompressOptions(level = null, targetBytes = (value * if (unitMb) 1_000_000 else 1_000).toLong())
                }
                Mode.CUSTOM -> {
                    val side = sideInput.text.toString().toIntOrNull() ?: 0
                    val colors = colorsInput.text.toString().toIntOrNull() ?: 0
                    if (sideInput.text.isNotEmpty() && side !in 16..20000) {
                        sideInput.error = ctx.getString(R.string.image_resize_range, 16, 20000); return@setOnClickListener
                    }
                    if (colorsInput.text.isNotEmpty() && colors !in 2..256) {
                        colorsInput.error = ctx.getString(R.string.image_resize_range, 2, 256); return@setOnClickListener
                    }
                    CompressOptions(level = null, custom = ImageSettings(quality, side, colors))
                }
            }.copy(stripMetadata = strip.isChecked, keepOriginal = keep.isChecked)
            dialog.dismiss()
            onCompress(files.map { it.first }, options)
        }
    }

    private fun size(bytes: Long) = formatSize(bytes)

    private fun muted(text: String, top: Int = 8) = TextView(activity).apply {
        this.text = text
        textSize = 13f
        setTextColor(activity.color(R.color.muted))
        setPadding(activity.dp(4), activity.dp(top), 0, activity.dp(4))
    }

    private fun number(hint: String) = EditText(activity).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        isSingleLine = true
        this.hint = hint
        setTextColor(activity.color(R.color.text))
        setHintTextColor(activity.color(R.color.muted))
    }

    private fun switch(label: String, on: Boolean) = Switch(activity).apply {
        text = label
        isChecked = on
        textSize = 15f
        setTextColor(activity.color(R.color.text))
        setPadding(activity.dp(4), activity.dp(14), 0, activity.dp(2))
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
}
