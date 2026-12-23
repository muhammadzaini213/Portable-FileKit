package id.filekit.app

import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.core.convert.PluginInfo
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.formatSize
import id.filekit.app.core.plugins.InstalledPlugin
import id.filekit.app.core.plugins.PluginInstaller
import id.filekit.app.core.plugins.Plugins
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.PluginSheet
import id.filekit.app.ui.androidName
import id.filekit.app.ui.cardBackground
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.rounded
import id.filekit.app.ui.sectionLabel
import id.filekit.app.ui.topBar

/**
 * Settings → Plugins (spec/PLUGINS.md#managing-plugins): every plugin FileKit knows, with its
 * status, and Get / Remove / Check for updates. Removing goes through Android's own
 * uninstall screen; FileKit cannot remove apps by itself.
 */
class PluginsActivity : BaseActivity() {

    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(24))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(getString(R.string.plugins), wordmark = false) { finish() })
            addView(ScrollView(context).apply { addView(list) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    private var watcher: android.content.BroadcastReceiver? = null

    override fun onResume() {
        super.onResume()
        Registry.refresh(this)
        render()
        watcher = Plugins.watch(this) { Registry.refresh(this); render() }
    }

    override fun onPause() {
        Plugins.unwatch(this, watcher)
        watcher = null
        super.onPause()
    }

    private fun render() {
        val registry = Registry.get(this)
        list.removeAllViews()
        list.addView(TextView(this).apply {
            text = getString(R.string.plugins_note)
            textSize = 14f
            setTextColor(color(R.color.muted))
            setPadding(dp(4), dp(8), dp(4), 0)
        })
        list.addView(sectionLabel(getString(R.string.plugins)))
        registry.plugins.values.forEach { info -> list.addView(card(info, registry.installed[info.id])) }

        val installed = registry.installed.values.toList()
        if (installed.isNotEmpty()) {
            list.addView(button(getString(R.string.plugin_check_updates), primary = false) { open(Plugins.RELEASES_URL) }
                .apply { (layoutParams as LinearLayout.LayoutParams).topMargin = dp(16) })
            list.addView(button(getString(R.string.plugin_remove_all), primary = false) { confirmRemoveAll(installed) })
        }
    }

    private fun card(info: PluginInfo, installed: InstalledPlugin?) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBackground()
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = dp(12) }

        addView(TextView(context).apply {
            text = getString(R.string.plugin_sheet_title, Plugins.displayName(info.id))
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(R.color.text))
        })
        addView(TextView(context).apply {
            text = status(info, installed)
            textSize = 14f
            setTextColor(color(if (installed != null && !installed.compatible) R.color.accent_text else R.color.muted))
            setPadding(0, dp(4), 0, 0)
        })
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        when {
            installed != null -> {
                if (!installed.compatible) row.addView(button(getString(R.string.plugin_get), primary = true) { PluginSheet(this@PluginsActivity).show(info.id) })
                row.addView(button(getString(R.string.plugin_remove), primary = false) { uninstall(installed.packageName) })
            }
            info.released && info.fits -> row.addView(button(getString(R.string.plugin_get), primary = true) { PluginSheet(this@PluginsActivity).show(info.id) })
        }
        if (row.childCount > 0) addView(row)
    }

    private fun status(info: PluginInfo, installed: InstalledPlugin?): String = when {
        installed == null && !info.released -> getString(R.string.plugin_status_coming,
            if (info.version.startsWith("after", true)) getString(R.string.after_v1).replaceFirstChar { it.lowercase() } else info.version)
        !info.fits -> getString(R.string.needs_android, androidName(info.minApi))
        installed == null -> getString(R.string.plugin_status_missing, info.sizeMb)
        !installed.compatible -> getString(R.string.plugin_status_update, installed.versionName)
        else -> getString(R.string.plugin_status_installed, installed.versionName,
            formatSize(installed.apkBytes))
    }

    private fun confirmRemoveAll(installed: List<InstalledPlugin>) {
        AlertDialog.Builder(this)
            .setTitle(R.string.plugin_remove_all)
            .setMessage(R.string.plugin_remove_all_message)
            .setPositiveButton(R.string.plugin_remove) { _, _ -> installed.forEach { uninstall(it.packageName) } }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun uninstall(pkg: String) {
        @Suppress("DEPRECATION")
        startActivity(Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:$pkg")))
    }

    private fun open(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, R.string.plugin_no_browser, Toast.LENGTH_LONG).show()
        }
    }

    private fun button(label: String, primary: Boolean, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(44)
        setPadding(dp(18), 0, dp(18), 0)
        setTextColor(color(if (primary) R.color.on_accent else R.color.text))
        background = if (primary) rounded(color(R.color.accent), 22) else rounded(color(R.color.panel), 22, color(R.color.border))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = dp(8); topMargin = dp(8) }
    }

    @Deprecated("Activity result API needs AndroidX; this app has no dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (!PluginInstaller.onActivityResult(this, requestCode, resultCode, data)) {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
        }
    }
}
