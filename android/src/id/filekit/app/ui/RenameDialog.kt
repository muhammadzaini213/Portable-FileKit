package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.Rename
import java.io.File

/**
 * Rename many files at once: a new name with a number, find and replace, text before and after,
 * and a preview of every name before anything changes. [Rename] makes the names, the same as on
 * desktop. [onDone] runs after the names changed, and again after an undo.
 */
class RenameDialog(private val activity: Activity, private val onDone: () -> Unit) {

    fun start(files: List<File>) {
        val ctx = activity
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(20), ctx.dp(4), ctx.dp(20), ctx.dp(8))
        }
        fun field(hint: Int, number: Boolean = false, value: String = "") = EditText(ctx).apply {
            this.hint = ctx.getString(hint)
            setText(value)
            isSingleLine = true
            inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(ctx.color(R.color.text))
            setHintTextColor(ctx.color(R.color.muted))
        }
        val name = field(R.string.rename_name_hint)
        val before = field(R.string.rename_before)
        val after = field(R.string.rename_after)
        val find = field(R.string.rename_find)
        val replace = field(R.string.rename_replace)
        val start = field(R.string.rename_start, number = true, value = "1")
        val digits = field(R.string.rename_digits, number = true, value = "3")
        var order = Rename.Order.NAME
        val numbering = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        val number = Switch(ctx).apply {
            setText(R.string.rename_number)
            textSize = 15f
            setTextColor(ctx.color(R.color.text))
            setPadding(ctx.dp(4), ctx.dp(14), 0, ctx.dp(2))
        }
        val about = muted("")
        val preview = TextView(ctx).apply {
            textSize = 13f
            setTextColor(ctx.color(R.color.text))
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            background = ctx.rounded(ctx.color(R.color.panel), 10, ctx.color(R.color.border))
        }

        body.addView(ctx.sectionLabel(ctx.getString(R.string.rename_name)))
        body.addView(name)
        body.addView(before)
        body.addView(after)
        body.addView(find)
        body.addView(replace)
        body.addView(number)
        body.addView(muted(ctx.getString(R.string.rename_number_hint)))
        numbering.addView(start)
        numbering.addView(digits)
        numbering.addView(ctx.sectionLabel(ctx.getString(R.string.rename_order)))
        body.addView(numbering)
        body.addView(ctx.sectionLabel(ctx.getString(R.string.rename_preview)))
        body.addView(about)
        body.addView(preview)
        body.addView(muted(ctx.getString(R.string.rename_note)))

        fun rule() = Rename.Rule(
            name = name.text.toString(), find = find.text.toString(), replace = replace.text.toString(),
            before = before.text.toString(), after = after.text.toString(), number = number.isChecked,
            start = start.text.toString().toLongOrNull()?.coerceIn(0, 1_000_000_000) ?: 0,
            digits = (digits.text.toString().toIntOrNull() ?: 1).coerceIn(1, 9), order = order,
        )
        var planned = emptyList<Rename.Planned>()
        fun refresh() {
            numbering.visibility = if (number.isChecked) View.VISIBLE else View.GONE
            planned = Rename.plan(files, rule())
            val problems = planned.count { it.problem != null }
            val changed = planned.count { it.name != it.file.name }
            about.text = if (problems > 0) ctx.resources.getQuantityString(R.plurals.rename_problems, problems, problems)
            else ctx.resources.getQuantityString(R.plurals.rename_changes, changed, changed)
            about.setTextColor(ctx.color(if (problems > 0) R.color.error else R.color.muted))
            val lines = planned.take(SHOWN).map { p ->
                val problem = p.problem?.let { "  ·  " + ctx.getString(problemText(it)) }.orEmpty()
                "${p.file.name}  →  ${p.name}$problem"
            }
            val more = if (planned.size > SHOWN) "\n" + ctx.getString(R.string.rename_more, planned.size - SHOWN) else ""
            preview.text = lines.joinToString("\n") + more
        }
        numbering.addView(ctx.chipGroup(listOf(
            ctx.getString(R.string.rename_by_name),
            ctx.getString(R.string.rename_by_date),
            ctx.getString(R.string.rename_by_size),
        ), 0) { i -> order = Rename.Order.values()[i]; refresh() })
        val watcher = object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = refresh()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        }
        listOf(name, before, after, find, replace, start, digits).forEach { it.addTextChangedListener(watcher) }
        number.setOnCheckedChangeListener { _, _ -> refresh() }
        refresh()

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(ctx.resources.getQuantityString(R.plurals.rename_many_title, files.size, files.size))
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.rename, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            refresh()
            planned.firstNotNullOfOrNull { it.problem }?.let { return@setOnClickListener toast(ctx.getString(problemText(it))) }
            val moves = planned.map { Rename.Move(it.file, File(it.file.parentFile, it.name)) }.filter { it.to != it.from }
            if (moves.isEmpty()) return@setOnClickListener toast(ctx.getString(R.string.rename_nothing))
            dialog.dismiss()
            run({ Rename.apply(moves) }) { done -> undoable(done) }
        }
    }

    /** Renames off the main thread: many files on a slow card take a while. */
    private fun run(work: () -> List<Rename.Move>, then: (List<Rename.Move>) -> Unit) {
        Thread {
            val result = try { Result.success(work()) } catch (e: Rename.Failed) { Result.failure(e) }
            activity.runOnUiThread {
                onDone()
                result.onSuccess(then).onFailure { toast(failure((it as Rename.Failed).code)) }
            }
        }.start()
    }

    private fun undoable(moves: List<Rename.Move>) {
        AlertDialog.Builder(activity)
            .setMessage(activity.resources.getQuantityString(R.plurals.rename_done, moves.size, moves.size))
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(R.string.undo) { _, _ ->
                run({ Rename.undo(moves) }) { toast(activity.resources.getQuantityString(R.plurals.rename_undone, moves.size)) }
            }
            .show()
    }

    private fun problemText(code: String) = when (code) {
        "exists" -> R.string.rename_problem_exists
        "twice" -> R.string.rename_problem_twice
        else -> R.string.rename_problem_invalid_name
    }

    private fun failure(code: String) = when (code) {
        "exists", "twice", "invalid_name" -> activity.getString(problemText(code))
        "missing" -> activity.getString(R.string.rename_missing)
        else -> activity.getString(R.string.error_failed, code)
    }

    private fun muted(text: String) = TextView(activity).apply {
        this.text = text
        textSize = 13f
        setTextColor(activity.color(R.color.muted))
        setPadding(activity.dp(4), activity.dp(8), 0, activity.dp(4))
    }

    private fun toast(text: String) = android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_LONG).show()

    private companion object { const val SHOWN = 100 }
}
