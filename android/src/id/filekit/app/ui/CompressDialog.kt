package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.text.format.Formatter
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.compress.CompressOptions
import id.filekit.app.core.compress.Estimate
import id.filekit.app.core.compress.ImageCompression
import id.filekit.app.core.compress.ImageSettings
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.Registry
import java.io.File
import java.util.concurrent.Executors

/**
 * The compress sheet (spec/COMPRESSION.md): High / Medium / Low with an estimated size
 * each, Target size, Custom, and the Remove metadata / Keep original switches.
 */
class CompressDialog(
    private val activity: Activity,
    private val onCompress: (files: List<File>, options: CompressOptions) -> Unit,
) {

    private enum class Mode { HIGH, MEDIUM, LOW, TARGET, CUSTOM }

    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        if (files.any { it.isFile && registry.formatOf(it)?.id == "pdf" }) {
            PdfCompressDialog(activity, onCompress).start(files)
            return
        }
        val usable = files.filter { it.isFile }.mapNotNull { f ->
            registry.formatOf(f)?.id?.takeIf { it in ImageCompression.SUPPORTED }?.let { f to it }
        }
        val skipped = files.size - usable.size
        if (usable.isEmpty()) return toast(activity.getString(R.string.compress_none))
        if (skipped > 0) toast(activity.resources.getQuantityString(R.plurals.compress_skipped, skipped, skipped))
        show(usable)
    }

    private fun show(files: List<Pair<File, String>>) {
        val ctx = activity
        val formats = files.map { it.second }.toSet()
        val original = files.sumOf { it.first.length() }
        var mode = Mode.MEDIUM
        var unitMb = true

        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(4), ctx.dp(20), ctx.dp(8))
        }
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

    private fun size(bytes: Long) = Formatter.formatShortFileSize(activity, bytes)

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
