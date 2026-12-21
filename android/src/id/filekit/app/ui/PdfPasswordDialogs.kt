package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.pdf.PdfPermissions
import java.io.File

private const val HIDDEN = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
private const val SHOWN = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD

private fun input(a: Activity, hint: Int) = EditText(a).apply {
    isSingleLine = true // before inputType: it would switch the dots off
    inputType = HIDDEN
    typeface = android.graphics.Typeface.DEFAULT
    setHint(hint)
    setTextColor(a.color(R.color.text))
    setHintTextColor(a.color(R.color.muted))
}

private fun check(a: Activity, text: Int, on: Boolean, onChange: (Boolean) -> Unit) = CheckBox(a).apply {
    setText(text)
    textSize = 15f
    isChecked = on
    setTextColor(a.color(R.color.text))
    setOnCheckedChangeListener { _, checked -> onChange(checked) }
}

private fun showPasswords(a: Activity, vararg fields: EditText) = check(a, R.string.pdf_password_show, false) { on ->
    for (f in fields) {
        f.inputType = if (on) SHOWN else HIDDEN
        f.typeface = android.graphics.Typeface.DEFAULT
        f.setSelection(f.text.length)
    }
}

private fun note(a: Activity, text: Int) = TextView(a).apply {
    setText(text)
    textSize = 13f
    setTextColor(a.color(R.color.muted))
    setPadding(a.dp(4), a.dp(8), 0, a.dp(4))
}

private fun body(a: Activity) = LinearLayout(a).apply {
    orientation = LinearLayout.VERTICAL
    setPadding(a.dp(20), a.dp(4), a.dp(20), a.dp(8))
}

private fun toast(a: Activity, text: Int) = Toast.makeText(a, text, Toast.LENGTH_LONG).show()

private fun pdfsOf(a: Activity, files: List<File>): List<File> {
    val registry = Registry.get(a)
    return files.filter { it.isFile && registry.formatOf(it)?.id == "pdf" }
}

/** Protect PDF: open password, what readers may do, and the owner password that lifts limits. */
class ProtectPdfDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, open: String, owner: String, permissions: PdfPermissions) -> Unit,
) {
    fun start(files: List<File>) {
        val a = activity
        val pdfs = pdfsOf(a, files)
        if (pdfs.isEmpty()) return toast(a, R.string.pdf_password_none)
        var allowed = PdfPermissions()
        val body = body(a)
        val open = input(a, R.string.pdf_password_open)
        val owner = input(a, R.string.pdf_password_owner)
        val ownerPart = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(owner)
            addView(note(a, R.string.pdf_password_owner_note))
        }
        fun limit(p: PdfPermissions) {
            allowed = p
            ownerPart.visibility = if (p == PdfPermissions()) View.GONE else View.VISIBLE
        }
        a.skippedNote(files.size - pdfs.size, R.plurals.pdf_only_skipped)?.let(body::addView)
        body.addView(open)
        body.addView(a.sectionLabel(a.getString(R.string.pdf_password_allow)))
        body.addView(check(a, R.string.pdf_allow_print, true) { limit(allowed.copy(print = it)) })
        body.addView(check(a, R.string.pdf_allow_copy, true) { limit(allowed.copy(copy = it)) })
        body.addView(check(a, R.string.pdf_allow_edit, true) { limit(allowed.copy(edit = it)) })
        body.addView(ownerPart)
        body.addView(showPasswords(a, open, owner))
        body.addView(note(a, R.string.pdf_password_note))
        val dialog = AlertDialog.Builder(a)
            .setTitle(a.resources.getQuantityString(R.plurals.pdf_protect_title, pdfs.size, pdfs.size))
            .setView(ScrollView(a).apply { addView(body) })
            .setPositiveButton(R.string.pdf_protect, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val openText = open.text.toString()
            val limited = allowed != PdfPermissions()
            val ownerText = if (limited) owner.text.toString() else ""
            when {
                openText.isEmpty() && !limited -> open.error = a.getString(R.string.pdf_password_needed)
                // The same password for both would lift the limits for everyone.
                ownerText.isNotEmpty() && ownerText == openText -> owner.error = a.getString(R.string.pdf_password_same)
                else -> {
                    dialog.dismiss()
                    onApply(pdfs, openText, ownerText, allowed)
                }
            }
        }
    }
}

/** Unlock PDF: the user types a password they know. */
class UnlockPdfDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, password: String) -> Unit,
) {
    fun start(files: List<File>) {
        val a = activity
        val pdfs = pdfsOf(a, files)
        if (pdfs.isEmpty()) return toast(a, R.string.pdf_password_none)
        val body = body(a)
        val password = input(a, R.string.pdf_password_current)
        a.skippedNote(files.size - pdfs.size, R.plurals.pdf_only_skipped)?.let(body::addView)
        body.addView(password)
        body.addView(showPasswords(a, password))
        body.addView(note(a, R.string.pdf_unlock_note))
        val dialog = AlertDialog.Builder(a)
            .setTitle(a.resources.getQuantityString(R.plurals.pdf_unlock_title, pdfs.size, pdfs.size))
            .setView(ScrollView(a).apply { addView(body) })
            .setPositiveButton(R.string.pdf_unlock, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = password.text.toString()
            if (text.isEmpty()) {
                password.error = a.getString(R.string.pdf_password_needed)
                return@setOnClickListener
            }
            dialog.dismiss()
            onApply(pdfs, text)
        }
    }
}
