package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.plugins.PluginInstaller
import id.filekit.app.core.plugins.Plugins
import id.filekit.app.core.viewer.Viewer

/**
 * The sheet a locked conversion opens (spec/PLUGINS.md#ux): what the plugin adds, its size,
 * and three ways to get it. FileKit itself never goes online: "Download" hands the link to
 * the browser. After the install, coming back to FileKit continues the pending conversion.
 */
class PluginSheet(private val activity: Activity) {

    fun show(pluginId: String) {
        val ctx = activity
        val info = Registry.get(ctx).plugins[pluginId] ?: return
        val name = Plugins.displayName(pluginId)
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ctx.dp(24), ctx.dp(8), ctx.dp(24), 0)
            addView(text(description(pluginId), 15f, R.color.text))
            addView(text(ctx.getString(if (pluginId == TRANSFER) R.string.plugin_facts_transfer else R.string.plugin_facts, info.sizeMb), 13f, R.color.muted).apply {
                setPadding(0, ctx.dp(10), 0, 0)
            })
        }
        val builder = AlertDialog.Builder(ctx)
            .setTitle(ctx.getString(R.string.plugin_sheet_title, name))
            .setView(body)
        if (!info.released) {
            body.addView(text(ctx.getString(R.string.plugin_coming, comingLabel(info.version)), 14f, R.color.accent_text).apply {
                setPadding(0, ctx.dp(14), 0, 0)
            })
            builder.setPositiveButton(android.R.string.ok, null).show()
            return
        }
        if (!info.fits) {
            body.addView(text(ctx.getString(R.string.needs_android, androidName(info.minApi)), 14f, R.color.accent_text).apply {
                setPadding(0, ctx.dp(14), 0, 0)
            })
            builder.setPositiveButton(android.R.string.ok, null).show()
            return
        }
        lateinit var dialog: AlertDialog
        val url = Plugins.downloadUrl(info.apk)
        body.addView(action(ctx.getString(R.string.plugin_download)) { dialog.dismiss(); openBrowser(url, comeBack(pluginId)) })
        body.addView(action(ctx.getString(R.string.plugin_install_file)) { dialog.dismiss(); PluginInstaller.pick(activity) })
        body.addView(action(ctx.getString(R.string.plugin_show_qr)) { dialog.dismiss(); showQr(url) })
        body.addView(text(ctx.getString(comeBack(pluginId)), 13f, R.color.muted).apply {
            setPadding(0, ctx.dp(12), 0, 0)
        })
        dialog = builder.setNegativeButton(R.string.plugin_not_now, null).show()
    }

    /** Nothing waits for the Viewer or Transfer, unlike a conversion. */
    private fun comeBack(id: String) = when (id) {
        Viewer.PLUGIN -> R.string.plugin_come_back_viewer
        TRANSFER -> R.string.plugin_come_back_transfer
        else -> R.string.plugin_come_back
    }

    private fun showQr(url: String) {
        val ctx = activity
        val image = ImageView(ctx).apply {
            setImageBitmap(qrBitmap(url, ctx.dp(240)))
            adjustViewBounds = true
            contentDescription = url
        }
        val body = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ctx.dp(24), ctx.dp(8), ctx.dp(24), 0)
            addView(image, LinearLayout.LayoutParams(ctx.dp(240), ctx.dp(240)))
            addView(text(ctx.getString(R.string.plugin_qr_hint), 13f, R.color.muted).apply {
                setPadding(0, ctx.dp(12), 0, 0)
            })
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.plugin_qr_title)
            .setView(body)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun openBrowser(url: String, then: Int) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            Toast.makeText(activity, then, Toast.LENGTH_LONG).show()
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.plugin_no_browser, Toast.LENGTH_LONG).show()
        }
    }

    private fun description(id: String) = activity.getString(
        when (id) {
            "media" -> R.string.plugin_desc_media
            "office" -> R.string.plugin_desc_office
            "ocr" -> R.string.plugin_desc_ocr
            "viewer" -> R.string.plugin_desc_viewer
            TRANSFER -> R.string.plugin_desc_transfer
            else -> R.string.plugin_desc_other
        },
    )

    private fun comingLabel(version: String) =
        if (version.startsWith("after", ignoreCase = true)) activity.getString(R.string.after_v1).replaceFirstChar { it.lowercase() } else version

    private fun text(value: String, size: Float, colorRes: Int) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(activity.color(colorRes))
    }

    private fun action(label: String, onClick: () -> Unit) = TextView(activity).apply {
        text = label
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(activity.color(R.color.text))
        gravity = Gravity.CENTER_VERTICAL
        minHeight = activity.dp(48)
        setPadding(activity.dp(16), 0, activity.dp(16), 0)
        background = activity.rounded(activity.color(R.color.panel), 12, activity.color(R.color.border))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = activity.dp(10) }
    }

    companion object {
        const val TRANSFER = "transfer"

        /** Black on white with a four-module quiet zone, scaled to whole pixels per module. */
        fun qrBitmap(text: String, sizePx: Int): Bitmap {
            val m = id.filekit.app.core.codes.Codes.modules(text, id.filekit.app.core.codes.CodeFormat.QR)
            val scale = id.filekit.app.core.codes.Codes.scale(m, sizePx)
            val px = m.width * scale
            val pixels = id.filekit.app.core.codes.Codes.pixels(m, scale, Color.BLACK, Color.WHITE)
            return Bitmap.createBitmap(pixels, px, px, Bitmap.Config.ARGB_8888)
        }
    }
}
