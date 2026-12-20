package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.image.ImageEdit
import java.io.File

/** Options for the image tools job: resize, crop to an aspect, rotate/flip, remove metadata. */
class ImageToolsDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, edit: ImageEdit) -> Unit,
) {

    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val images = files.filter { it.isFile && registry.formatOf(it)?.kind == "image" }
        val others = files.size - images.size
        if (images.isEmpty()) return toast(activity.getString(R.string.image_tools_none))
        if (others > 0) toast(activity.resources.getQuantityString(R.plurals.image_tools_skipped, others, others))
        show(images, images.any { registry.formatOf(it)?.id == "gif" })
    }

    private fun show(images: List<File>, hasGif: Boolean) {
        val ctx = activity
        var resize = ImageEdit.Resize.NONE
        var aspect = 0
        var rotate = 0
        var flipH = false
        var flipV = false

        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(4), ctx.dp(20), ctx.dp(8))
        }

        // Resize
        val sizeInput = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
            visibility = View.GONE
            setTextColor(ctx.color(R.color.text))
            setHintTextColor(ctx.color(R.color.muted))
        }
        body.addView(ctx.sectionLabel(ctx.getString(R.string.image_resize)))
        body.addView(ctx.chipGroup(listOf(
            ctx.getString(R.string.image_resize_keep),
            ctx.getString(R.string.image_resize_side),
            ctx.getString(R.string.image_resize_percent),
        ), 0) { i ->
            resize = ImageEdit.Resize.values()[i]
            sizeInput.visibility = if (i == 0) View.GONE else View.VISIBLE
            sizeInput.setText(if (i == 1) "1600" else "50")
            sizeInput.hint = ctx.getString(if (i == 1) R.string.image_resize_side_hint else R.string.image_resize_percent_hint)
        })
        body.addView(sizeInput)

        // Crop
        body.addView(ctx.sectionLabel(ctx.getString(R.string.image_crop)))
        body.addView(ctx.chipGroup(ImageEdit.ASPECTS.map { (w, h) ->
            if (w == 0) ctx.getString(R.string.image_crop_none) else "$w:$h"
        }, 0) { aspect = it })

        // Rotate & flip
        body.addView(ctx.sectionLabel(ctx.getString(R.string.image_rotate)))
        body.addView(ctx.chipGroup(listOf("0°", "90° ↻", "180°", "90° ↺"), 0) { rotate = listOf(0, 90, 180, 270)[it] })
        body.addView(ctx.toggleChips(listOf(ctx.getString(R.string.image_flip_h), ctx.getString(R.string.image_flip_v))) { i, on ->
            if (i == 0) flipH = on else flipV = on
        })

        // Metadata
        val strip = Switch(ctx).apply {
            text = ctx.getString(R.string.image_strip)
            isChecked = true
            textSize = 15f
            setTextColor(ctx.color(R.color.text))
            setPadding(ctx.dp(4), ctx.dp(20), 0, ctx.dp(4))
        }
        body.addView(strip)
        body.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.image_strip_hint)
            textSize = 13f
            setTextColor(ctx.color(R.color.muted))
            setPadding(ctx.dp(4), 0, 0, 0)
        })
        if (hasGif) body.addView(TextView(ctx).apply {
            text = ctx.getString(R.string.warn_animation)
            textSize = 13f
            setTextColor(ctx.color(R.color.accent_text))
            setPadding(ctx.dp(4), ctx.dp(16), 0, 0)
        })

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.image_tools_title, images.size, images.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.apply, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = sizeInput.text.toString().toIntOrNull() ?: 0
            val range = if (resize == ImageEdit.Resize.LONGEST_SIDE) 16..20000 else 1..400
            if (resize != ImageEdit.Resize.NONE && value !in range) {
                sizeInput.error = ctx.getString(R.string.image_resize_range, range.first, range.last)
                return@setOnClickListener
            }
            val (aw, ah) = ImageEdit.ASPECTS[aspect]
            val edit = ImageEdit(resize, value, aw, ah, rotate, flipH, flipV, strip.isChecked)
            if (!edit.changesPixels && !edit.stripMetadata) return@setOnClickListener toast(ctx.getString(R.string.image_tools_nothing))
            dialog.dismiss()
            onApply(images, edit)
        }
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()
}
