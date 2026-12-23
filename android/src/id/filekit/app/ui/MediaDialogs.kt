package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.media.MediaOps
import id.filekit.app.core.media.VideoTask
import java.io.File
import java.util.Locale

private fun mediaMuted(activity: Activity, text: String, top: Int = 8) = TextView(activity).apply {
    this.text = text
    textSize = 13f
    setTextColor(activity.color(R.color.muted))
    setPadding(activity.dp(4), activity.dp(top), 0, activity.dp(4))
}

private fun mediaBody(activity: Activity) = LinearLayout(activity).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(activity.dp(20), activity.dp(4), activity.dp(20), activity.dp(8))
}

private fun mediaSwitch(activity: Activity, label: String, on: Boolean) = Switch(activity).apply {
    text = label
    isChecked = on
    textSize = 15f
    setTextColor(activity.color(R.color.text))
    setPadding(activity.dp(4), activity.dp(14), 0, activity.dp(2))
}

private fun mediaDecimal(activity: Activity, hint: String) = EditText(activity).apply {
    inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
    isSingleLine = true
    this.hint = hint
    setTextColor(activity.color(R.color.text))
    setHintTextColor(activity.color(R.color.muted))
}

private fun mediaToast(activity: Activity, text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

/** "1:05" for a duration in microseconds. */
private fun mediaTime(us: Long): String {
    val totalSec = (us + 500_000L) / 1_000_000L
    return "%d:%02d".format(Locale.US, totalSec / 60, totalSec % 60)
}

/** Quality cards High / Medium / Low shared by the audio and video sheets. */
internal fun qualityCards(
    activity: Activity,
    hints: List<Int>,
    onSelect: (Level) -> Unit,
): Pair<LinearLayout, (Level) -> Unit> {
    val box = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    val cards = mutableMapOf<Level, LinearLayout>()
    fun select(level: Level) {
        cards.forEach { (k, v) -> v.isSelected = k == level; activity.styleSelectable(v, 12) }
        onSelect(level)
    }
    val rows = listOf(
        Triple(Level.HIGH, R.string.compress_high, hints[0]),
        Triple(Level.MEDIUM, R.string.compress_medium, hints[1]),
        Triple(Level.LOW, R.string.compress_low, hints[2]),
    )
    for ((level, title, hint) in rows) {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(10))
            addView(TextView(activity).apply {
                text = activity.getString(title)
                textSize = 15f
                setTextColor(activity.color(R.color.text))
                setTypeface(typeface, Typeface.BOLD)
            })
            addView(mediaMuted(activity, activity.getString(hint), top = 0))
            setOnClickListener { select(level) }
        }
        cards[level] = card
        box.addView(card, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = activity.dp(8) })
    }
    select(Level.MEDIUM)
    return box to ::select
}

/** Audio tool: output format (M4A/AAC or WAV), quality level and Keep original. */
class AudioDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, targetId: String, level: Level, mono: Boolean, keepOriginal: Boolean) -> Unit,
) {
    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val audio = files.filter { it.isFile && registry.formatOf(it)?.kind == "audio" }
        val skipped = files.size - audio.size
        if (audio.isEmpty()) return mediaToast(activity, activity.getString(R.string.audio_none))
        val ctx = activity
        var targetId = "aac"
        var level = Level.MEDIUM
        val body = mediaBody(ctx)
        ctx.skippedNote(skipped, R.plurals.media_skipped)?.let(body::addView)
        body.addView(mediaMuted(ctx, ctx.getString(R.string.audio_note)))
        body.addView(ctx.sectionLabel(ctx.getString(R.string.audio_output)))

        val qualityBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val mono = mediaSwitch(ctx, ctx.getString(R.string.audio_mono), false).apply { visibility = View.GONE }
        val (quality, selectLevel) = qualityCards(
            ctx,
            listOf(R.string.audio_high_hint, R.string.audio_medium_hint, R.string.audio_low_hint),
        ) { level = it; mono.visibility = if (it == Level.LOW) View.VISIBLE else View.GONE }
        qualityBox.addView(ctx.sectionLabel(ctx.getString(R.string.compress_level)))
        qualityBox.addView(quality)
        qualityBox.addView(mono)
        selectLevel(Level.MEDIUM)

        body.addView(ctx.chipGroup(listOf(
            ctx.getString(R.string.audio_m4a),
            ctx.getString(R.string.audio_wav),
        ), 0) { i ->
            targetId = if (i == 0) "aac" else "wav"
            qualityBox.visibility = if (targetId == "aac") View.VISIBLE else View.GONE
        })
        body.addView(qualityBox)

        val keep = mediaSwitch(ctx, ctx.getString(R.string.compress_keep), true)
        body.addView(keep)
        val keepHint = mediaMuted(ctx, ctx.getString(R.string.compress_keep_on))
        body.addView(keepHint)
        keep.setOnCheckedChangeListener { _, on ->
            keepHint.setText(if (on) R.string.compress_keep_on else R.string.compress_keep_off)
        }

        AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.audio_title, audio.size, audio.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.convert) { _, _ ->
                onApply(audio, targetId, level, mono.isChecked && level == Level.LOW, keep.isChecked)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/** Video tool: MP4 (H.264), extract audio as M4A or WAV, quality level and trim. */
class VideoDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, mode: VideoTask.Mode, level: Level, startUs: Long, endUs: Long, keepOriginal: Boolean) -> Unit,
) {
    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val videos = files.filter { it.isFile && registry.formatOf(it)?.kind == "video" }
        val skipped = files.size - videos.size
        if (videos.isEmpty()) return mediaToast(activity, activity.getString(R.string.video_none))
        val ctx = activity
        val modes = VideoTask.Mode.values().filter { it != VideoTask.Mode.MP4 || MediaOps.CAN_MAKE_VIDEO }
        var mode = modes.first()
        var level = Level.MEDIUM
        val body = mediaBody(ctx)
        ctx.skippedNote(skipped, R.plurals.media_skipped)?.let(body::addView)
        body.addView(mediaMuted(ctx, ctx.getString(R.string.video_note)))
        body.addView(ctx.sectionLabel(ctx.getString(R.string.video_output)))

        val qualityBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val (quality, selectLevel) = qualityCards(
            ctx,
            listOf(R.string.video_high_hint, R.string.video_medium_hint, R.string.video_low_hint),
        ) { level = it }
        qualityBox.addView(ctx.sectionLabel(ctx.getString(R.string.compress_level)))
        qualityBox.addView(quality)
        selectLevel(Level.MEDIUM)

        body.addView(ctx.chipGroup(modes.map {
            ctx.getString(when (it) {
                VideoTask.Mode.MP4 -> R.string.video_mp4
                VideoTask.Mode.AUDIO_M4A -> R.string.video_audio_m4a
                VideoTask.Mode.AUDIO_WAV -> R.string.video_audio_wav
            })
        }, 0) { i ->
            mode = modes[i]
            qualityBox.visibility = if (mode == VideoTask.Mode.AUDIO_WAV) View.GONE else View.VISIBLE
        })
        if (!MediaOps.CAN_MAKE_VIDEO) body.addView(mediaMuted(ctx, ctx.getString(R.string.video_needs_android)))
        body.addView(qualityBox)

        // Trim: optional start and end in seconds.
        val single = videos.singleOrNull()
        val durationUs = single?.let { MediaOps.durationUs(it) } ?: 0L
        body.addView(ctx.sectionLabel(ctx.getString(R.string.video_trim)))
        if (single != null && durationUs > 0) {
            body.addView(mediaMuted(ctx, ctx.getString(R.string.video_length, mediaTime(durationUs))))
        }
        val startInput = mediaDecimal(ctx, ctx.getString(R.string.video_trim_start))
        val endInput = mediaDecimal(ctx, ctx.getString(R.string.video_trim_end))
        body.addView(startInput)
        body.addView(endInput)
        body.addView(mediaMuted(ctx, ctx.getString(R.string.video_trim_note)))

        val keep = mediaSwitch(ctx, ctx.getString(R.string.compress_keep), true)
        body.addView(keep)
        val keepHint = mediaMuted(ctx, ctx.getString(R.string.compress_keep_on))
        body.addView(keepHint)
        keep.setOnCheckedChangeListener { _, on ->
            keepHint.setText(if (on) R.string.compress_keep_on else R.string.compress_keep_off)
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.video_title, videos.size, videos.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.convert, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val startSec = startInput.text.toString().trim().toDoubleOrNull() ?: 0.0
            val endSec = endInput.text.toString().trim().toDoubleOrNull() ?: 0.0
            if (startInput.text.isNotBlank() && startSec < 0 || endInput.text.isNotBlank() && endSec < 0) {
                endInput.error = ctx.getString(R.string.video_trim_error)
                return@setOnClickListener
            }
            if (startInput.text.isNotBlank() && startInput.text.toString().trim().toDoubleOrNull() == null ||
                endInput.text.isNotBlank() && endInput.text.toString().trim().toDoubleOrNull() == null
            ) {
                endInput.error = ctx.getString(R.string.video_trim_error)
                return@setOnClickListener
            }
            if (endSec > 0 && endSec <= startSec) {
                endInput.error = ctx.getString(R.string.video_trim_error)
                return@setOnClickListener
            }
            val limitUs = when {
                durationUs > 0 -> durationUs
                else -> 0L
            }
            if (limitUs > 0) {
                if (startSec * 1_000_000.0 >= limitUs - 50_000) {
                    startInput.error = ctx.getString(R.string.video_trim_range, mediaTime(limitUs))
                    return@setOnClickListener
                }
                if (endSec * 1_000_000.0 > limitUs + 50_000) {
                    endInput.error = ctx.getString(R.string.video_trim_range, mediaTime(limitUs))
                    return@setOnClickListener
                }
            }
            dialog.dismiss()
            onApply(
                videos, mode, level,
                (startSec * 1_000_000.0).toLong().coerceAtLeast(0L),
                (endSec * 1_000_000.0).toLong().coerceAtLeast(0L),
                keep.isChecked,
            )
        }
    }
}
