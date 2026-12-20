package id.filekit.app.ui

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.os.LocaleList
import id.filekit.app.core.Language
import id.filekit.app.core.Prefs
import id.filekit.app.core.ThemeMode
import java.util.Locale

/**
 * Applies the in-app language and theme before any resource is read, by
 * overriding the configuration of the base context. Every screen extends this.
 */
abstract class BaseActivity : Activity() {

    private var appliedLanguage: Language? = null
    private var appliedTheme: ThemeMode? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = Prefs(this)
        appliedLanguage = prefs.language
        appliedTheme = prefs.theme
    }

    override fun onResume() {
        super.onResume()
        // A setting changed on another screen: rebuild this one with the new resources.
        val prefs = Prefs(this)
        if (prefs.language != appliedLanguage || prefs.theme != appliedTheme) recreate()
    }

    companion object {
        fun wrap(base: Context): Context {
            val prefs = Prefs(base)
            val config = Configuration(base.resources.configuration)

            prefs.language.tag?.let { tag ->
                val locale = Locale.forLanguageTag(tag)
                Locale.setDefault(locale)
                config.setLocales(LocaleList(locale))
            }

            val night = when (prefs.theme) {
                ThemeMode.LIGHT -> Configuration.UI_MODE_NIGHT_NO
                ThemeMode.DARK -> Configuration.UI_MODE_NIGHT_YES
                ThemeMode.SYSTEM -> null
            }
            if (night != null) {
                config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
            }
            return base.createConfigurationContext(config)
        }
    }
}
