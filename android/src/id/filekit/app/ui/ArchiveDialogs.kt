package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.archive.ArchiveOps
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.Registry
import java.io.File

private fun arcMuted(activity: Activity, text: String, top: Int = 8) = android.widget.TextView(activity).apply {
    this.text = text
    textSize = 13f
    setTextColor(activity.color(R.color.muted))
    setPadding(activity.dp(4), activity.dp(top), 0, activity.dp(4))
}

private fun arcBody(activity: Activity) = LinearLayout(activity).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(activity.dp(20), activity.dp(4), activity.dp(20), activity.dp(8))
}

private fun arcPasswordInput(activity: Activity, hint: String) = EditText(activity).apply {
    isSingleLine = true // before inputType: it would switch the dots off
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    typeface = android.graphics.Typeface.DEFAULT
    this.hint = hint
    setTextColor(activity.color(R.color.text))
    setHintTextColor(activity.color(R.color.muted))
}

private fun arcToast(activity: Activity, text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

/** Create one archive from the selection: format, compression level and optional AES-256 password. */
class ArchiveCreateDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, format: ArchiveOps.Format, level: Level, password: String?) -> Unit,
) {
    fun start(files: List<File>) {
        val usable = files.filter { it.exists() }
        if (usable.isEmpty()) return arcToast(activity, activity.getString(R.string.archive_none))
        var format = ArchiveOps.Format.ZIP
        var level = Level.MEDIUM
        val ctx = activity
        val body = arcBody(ctx)
        body.addView(ctx.sectionLabel(ctx.getString(R.string.archive_format)))
        val password = arcPasswordInput(ctx, ctx.getString(R.string.archive_password))
        val passwordNote = arcMuted(ctx, ctx.getString(R.string.archive_password_note))
        val formats = ArchiveOps.CREATE_FORMATS
        body.addView(ctx.chipGroup(formats.map { it.ext.uppercase() }, 0) { i ->
            format = formats[i]
            val canEncrypt = format == ArchiveOps.Format.ZIP || format == ArchiveOps.Format.SEVEN_Z
            password.visibility = if (canEncrypt) View.VISIBLE else View.GONE
            passwordNote.visibility = if (canEncrypt) View.VISIBLE else View.GONE
        })
        if (!ArchiveOps.canUse(ArchiveOps.Format.SEVEN_Z)) body.addView(arcMuted(ctx, ctx.getString(R.string.archive_needs_android)))
        body.addView(ctx.sectionLabel(ctx.getString(R.string.archive_level)))
        body.addView(ctx.chipGroup(listOf(
            ctx.getString(R.string.archive_fastest),
            ctx.getString(R.string.archive_normal),
            ctx.getString(R.string.archive_smallest),
        ), 1) { i ->
            level = when (i) {
                0 -> Level.HIGH
                1 -> Level.MEDIUM
                else -> Level.LOW
            }
        })
        body.addView(password)
        body.addView(passwordNote)
        AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.archive_title, usable.size, usable.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.archive_create) { _, _ ->
                onApply(usable, format, level, password.text.toString().takeIf { it.isNotEmpty() })
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

/** Extract selected archives next to themselves, with an optional password. */
class ExtractArchiveDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, password: String?) -> Unit,
) {
    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val archives = files.filter { f ->
            f.isFile && registry.formatOf(f)?.let { it.kind == "archive" && ArchiveOps.formatOf(it.id) != null } == true
        }
        val usable = archives.filter { ArchiveOps.canUse(ArchiveOps.formatOf(registry.formatOf(it)!!.id)!!) }
        if (archives.isNotEmpty() && usable.isEmpty()) return arcToast(activity, activity.getString(R.string.archive_needs_android))
        val skipped = files.size - archives.size
        if (archives.isEmpty()) return arcToast(activity, activity.getString(R.string.archive_extract_none))
        val ctx = activity
        val body = arcBody(ctx)
        ctx.skippedNote(skipped, R.plurals.archive_extract_skipped)?.let(body::addView)
        body.addView(arcMuted(ctx, ctx.getString(R.string.archive_extract_note)))
        val password = arcPasswordInput(ctx, ctx.getString(R.string.archive_password))
        body.addView(ctx.sectionLabel(ctx.getString(R.string.archive_password_title)))
        body.addView(password)
        AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.archive_extract_title, archives.size, archives.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.tool_extract) { _, _ ->
                onApply(archives, password.text.toString().takeIf { it.isNotEmpty() })
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
