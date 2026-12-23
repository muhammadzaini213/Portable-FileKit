package id.filekit.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.TextureView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.core.codes.CodeHistory
import id.filekit.app.core.codes.Codes
import id.filekit.app.core.codes.Found
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.CameraBox
import id.filekit.app.ui.CodeResults
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.iconButton
import id.filekit.app.ui.topBar
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

/**
 * Scans QR codes and barcodes with the camera (spec/CODES.md). The camera is asked for only here;
 * reading codes from pictures ([readPictures]) needs no permission.
 */
class CodeScanActivity : BaseActivity() {

    private var camera: CameraBox? = null
    private val main = Handler(Looper.getMainLooper())
    /** True while results are shown: frames are not read then. */
    @Volatile private var paused = false
    private var frame = 0
    /** Looks only for the code of a transfer (spec/TRANSFER.md), which stays out of the history: it holds a secret. */
    private val forTransfer by lazy { intent.getBooleanExtra(EXTRA_FOR_TRANSFER, false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val texture = TextureView(this)
        camera = CameraBox(this, texture, { problem ->
            Toast.makeText(this, getString(R.string.scan_camera_failed, problem), Toast.LENGTH_LONG).show()
        }) { grey, w, h -> read(grey, w, h) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(getString(R.string.tool_scan_code), wordmark = false) { finish() }.apply {
                if (!forTransfer) addView(iconButton(R.drawable.ic_history, getString(R.string.codes_history)) { showHistory(this@CodeScanActivity) })
            })
            addView(FrameLayout(context).apply {
                setBackgroundColor(0xFF000000.toInt())
                addView(texture)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(TextView(context).apply {
                text = getString(if (forTransfer) R.string.transfer_scan_hint else R.string.codes_scan_hint)
                gravity = Gravity.CENTER
                textSize = 14f
                setTextColor(color(R.color.text))
                setBackgroundColor(color(R.color.panel))
                setPadding(dp(16), dp(16), dp(16), dp(16))
            })
        })
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code != REQUEST_CAMERA) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) camera?.start()
        else {
            Toast.makeText(this, R.string.codes_camera_needed, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) camera?.start()
    }

    override fun onPause() {
        super.onPause()
        camera?.stop()
    }

    /** On the camera thread. Every other frame looks harder, which also finds bars standing upright. */
    private fun read(grey: ByteArray, width: Int, height: Int) {
        if (paused) return
        val found = runCatching { Codes.read(grey, width, height, harder = frame++ % 2 == 1) }.getOrDefault(emptyList())
        if (found.isEmpty() || paused) return
        if (forTransfer) {
            val code = found.firstOrNull { it.text.startsWith(TRANSFER_PREFIX) } ?: return
            paused = true
            main.post {
                setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, code.text))
                finish()
            }
            return
        }
        paused = true
        main.post {
            CodeHistory(this).add(found)
            CodeResults.show(this, found) { paused = false }
        }
    }

    companion object {
        private const val REQUEST_CAMERA = 1
        const val EXTRA_FOR_TRANSFER = "for_transfer"
        const val EXTRA_TEXT = "text"
        private const val TRANSFER_PREFIX = "FILEKIT:"

        /** Reads codes in [files] off the main thread, then shows them; also called from Files. */
        fun readPictures(activity: Activity, files: List<File>) {
            val registry = Registry.get(activity)
            val pictures = files.filter { it.isFile && registry.formatOf(it)?.kind == "image" }
            if (pictures.isEmpty()) return Toast.makeText(activity, R.string.scan_none, Toast.LENGTH_LONG).show()
            Toast.makeText(activity, R.string.codes_reading, Toast.LENGTH_SHORT).show()
            val main = Handler(Looper.getMainLooper())
            Executors.newSingleThreadExecutor().execute {
                val found = pictures.flatMap { file ->
                    runCatching {
                        val bitmap = ImageCodec.decode(file, registry.formatOf(file)!!.id, 2400)
                        val pixels = IntArray(bitmap.width * bitmap.height)
                        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                        Codes.readArgb(pixels, bitmap.width, bitmap.height).also { bitmap.recycle() }
                    }.getOrDefault(emptyList())
                }.distinct()
                main.post {
                    if (activity.isFinishing) return@post
                    CodeHistory(activity).add(found)
                    CodeResults.show(activity, found)
                }
            }
        }

        fun showHistory(activity: Activity) {
            val history = CodeHistory(activity)
            val items = history.list()
            if (items.isEmpty()) return Toast.makeText(activity, R.string.codes_history_empty, Toast.LENGTH_LONG).show()
            val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            val labels = items.map { "${CodeResults.label(activity, it.format)} · ${format.format(Date(it.time))}\n${it.text.take(120)}" }
            AlertDialog.Builder(activity)
                .setTitle(R.string.codes_history)
                .setItems(labels.toTypedArray()) { _, i -> CodeResults.show(activity, listOf(Found(items[i].format, items[i].text))) }
                .setNeutralButton(R.string.codes_clear_history) { _, _ -> history.clear() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }
}
