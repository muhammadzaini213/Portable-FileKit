package id.filekit.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import id.filekit.app.core.FileRepository
import id.filekit.app.ui.FileListAdapter
import java.io.File

/**
 * Single screen file browser. UI is built in code with framework views only,
 * so the APK needs nothing but android.jar and the Kotlin stdlib.
 */
class MainActivity : Activity() {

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
        // Re-check on every resume: the user may come back from the settings screen.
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

    // --- Browser ---------------------------------------------------------------

    private fun showBrowser() {
        adapter = FileListAdapter(this)
        pathView = TextView(this).apply {
            textSize = 13f
            setPadding(dp(16), dp(8), dp(16), dp(8))
            setTextColor(getColor(R.color.gold))
            setBackgroundColor(getColor(R.color.panel))
        }
        emptyView = TextView(this).apply {
            text = getString(R.string.empty_folder)
            gravity = Gravity.CENTER
            setPadding(0, dp(48), 0, 0)
        }
        val list = ListView(this).apply {
            adapter = this@MainActivity.adapter
            emptyView = this@MainActivity.emptyView
            setOnItemClickListener { _, _, position, _ ->
                val entry = this@MainActivity.adapter.getItem(position)
                if (entry.isDirectory) open(File(entry.path))
                // TODO: open/preview files, long-press menu (copy, move, compress, convert)
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(pathView)
            addView(emptyView)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
        open(current)
    }

    private fun open(dir: File) {
        current = dir
        pathView.text = dir.absolutePath
        // Small folders are fine on the main thread for a scaffold; move to a
        // background executor once listing gets heavier (thumbnails, sizes).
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
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
            addView(TextView(context).apply {
                text = getString(R.string.permission_needed)
                gravity = Gravity.CENTER
                textSize = 16f
            })
            addView(Button(context).apply {
                text = getString(R.string.grant_access)
                setOnClickListener { requestStorageAccess() }
            })
        })
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == REQUEST_STORAGE && hasStorageAccess()) showBrowser()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val KEY_PATH = "current_path"
        const val REQUEST_STORAGE = 1
    }
}
