package id.filekit.app.core.plugins

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import id.filekit.plugin.Protocol
import org.xmlpull.v1.XmlPullParser
import java.io.File

/** A plugin APK found on the device. [id] is the package name after "id.filekit.app.plugin.". */
data class InstalledPlugin(
    val id: String,
    val packageName: String,
    val component: ComponentName,
    val versionName: String,
    val versionCode: Long,
    val api: Int,
    /** "from>to" edges this plugin version can run. */
    val converters: Set<String>,
    val apkBytes: Long,
) {
    val compatible get() = api == Protocol.API
}

/**
 * Finds plugins (spec/PLUGINS.md#discovery-and-versions): services for the plugin action in a
 * package named id.filekit.app.plugin.*, protected by the plugin permission and signed with the
 * same key as FileKit. Anything else is ignored, so no other app can receive FileKit's files.
 */
object Plugins {

    /** "media" → "Media", "ocr" → "OCR": the name used in "needs the Media plugin". */
    fun displayName(id: String) = if (id.length <= 3) id.uppercase() else id.replaceFirstChar { it.uppercase() }

    /** Release asset URL of a plugin APK (spec/PLUGINS.md#release-assets). */
    fun downloadUrl(apk: String) = "https://github.com/muhammadzaini213/Portable-FileKit/releases/latest/download/$apk"

    const val RELEASES_URL = "https://github.com/muhammadzaini213/Portable-FileKit/releases/latest"

    /**
     * Calls [onChange] on the main thread when a plugin is installed, updated or removed.
     * Android's install screen closes before the package is registered, so a resume alone
     * can come too early. Register in onResume, [unwatch] in onPause.
     */
    fun watch(context: Context, onChange: () -> Unit): android.content.BroadcastReceiver {
        val receiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, intent: android.content.Intent) {
                val pkg = intent.data?.schemeSpecificPart ?: return
                if (pkg.startsWith(Protocol.PACKAGE_PREFIX)) onChange()
            }
        }
        val filter = android.content.IntentFilter().apply {
            addAction(android.content.Intent.ACTION_PACKAGE_ADDED)
            addAction(android.content.Intent.ACTION_PACKAGE_REPLACED)
            addAction(android.content.Intent.ACTION_PACKAGE_REMOVED)
            addDataScheme("package")
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else context.registerReceiver(receiver, filter)
        return receiver
    }

    fun unwatch(context: Context, receiver: android.content.BroadcastReceiver?) {
        if (receiver != null) runCatching { context.unregisterReceiver(receiver) }
    }

    fun scan(context: Context): List<InstalledPlugin> {
        val pm = context.packageManager
        val services = pm.queryIntentServices(Intent(Protocol.ACTION), PackageManager.GET_META_DATA)
        return services.mapNotNull { resolve ->
            val info = resolve.serviceInfo ?: return@mapNotNull null
            val pkg = info.packageName
            if (!pkg.startsWith(Protocol.PACKAGE_PREFIX)) return@mapNotNull null
            if (info.permission != Protocol.PERMISSION) return@mapNotNull null
            if (pm.checkSignatures(context.packageName, pkg) != PackageManager.SIGNATURE_MATCH) return@mapNotNull null
            runCatching {
                val pkgInfo = pm.getPackageInfo(pkg, 0)
                val meta = info.metaData
                InstalledPlugin(
                    id = pkg.removePrefix(Protocol.PACKAGE_PREFIX),
                    packageName = pkg,
                    component = ComponentName(pkg, info.name),
                    versionName = pkgInfo.versionName.orEmpty(),
                    versionCode = if (Build.VERSION.SDK_INT >= 28) pkgInfo.longVersionCode else {
                        @Suppress("DEPRECATION") pkgInfo.versionCode.toLong()
                    },
                    api = meta?.getInt(Protocol.META_API, 0) ?: 0,
                    converters = converters(context, pkg, meta?.getInt(Protocol.META_CONVERTERS, 0) ?: 0),
                    apkBytes = info.applicationInfo?.sourceDir?.let { File(it).length() } ?: 0L,
                )
            }.getOrNull()
        }.distinctBy { it.id }.sortedBy { it.id }
    }

    /** Reads `<edge from="…" to="…"/>` entries from the plugin's converters XML. */
    private fun converters(context: Context, pkg: String, xmlRes: Int): Set<String> {
        if (xmlRes == 0) return emptySet()
        val res = context.packageManager.getResourcesForApplication(pkg)
        val parser = res.getXml(xmlRes)
        val edges = mutableSetOf<String>()
        try {
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name == "edge") {
                    val from = parser.getAttributeValue(null, "from") ?: continue
                    val to = parser.getAttributeValue(null, "to") ?: continue
                    edges += Protocol.edge(from, to)
                }
            }
        } finally {
            parser.close()
        }
        return edges
    }
}
