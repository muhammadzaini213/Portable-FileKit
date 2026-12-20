package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.convert.Format
import id.filekit.app.core.convert.Planner
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.convert.Route
import java.io.File

/**
 * "Convert to…": the formats every selected file can reach, locked entries for missing
 * plugins, and the warnings table from spec/CONVERSIONS.md before the job starts.
 */
class ConvertFlow(
    private val activity: Activity,
    private val onConvert: (sources: List<File>, target: Format) -> Unit,
) {

    fun start(files: List<File>) {
        val registry = Registry.get(activity)
        val known = files.filter { it.isFile }.associateWith { registry.formatOf(it) }
        val unknown = known.filterValues { it == null }.keys
        val sources = known.filterValues { it != null }.mapValues { it.value!! }
        if (unknown.isNotEmpty()) {
            toast(activity.getString(R.string.convert_unknown, unknown.joinToString { it.name }))
        }
        if (sources.isEmpty()) return

        val targets = Planner(registry).commonTargets(sources.values.toList())
        if (targets.isEmpty()) return toast(activity.getString(R.string.convert_none))

        val labels = targets.map { (format, routes) ->
            val locked = routes.flatMap { it.lockedBy(registry) }.distinct()
            when {
                locked.isNotEmpty() -> "${format.name}  ·  " + activity.getString(R.string.convert_locked, pluginName(locked.first()))
                routes.any { it.lossy } -> "${format.name}  ·  " + activity.getString(R.string.convert_lossy_tag)
                else -> format.name
            }
        }.toTypedArray()

        AlertDialog.Builder(activity)
            .setTitle(R.string.convert_to)
            .setItems(labels) { _, which ->
                val (format, routes) = targets[which]
                val locked = routes.flatMap { it.lockedBy(registry) }.distinct()
                if (locked.isNotEmpty()) {
                    val plugin = registry.plugins[locked.first()]
                    toast(activity.getString(R.string.needs_plugin, pluginName(locked.first()), plugin?.sizeMb ?: 0, plugin?.version ?: ""))
                } else {
                    // Files already in the target format are left alone.
                    val todo = sources.filterValues { it.id != format.id }.keys.toList()
                    val skipped = sources.size - todo.size
                    if (skipped > 0) toast(activity.resources.getQuantityString(R.plurals.convert_skipped, skipped, skipped, format.name))
                    confirm(todo, format, routes)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirm(files: List<File>, target: Format, routes: List<Route>) {
        val warnings = warnings(routes, target)
        if (warnings.isEmpty()) return onConvert(files, target)
        AlertDialog.Builder(activity)
            .setTitle(R.string.warn_title)
            .setMessage(warnings.joinToString("\n\n") { "• " + activity.getString(it) })
            .setPositiveButton(R.string.convert) { _, _ -> onConvert(files, target) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** The warnings table of spec/CONVERSIONS.md. */
    private fun warnings(routes: List<Route>, target: Format): List<Int> = buildList {
        val sources = routes.map { it.from }
        if (sources.any { it.lossy } && !target.lossy) add(R.string.warn_no_gain)
        else if (routes.any { it.lossy }) add(R.string.warn_lossy)
        if (target.id in OPAQUE && sources.any { it.id in MAY_HAVE_ALPHA }) add(R.string.warn_transparency)
        if (sources.any { it.id in ANIMATED } && target.id != "gif-anim") add(R.string.warn_animation)
        if (routes.any { r -> r.edges.any { it.note?.contains("per page") == true } }) add(R.string.warn_many)
    }

    private fun pluginName(id: String) = id.replaceFirstChar { it.uppercase() }

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private companion object {
        val OPAQUE = setOf("jpg")
        val MAY_HAVE_ALPHA = setOf("png", "webp", "gif", "ico", "tiff", "bmp", "heic", "avif", "svg")
        val ANIMATED = setOf("gif")
    }
}
