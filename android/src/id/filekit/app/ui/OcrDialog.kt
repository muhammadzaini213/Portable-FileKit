package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.Prefs
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.ocr.OcrLanguage
import id.filekit.app.core.ocr.OcrTask
import java.io.File

/**
 * OCR: PDFs and pictures → searchable PDFs. Needs the OCR plugin; without it the "get the
 * plugin" sheet opens, and the files wait until the plugin is installed ([resumePending]).
 */
class OcrDialog(
    private val activity: Activity,
    private val onApply: (files: List<File>, language: OcrLanguage, withText: Boolean) -> Unit,
) {
    private var pending: List<File>? = null

    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val usable = files.filter { f ->
            f.isFile && registry.formatOf(f)?.let { it.id == "pdf" || it.kind == "image" } == true
        }
        if (usable.isEmpty()) return Toast.makeText(activity, R.string.ocr_none, Toast.LENGTH_LONG).show()
        val plugin = registry.installed[OcrTask.PLUGIN]
        if (plugin == null || !plugin.compatible) {
            if (registry.plugins[OcrTask.PLUGIN]?.released == true) pending = usable
            return PluginSheet(activity).show(OcrTask.PLUGIN)
        }
        ask(usable, files.size - usable.size)
    }

    /** Call from onResume and when a plugin is installed: carries on once the plugin is there. */
    fun resumePending() {
        val files = pending ?: return
        if (Registry.get(activity).installed[OcrTask.PLUGIN]?.compatible != true) return
        pending = null
        files.filter { it.isFile }.takeIf { it.isNotEmpty() }?.let(::start)
    }

    private fun ask(files: List<File>, skipped: Int) {
        val prefs = Prefs(activity)
        var language = prefs.ocrLanguage?.let(OcrLanguage::of) ?: OcrLanguage.BOTH
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(4), activity.dp(20), activity.dp(8))
        }
        activity.skippedNote(skipped, R.plurals.ocr_skipped)?.let(body::addView)
        body.addView(TextView(activity).apply {
            text = activity.getString(R.string.ocr_note)
            textSize = 13f
            setTextColor(activity.color(R.color.muted))
            setPadding(activity.dp(4), activity.dp(8), 0, activity.dp(4))
        })
        body.addView(activity.sectionLabel(activity.getString(R.string.ocr_language)))
        val labels = listOf(R.string.ocr_english, R.string.ocr_indonesian, R.string.ocr_both).map(activity::getString)
        body.addView(activity.chipGroup(labels, language.ordinal) { language = OcrLanguage.entries[it] })
        val txt = Switch(activity).apply {
            text = activity.getString(R.string.ocr_txt)
            isChecked = prefs.ocrText
            textSize = 15f
            setTextColor(activity.color(R.color.text))
            setPadding(activity.dp(4), activity.dp(14), 0, activity.dp(2))
        }
        body.addView(txt)
        AlertDialog.Builder(activity)
            .setTitle(activity.resources.getQuantityString(R.plurals.ocr_title, files.size, files.size))
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton(R.string.ocr_start) { _, _ ->
                prefs.ocrLanguage = language.code
                prefs.ocrText = txt.isChecked
                onApply(files, language, txt.isChecked)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
