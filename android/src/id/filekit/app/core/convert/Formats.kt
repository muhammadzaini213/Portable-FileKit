package id.filekit.app.core.convert

import android.content.Context
import android.os.Build
import id.filekit.app.core.convert.image.HeifWriter
import id.filekit.app.core.plugins.InstalledPlugin
import id.filekit.app.core.plugins.Plugins
import id.filekit.plugin.Protocol
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One file format from spec/formats.json. [lossy] is about encoding into it. */
data class Format(
    val id: String,
    val kind: String,
    val name: String,
    val extensions: List<String>,
    val mime: List<String>,
    /** Encoding into this format loses quality (JPG, WEBP, GIF …), whether or not we can encode it here. */
    val lossy: Boolean = false,
)

/**
 * A usable step in the graph. [plugin] set and not installed = locked: shown, not runnable.
 * Decode/encode of a format become edges to/from its kind's hub ("hub:bitmap").
 */
data class Edge(
    val from: String,
    val to: String,
    val engine: String,
    val lossy: Boolean,
    val cost: Int,
    val plugin: String? = null,
    val note: String? = null,
) {
    val weight get() = 1000 * (if (lossy) 1 else 0) + cost
}

/** A plugin from formats.json: [apk] is its release asset name, empty until it is published. */
data class PluginInfo(val id: String, val sizeMb: Int, val version: String, val apk: String = "", val minApi: Int = 0) {
    /** This Android is new enough for the plugin. */
    val fits get() = Build.VERSION.SDK_INT >= minApi
    val released get() = apk.isNotEmpty()
}

/**
 * The format registry for this device: formats, and the edges whose platform is Android,
 * whose minimum API is met, and whose engine this build implements. Engines that arrive in
 * a later version are left out entirely; edges that need a missing plugin stay, locked.
 */
class Registry(
    val formats: Map<String, Format>,
    val edges: List<Edge>,
    val plugins: Map<String, PluginInfo>,
    /** Plugins found on the device, by plugin id (compatible or not). */
    val installed: Map<String, InstalledPlugin> = emptyMap(),
) {
    /** Edges each compatible installed plugin can run, as "from>to". */
    private val pluginEdges: Map<String, Set<String>> =
        installed.values.filter { it.compatible }.associate { it.id to it.converters }

    /** First declared wins: ".gif" is the still image, not "gif-anim" (a video-kind format that also uses .gif). */
    private val byExtension: Map<String, Format> = LinkedHashMap<String, Format>().apply {
        formats.values.forEach { f -> f.extensions.forEach { getOrPut(it.lowercase()) { f } } }
    }

    /** Format of a file by extension; longest match first, so "a.tar.gz" is tar.gz, not gz. */
    fun formatOf(file: File): Format? {
        val name = file.name.lowercase()
        return byExtension.keys
            .filter { name.endsWith(".$it") }
            .maxByOrNull { it.length }
            ?.let(byExtension::get)
    }

    /** A plugin edge is open only when a compatible installed plugin lists it. */
    fun isLocked(edge: Edge) =
        edge.plugin != null && Protocol.edge(edge.from, edge.to) !in pluginEdges[edge.plugin].orEmpty()

    fun withPlugins(found: List<InstalledPlugin>) = Registry(formats, edges, plugins, found.associateBy { it.id })

    companion object {
        /** Engines this build can run. Grows with each milestone. */
        val IMPLEMENTED_ENGINES = setOf("image", "pdf-writer", "pdf-renderer", "zip", "commons-compress", "mediacodec", "pcm-writer", "heif")

        /** Steps with a screen of their own (options of the edge): Convert cannot run them and does not offer them. */
        private val TOOLS = setOf("frames", "slideshow")

        @Volatile private var base: Registry? = null
        @Volatile private var cached: Registry? = null

        fun get(context: Context): Registry = cached ?: synchronized(this) {
            cached ?: base(context).withPlugins(Plugins.scan(context)).also { cached = it }
        }

        /**
         * Rescans plugins (on start and every resume). Returns true when the set of plugins,
         * their versions or their converters changed, so the graph was rebuilt.
         */
        fun refresh(context: Context): Boolean = synchronized(this) {
            val found = Plugins.scan(context)
            val old = cached
            if (old != null && old.installed.values.sortedBy { it.id } == found.sortedBy { it.id }) return false
            cached = base(context).withPlugins(found)
            old != null
        }

        private fun base(context: Context): Registry = base
            ?: context.assets.open("formats.json").bufferedReader().use { parse(it.readText()) }
                // HEIC and AVIF writing depend on the encoders this phone has.
                .let { r -> Registry(r.formats, r.edges.filter { it.engine != "heif" || HeifWriter.canWrite(it.to) }, r.plugins) }
                .also { base = it }

        fun parse(json: String, sdk: Int = Build.VERSION.SDK_INT): Registry {
            val root = JSONObject(json)
            val hubs = root.getJSONObject("hubs")
            val formats = linkedMapOf<String, Format>()
            val edges = mutableListOf<Edge>()

            fun usable(o: JSONObject): Boolean {
                val platforms = o.optJSONArray("platforms")?.strings() ?: emptyList()
                // A plugin brings its own engine; it stays in the graph, locked until installed.
                return "android" in platforms &&
                    sdk >= o.optInt("androidMinApi", 0) &&
                    (o.optString("engine") in IMPLEMENTED_ENGINES || o.optString("plugin").isNotEmpty())
            }

            val list = root.getJSONArray("formats")
            for (i in 0 until list.length()) {
                val f = list.getJSONObject(i)
                val format = Format(
                    id = f.getString("id"),
                    kind = f.getString("kind"),
                    name = f.getString("name"),
                    extensions = f.getJSONArray("extensions").strings(),
                    mime = f.optJSONArray("mime")?.strings() ?: emptyList(),
                    lossy = f.optJSONObject("encode")?.optBoolean("lossy") ?: false,
                )
                formats[format.id] = format
                val hub = hubs.optString(format.kind).ifEmpty { null } ?: continue
                f.optJSONObject("decode")?.takeIf(::usable)?.let { d ->
                    edges += Edge(format.id, hub, d.getString("engine"), false, 1, d.optString("plugin").ifEmpty { null })
                }
                f.optJSONObject("encode")?.takeIf(::usable)?.let { e ->
                    edges += Edge(hub, format.id, e.getString("engine"), e.optBoolean("lossy"), 1, e.optString("plugin").ifEmpty { null })
                }
            }

            val extra = root.getJSONArray("edges")
            for (i in 0 until extra.length()) {
                val e = extra.getJSONObject(i)
                if (!usable(e) || e.optString("options") in TOOLS) continue
                edges += Edge(
                    from = e.getString("from"),
                    to = e.getString("to"),
                    engine = e.getString("engine"),
                    lossy = e.optBoolean("lossy"),
                    cost = e.optInt("cost", 1),
                    plugin = e.optString("plugin").ifEmpty { null },
                    note = e.optString("note").ifEmpty { null },
                )
            }

            val plugins = root.optJSONObject("plugins")?.let { p ->
                p.keys().asSequence().associateWith { id ->
                    val o = p.getJSONObject(id)
                    PluginInfo(id, o.optInt("sizeMB"), o.optString("version"), o.optString("apk"), o.optInt("androidMinApi"))
                }
            } ?: emptyMap()
            return Registry(formats, edges, plugins)
        }

        private fun JSONArray.strings() = List(length()) { getString(it) }
    }
}
