package id.filekit.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import id.filekit.app.core.FileRepository
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.FileListAdapter
import id.filekit.app.ui.cardBackground
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.iconButton
import id.filekit.app.ui.topBar
import java.io.File

/**
 * Folder browser. UI is built in code with framework views only, so the APK
 * needs nothing but android.jar and the Kotlin stdlib.
 */
class MainActivity : BaseActivity() {

    private val repository = FileRepository()
    private val root: File = Environment.getExternalStorageDirectory()
    private var current: File = root

    private lateinit var adapter: FileListAdapter
    private lateinit var pathView: TextView
    private lateinit var emptyView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getString(KEY_PATH)?.let { current = File(it) }
    }

    override fun onResume() {
        super.onResume()
        // Re-check on every resume: the user may come back from the system settings screen.
        if (hasStorageAccess()) showBrowser() else showPermissionScreen()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_PATH, current.absolutePath)
    }

    @Deprecated("Framework Activity back handling")
    override fun onBackPressed() {
        val parent = repository.parentOf(current, root)
        if (parent != null && ::adapter.isInitialized) open(parent) else super.onBackPressed()
    }

    private fun appBar() = topBar(getString(R.string.app_name), wordmark = true).apply {
        addView(iconButton(R.drawable.ic_settings, getString(R.string.settings)) {
            startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
        })
    }

    // --- Browser ---------------------------------------------------------------

    private fun showBrowser() {
        adapter = FileListAdapter(this)
        pathView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(color(R.color.accent_text))
            setSingleLine()
            ellipsize = TextUtils.TruncateAt.START
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(color(R.color.panel))
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), color(R.color.border))
            }
        }
        emptyView = TextView(this).apply {
            text = getString(R.string.empty_folder)
            gravity = Gravity.CENTER
            setTextColor(color(R.color.muted))
            setPadding(0, dp(48), 0, 0)
        }
        val list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            emptyView = this@MainActivity.emptyView
            divider = null
            background = cardBackground()
            clipToOutline = true
            setOnItemClickListener { _, _, position, _ ->
                val entry = this@MainActivity.adapter.getItem(position)
                if (entry.isDirectory) open(File(entry.path))
                // TODO(#7): open/preview files, long-press menu (copy, move, compress, convert)
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(appBar())
            addView(pathView, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(dp(16), 0, dp(16), dp(12)) })
            addView(emptyView)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                setMargins(dp(16), 0, dp(16), dp(16))
            })
        })
        open(current)
    }

    private fun open(dir: File) {
        current = dir
        pathView.text = dir.absolutePath
        // Small folders are fine on the main thread for now; the job engine (#6)
        // moves heavier work to the background.
        adapter.submit(repository.list(dir))
    }

    // --- Permission ------------------------------------------------------------

    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
        } else {
            requestPermissions(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ),
                REQUEST_STORAGE,
            )
        }
    }

    private fun showPermissionScreen() {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            addView(TextView(context).apply {
                text = getString(R.string.permission_needed)
                gravity = Gravity.CENTER
                textSize = 16f
                setTextColor(color(R.color.text))
                setPadding(0, 0, 0, dp(20))
            })
            addView(primaryButton(getString(R.string.grant_access)) { requestStorageAccess() })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(appBar())
            addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    private fun primaryButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(color(R.color.on_accent))
        stateListAnimator = null
        background = GradientDrawable().apply {
            setColor(color(R.color.accent))
            cornerRadius = dp(10).toFloat()
        }
        setPadding(dp(20), dp(12), dp(20), dp(12))
        setOnClickListener { onClick() }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == REQUEST_STORAGE && hasStorageAccess()) showBrowser()
    }

    private companion object {
        const val KEY_PATH = "current_path"
        const val REQUEST_STORAGE = 1
    }
}
