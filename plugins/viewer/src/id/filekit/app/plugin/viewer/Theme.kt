package id.filekit.app.plugin.viewer

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.view.ContextThemeWrapper
import android.widget.Toast
import id.filekit.plugin.Protocol
import java.util.Locale

// What both screens of the plugin share.

@Suppress("DEPRECATION")
internal fun Context.tint(id: Int): Int = if (Build.VERSION.SDK_INT >= 23) getColor(id) else resources.getColor(id)

internal val Context.isDark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

/** FileKit's language and theme are settings of the app, so they come with the intent. */
internal fun Activity.themed(): Context {
    val config = Configuration(resources.configuration)
    intent.getStringExtra(Protocol.EXTRA_LANGUAGE)?.let { config.setLocale(Locale.forLanguageTag(it)) }
    val night = when (intent.getStringExtra(Protocol.EXTRA_THEME)) {
        "light" -> Configuration.UI_MODE_NIGHT_NO
        "dark" -> Configuration.UI_MODE_NIGHT_YES
        else -> config.uiMode and Configuration.UI_MODE_NIGHT_MASK
    }
    config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
    return ContextThemeWrapper(createConfigurationContext(config), R.style.Theme_Viewer)
}

internal fun Activity.paintWindow(ui: Context) {
    window.setBackgroundDrawable(ColorDrawable(ui.tint(R.color.bg)))
    // Dark icons on a light bar came with Android 6 (above) and 8 (below).
    window.statusBarColor = if (ui.isDark || Build.VERSION.SDK_INT >= 23) ui.tint(R.color.bg) else Color.BLACK
    window.navigationBarColor = if (ui.isDark || Build.VERSION.SDK_INT >= 26) ui.tint(R.color.bg) else Color.BLACK
}

internal fun Activity.nameOf(uri: Uri): String = runCatching {
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }
}.getOrNull() ?: uri.lastPathSegment.orEmpty()

internal fun Activity.openWith(ui: Context, uri: Uri, type: String) {
    val view = Intent(Intent.ACTION_VIEW)
        .setDataAndType(uri, type)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try {
        startActivity(Intent.createChooser(view, ui.getString(R.string.open_with))
            // FileKit would only come back here.
            .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName("id.filekit.app", "id.filekit.app.OpenActivity"))))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(this, ui.getString(R.string.no_app), Toast.LENGTH_LONG).show()
    }
}
