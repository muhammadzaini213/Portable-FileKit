package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.meta.Found
import id.filekit.app.core.meta.Metadata
import java.io.File

/**
 * Remove metadata (#30): shows what each selected file carries (author, camera, GPS,
 * tags, cover art …), then writes clean copies.
 */
class MetadataDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>) -> Unit,
) {

    fun start(picked: List<File>) {
        val registry = Registry.get(activity)
        val files = picked.filter { it.isFile }
        if (files.isEmpty()) return toast(activity.getString(R.string.meta_none_selected))
        val ctx = activity
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(4), ctx.dp(20), ctx.dp(8))
        }
        val loading = hint(ctx.getString(R.string.meta_reading))
        body.addView(loading)

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.meta_title, files.size, files.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.meta_remove, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        val remove = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        remove.isEnabled = false

        // Reading a big PDF or video takes a moment: off the main thread.
        Thread {
            val shown = files.take(MAX_SHOWN).map { f ->
                val id = registry.formatOf(f)?.id
                Triple(f, Metadata.supports(id), if (Metadata.supports(id)) Metadata.inspect(id!!, f) else emptyList())
            }
            val supported = files.filter { Metadata.supports(registry.formatOf(it)?.id) }
            val hasPdf = supported.any { registry.formatOf(it)?.id == "pdf" }
            ctx.runOnUiThread {
                if (!dialog.isShowing) return@runOnUiThread
                body.removeView(loading)
                for ((file, ok, found) in shown) body.addView(fileBlock(file, ok, found))
                if (files.size > MAX_SHOWN) body.addView(hint(ctx.resources.getQuantityString(
                    R.plurals.meta_more, files.size - MAX_SHOWN, files.size - MAX_SHOWN)))
                body.addView(hint(ctx.getString(R.string.meta_hint)).apply { setPadding(0, ctx.dp(16), 0, 0) })
                if (hasPdf) body.addView(hint(ctx.getString(R.string.meta_pdf_hint)).apply {
                    setTextColor(ctx.color(R.color.accent_text))
                    setPadding(0, ctx.dp(8), 0, 0)
                })
                remove.isEnabled = supported.isNotEmpty()
                remove.setOnClickListener {
                    dialog.dismiss()
                    onApply(supported)
                }
            }
        }.start()
    }

    private fun fileBlock(file: File, supported: Boolean, found: List<Found>) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, activity.dp(12), 0, 0)
        addView(TextView(context).apply {
            text = file.name
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(activity.color(R.color.text))
        })
        when {
            !supported -> addView(hint(activity.getString(R.string.meta_unsupported)))
            found.isEmpty() -> addView(hint(activity.getString(R.string.meta_nothing)))
            else -> found.forEach { f ->
                val label = activity.getString(label(f.key))
                addView(hint(if (f.value.isEmpty()) label else "$label: ${f.value.take(120)}").apply {
                    setTextColor(activity.color(R.color.text))
                })
            }
        }
    }

    private fun hint(text: String) = TextView(activity).apply {
        this.text = text
        textSize = 13f
        setTextColor(activity.color(R.color.muted))
        setPadding(0, activity.dp(2), 0, 0)
    }

    private fun label(key: String): Int = when (key) {
        "title" -> R.string.meta_k_title
        "author" -> R.string.meta_k_author
        "artist" -> R.string.meta_k_artist
        "album" -> R.string.meta_k_album
        "composer" -> R.string.meta_k_composer
        "genre" -> R.string.meta_k_genre
        "year" -> R.string.meta_k_year
        "subject" -> R.string.meta_k_subject
        "keywords" -> R.string.meta_k_keywords
        "creator" -> R.string.meta_k_creator
        "producer" -> R.string.meta_k_producer
        "created" -> R.string.meta_k_created
        "modified" -> R.string.meta_k_modified
        "camera" -> R.string.meta_k_camera
        "location" -> R.string.meta_k_location
        "software" -> R.string.meta_k_software
        "copyright" -> R.string.meta_k_copyright
        "comment" -> R.string.meta_k_comment
        "picture" -> R.string.meta_k_picture
        "xmp" -> R.string.meta_k_xmp
        "exif" -> R.string.meta_k_exif
        else -> R.string.meta_k_other
    }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val MAX_SHOWN = 20
    }
}
