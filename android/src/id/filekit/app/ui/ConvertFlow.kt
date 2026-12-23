package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.archive.ArchiveOps
import id.filekit.app.core.convert.Format
import id.filekit.app.core.convert.Planner
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.media.MediaOps
import id.filekit.app.core.convert.Route
import id.filekit.app.core.plugins.Plugins
import java.io.File

/**
 * "Convert to…": the formats every selected file can reach, locked entries for missing
 * plugins, and the warnings table from spec/CONVERSIONS.md before the job starts.
 */
class ConvertFlow(
    private val activity: Activity,
    private val onConvert: (sources: List<File>, target: Format) -> Unit,
) {

    /** A conversion waiting for a plugin install; it continues on the next resume. */
    private data class Pending(val sources: Map<File, Format>, val targetId: String)
    private var pending: Pending? = null

    /**
     * Call from onResume: if the plugin the pending conversion waited for is now installed,
     * carry on where the user left off (spec/PLUGINS.md#ux).
     */
    fun resumePending() {
        val p = pending ?: return
        val registry = Registry.get(activity)
        val target = registry.formats[p.targetId] ?: return run { pending = null }
        val routes = Planner(registry).commonTargets(p.sources.values.toList()).firstOrNull { it.first.id == target.id }?.second
            ?: return run { pending = null }
        if (routes.any { it.lockedBy(registry).isNotEmpty() }) return
        pending = null
        val todo = p.sources.filterValues { it.id != target.id }.keys.filter { it.isFile }
        if (todo.isNotEmpty()) confirm(todo, target, routes)
    }

    /** Files of different kinds have no format in common, so one kind goes first. */
    private fun chooseKind(kinds: List<Pair<Int, List<File>>>) {
        val names = kinds.map { (title, files) -> activity.resources.getQuantityString(title, files.size, files.size) }
        AlertDialog.Builder(activity)
            .setTitle(R.string.convert_which)
            .setItems(names.toTypedArray()) { _, which -> start(kinds[which].second) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    fun start(files: List<File>) {
        pending = null
        val registry = Registry.get(activity)
        val known = files.filter { it.isFile }.associateWith { registry.formatOf(it) }
        val unknown = known.filterValues { it == null }.keys
        val sources = known.filterValues { it != null }.mapValues { it.value!! }
        if (unknown.isNotEmpty()) {
            toast(activity.getString(R.string.convert_unknown, unknown.joinToString { it.name }))
        }
        if (sources.isEmpty()) return

        val targets = Planner(registry).commonTargets(sources.values.toList())
        if (targets.isEmpty()) {
            val kinds = KINDS.map { (title, fits) -> title to sources.filterValues(fits) }
                .filter { (_, some) -> some.isNotEmpty() && Planner(registry).commonTargets(some.values.toList()).isNotEmpty() }
            if (kinds.isEmpty()) {
                val old = sources.values.any { f -> ArchiveOps.formatOf(f.id)?.let { !ArchiveOps.canUse(it) } == true }
                val video = !MediaOps.CAN_MAKE_VIDEO && sources.values.any { it.kind == "video" }
                return toast(activity.getString(if (old) R.string.archive_needs_android else if (video) R.string.video_needs_android else R.string.convert_none))
            }
            return chooseKind(kinds.map { (title, some) -> title to some.keys.toList() })
        }

        val labels = targets.map { (format, routes) ->
            val locked = routes.flatMap { it.lockedBy(registry) }.distinct()
            when {
                locked.any { registry.plugins[it]?.fits == false } ->
                    "${format.name}  ·  " + activity.getString(R.string.convert_needs_android, androidName(registry.plugins.getValue(locked.first()).minApi))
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
                    if (registry.plugins[locked.first()]?.let { it.released && it.fits } == true) pending = Pending(sources, format.id)
                    PluginSheet(activity).show(locked.first())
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
        // A PDF keeps the JPEG as it is, so it neither grows nor "improves".
        if (target.id != "pdf" && sources.any { it.lossy } && !target.lossy) add(R.string.warn_no_gain)
        else if (routes.any { it.lossy }) add(R.string.warn_lossy)
        if (target.id in OPAQUE && sources.any { it.id in MAY_HAVE_ALPHA }) add(R.string.warn_transparency)
        if (sources.any { it.id in ANIMATED } && target.id != "gif-anim") add(R.string.warn_animation)
        if (routes.any { r -> r.edges.any { it.from == "pdf" && it.note?.contains("per page") == true } }) add(R.string.warn_many)
    }

    private fun pluginName(id: String) = Plugins.displayName(id)

    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_LONG).show()

    private companion object {
        /** What a mixed selection can hold, for [chooseKind]. */
        val KINDS = listOf<Pair<Int, (Format) -> Boolean>>(
            R.plurals.folders_images to { it.kind == "image" },
            R.plurals.folders_pdfs to { it.id == "pdf" },
            R.plurals.folders_audio to { it.kind == "audio" },
            R.plurals.folders_videos to { it.kind == "video" },
            R.plurals.folders_archives to { it.kind == "archive" },
        )

        val OPAQUE = setOf("jpg", "heic", "avif")
        val MAY_HAVE_ALPHA = setOf("png", "webp", "gif", "ico", "tiff", "bmp", "heic", "avif", "svg")
        val ANIMATED = setOf("gif")
    }
}
