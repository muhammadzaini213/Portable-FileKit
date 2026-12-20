package id.filekit.app

import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import id.filekit.app.core.Language
import id.filekit.app.core.Prefs
import id.filekit.app.core.ThemeMode
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.cardBackground
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.sectionLabel
import id.filekit.app.ui.topBar

/** Language, theme, plugins, privacy and about. Changing a choice applies it at once. */
class SettingsActivity : BaseActivity() {

    private lateinit var prefs: Prefs

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(24))

            addView(sectionLabel(getString(R.string.settings_language)))
            addView(choiceCard(
                listOf(
                    Language.SYSTEM to R.string.follow_system,
                    Language.ENGLISH to R.string.language_en,
                    Language.INDONESIAN to R.string.language_id,
                ),
                selected = prefs.language,
            ) { prefs.language = it; recreate() })

            addView(sectionLabel(getString(R.string.settings_theme)))
            addView(choiceCard(
                listOf(
                    ThemeMode.SYSTEM to R.string.follow_system,
                    ThemeMode.LIGHT to R.string.theme_light,
                    ThemeMode.DARK to R.string.theme_dark,
                ),
                selected = prefs.theme,
            ) { prefs.theme = it; recreate() })

            addView(sectionLabel(getString(R.string.plugins)))
            addView(pluginsCard())

            addView(sectionLabel(getString(R.string.settings_privacy)))
            addView(dataCard())

            addView(sectionLabel(getString(R.string.settings_about)))
            addView(aboutCard())
        }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(getString(R.string.settings), wordmark = false) { finish() })
            addView(ScrollView(context).apply { addView(content) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    private fun <T> choiceCard(options: List<Pair<T, Int>>, selected: T, onPick: (T) -> Unit) =
        RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            background = cardBackground()
            setPadding(dp(8), dp(4), dp(8), dp(4))
            options.forEach { (value, label) ->
                addView(RadioButton(context).apply {
                    id = android.view.View.generateViewId()
                    text = getString(label)
                    textSize = 16f
                    setTextColor(color(R.color.text))
                    buttonTintList = ColorStateList.valueOf(color(R.color.accent_text))
                    minHeight = dp(48)
                    isChecked = value == selected
                    setOnClickListener { if (value != selected) onPick(value) }
                })
            }
        }

    private var pluginsSummary: TextView? = null
    private var dataSummary: TextView? = null

    override fun onResume() {
        super.onResume()
        showDataUsage()
        id.filekit.app.core.convert.Registry.refresh(this)
        val count = id.filekit.app.core.convert.Registry.get(this).installed.size
        pluginsSummary?.text = resources.getQuantityString(R.plurals.plugins_installed, count, count)
    }

    private fun showDataUsage() {
        val u = id.filekit.app.core.AppData.usage(this)
        dataSummary?.text = getString(
            R.string.clear_data_summary,
            resources.getQuantityString(R.plurals.clear_data_history, u.historyEntries, u.historyEntries),
            resources.getQuantityString(R.plurals.clear_data_trash, u.trashItems, u.trashItems,
                android.text.format.Formatter.formatShortFileSize(this, u.trashBytes)),
            android.text.format.Formatter.formatShortFileSize(this, u.tempBytes),
        )
    }

    /** Settings → Privacy → Clear all FileKit data (#31). */
    private fun dataCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBackground()
        setPadding(dp(16), dp(14), dp(16), dp(14))
        isClickable = true
        isFocusable = true
        setOnClickListener { confirmClearData() }
        addView(TextView(context).apply {
            text = getString(R.string.clear_data)
            textSize = 16f
            setTextColor(color(R.color.error))
        })
        addView(TextView(context).apply {
            textSize = 14f
            setTextColor(color(R.color.muted))
            setPadding(0, dp(4), 0, 0)
            dataSummary = this
        })
    }

    private fun confirmClearData() {
        if (id.filekit.app.core.jobs.JobEngine.snapshot().isNotEmpty()) {
            android.widget.Toast.makeText(this, R.string.clear_data_busy, android.widget.Toast.LENGTH_LONG).show()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle(R.string.clear_data_title)
            .setMessage(R.string.clear_data_message)
            .setPositiveButton(R.string.clear_data_confirm) { _, _ ->
                val ok = id.filekit.app.core.AppData.clearAll(this)
                android.widget.Toast.makeText(this, if (ok) R.string.clear_data_done else R.string.clear_data_busy,
                    android.widget.Toast.LENGTH_LONG).show()
                showDataUsage()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pluginsCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBackground()
        setPadding(dp(16), dp(14), dp(16), dp(14))
        isClickable = true
        isFocusable = true
        setOnClickListener { startActivity(android.content.Intent(context, PluginsActivity::class.java)) }
        addView(TextView(context).apply {
            text = getString(R.string.plugins_manage)
            textSize = 16f
            setTextColor(color(R.color.text))
        })
        addView(TextView(context).apply {
            textSize = 14f
            setTextColor(color(R.color.muted))
            setPadding(0, dp(4), 0, 0)
            pluginsSummary = this
        })
    }

    private fun aboutCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBackground()
        setPadding(dp(16), dp(14), dp(16), dp(14))
        addView(TextView(context).apply {
            text = getString(R.string.about_version, versionText())
            textSize = 16f
            setTextColor(color(R.color.text))
        })
        addView(TextView(context).apply {
            text = getString(R.string.about_offline)
            textSize = 14f
            setTextColor(color(R.color.muted))
            setPadding(0, dp(4), 0, 0)
        })
    }

    /** "0.2.0+2": versionName + versionCode, the same as VERSION. */
    @Suppress("DEPRECATION")
    private fun versionText(): String {
        val info = packageManager.getPackageInfo(packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
        return "${info.versionName}+$code"
    }
}
