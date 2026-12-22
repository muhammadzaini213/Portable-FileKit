package id.filekit.app

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.core.Prefs
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.jobs.JobEngine
import id.filekit.app.core.pdf.Paper
import id.filekit.app.core.scan.DocScan
import id.filekit.app.core.scan.Pt
import id.filekit.app.core.scan.ScanColour
import id.filekit.app.core.scan.ScanImage
import id.filekit.app.core.scan.ScanTask
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.CameraBox
import id.filekit.app.ui.CornerView
import id.filekit.app.ui.chipGroup
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.rounded
import id.filekit.app.ui.sectionLabel
import id.filekit.app.ui.topBar
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors

/**
 * The document scanner (spec/SCANNER.md): pages from the camera, or from pictures, each with its
 * four corners to adjust, become one PDF. The camera is asked for only when a camera scan starts.
 */
class ScanActivity : BaseActivity() {

    private val work = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var pagesDir: File
    private val pages = mutableListOf<File>()
    private var pictures: List<File> = emptyList()
    private var nextPicture = 0
    private lateinit var folder: File
    private lateinit var name: String
    private var camera: CameraBox? = null
    private var shown: Bitmap? = null
    private var found: List<Pt> = DocScan.WHOLE
    private var saved = false
    private var busy = false
    /** Whether the camera screen is showing, so that the camera starts again after a pause. */
    private var onCamera = false

    private val fromCamera get() = pictures.isEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pagesDir = File(cacheDir, "${ScanTask.PAGES_PREFIX}${System.currentTimeMillis()}").apply { mkdirs() }
        pictures = intent.getStringArrayExtra(EXTRA_PICTURES).orEmpty().map(::File).filter { it.isFile }
        folder = intent.getStringExtra(EXTRA_FOLDER)?.let(::File) ?: pictures.firstOrNull()?.parentFile ?: filesDir
        name = if (fromCamera) DocScan.cameraName(Calendar.getInstance()) else DocScan.picturesName(pictures.first())
        if (!fromCamera) return nextFromPictures()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) showCamera()
        else requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code != REQUEST_CAMERA) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) showCamera()
        else {
            Toast.makeText(this, R.string.scan_camera_needed, Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onPause() {
        super.onPause()
        camera?.stop()
    }

    override fun onResume() {
        super.onResume()
        if (onCamera && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) camera?.start()
    }

    override fun onDestroy() {
        super.onDestroy()
        camera?.stop()
        work.shutdownNow()
        if (!saved) pagesDir.deleteRecursively()
    }

    @Deprecated("Framework Activity back handling")
    override fun onBackPressed() {
        if (pages.isEmpty() || busy) return finish()
        AlertDialog.Builder(this)
            .setMessage(resources.getQuantityString(R.plurals.scan_discard, pages.size, pages.size))
            .setPositiveButton(R.string.scan_discard_yes) { _, _ -> finish() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // --- Camera ----------------------------------------------------------------

    private fun showCamera() {
        val texture = TextureView(this)
        // A new view each time: the old one went with the corners screen.
        camera?.stop()
        camera = CameraBox(this, texture, onError = { problem ->
            Toast.makeText(this, getString(R.string.scan_camera_failed, problem), Toast.LENGTH_LONG).show()
        })
        onCamera = true
        val count = TextView(this).apply {
            text = resources.getQuantityString(R.plurals.scan_pages, pages.size, pages.size)
            setTextColor(color(R.color.text))
            textSize = 14f
            gravity = Gravity.CENTER
        }
        val shutter = View(this).apply {
            contentDescription = getString(R.string.scan_shutter)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.accent))
                setStroke(dp(4), color(R.color.panel))
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { take() }
        }
        val done = button(getString(R.string.scan_done), primary = false) { finishScan() }.apply { isEnabled = pages.isNotEmpty() }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(color(R.color.panel))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            addView(count, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(shutter, LinearLayout.LayoutParams(dp(68), dp(68)))
            addView(FrameLayout(context).apply { addView(done, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.CENTER_VERTICAL)) },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(getString(R.string.scan_title), wordmark = false) { onBackPressed() })
            addView(FrameLayout(context).apply {
                setBackgroundColor(0xFF000000.toInt())
                addView(texture)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bar)
        })
        camera?.start()
    }

    private fun take() {
        val box = camera ?: return
        if (busy || !box.ready) return
        busy = true
        box.takePicture { jpeg ->
            val turn = box.sensorTurn
            box.stop()
            onCamera = false
            showWorking()
            work.execute {
                val result = runCatching { ScanImage.fromCamera(jpeg, turn).let { it to ScanImage.corners(it) } }
                main.post {
                    busy = false
                    result.onSuccess { (bitmap, corners) -> showCorners(bitmap, corners) }
                        .onFailure { failed(it); showCamera() }
                }
            }
        }
    }

    // --- Pictures --------------------------------------------------------------

    private fun nextFromPictures() {
        if (nextPicture >= pictures.size) return if (pages.isEmpty()) finish() else finishScan()
        val file = pictures[nextPicture++]
        val format = Registry.get(this).formatOf(file)?.id ?: return nextFromPictures()
        showWorking()
        busy = true
        work.execute {
            val result = runCatching { ImageCodec.decode(file, format, ScanImage.LOAD_SIDE).let { it to ScanImage.corners(it) } }
            main.post {
                busy = false
                result.onSuccess { (bitmap, corners) -> showCorners(bitmap, corners) }
                    .onFailure { failed(it); nextFromPictures() }
            }
        }
    }

    // --- Corners ---------------------------------------------------------------

    private fun showCorners(bitmap: Bitmap, corners: List<Pt>) {
        shown?.recycle()
        shown = bitmap
        found = corners
        val view = CornerView(this) {}
        view.bitmap = bitmap
        view.corners = corners
        val hint = TextView(this).apply {
            text = getString(if (corners == DocScan.WHOLE) R.string.scan_not_found else R.string.scan_corners_hint)
            textSize = 13f
            setTextColor(color(R.color.muted))
            setPadding(dp(16), 0, dp(16), dp(4))
        }
        val whole = button(getString(R.string.scan_whole), primary = false) {
            view.corners = if (view.corners == DocScan.WHOLE) found else DocScan.WHOLE
        }
        val again = button(getString(if (fromCamera) R.string.scan_retake else R.string.scan_skip), primary = false) {
            dropShown()
            if (fromCamera) showCamera() else nextFromPictures()
        }
        val keep = button(getString(R.string.scan_keep), primary = true) { keep(view.corners) }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setBackgroundColor(color(R.color.panel))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(again)
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(whole)
            addView(keep, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(getString(R.string.scan_corners_title, pages.size + 1), wordmark = false) { onBackPressed() })
            addView(hint)
            addView(view, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bar)
        })
    }

    private fun keep(corners: List<Pt>) {
        val bitmap = shown ?: return
        if (busy) return
        if (!DocScan.convex(corners)) return Toast.makeText(this, R.string.scan_corners_bad, Toast.LENGTH_LONG).show()
        busy = true
        showWorking()
        val file = File(pagesDir, "page-${pages.size + 1}.jpg")
        work.execute {
            val result = runCatching {
                val page = ScanImage.straighten(bitmap, corners)
                try { ScanImage.saveJpeg(page, file) } finally { page.recycle() }
            }
            main.post {
                busy = false
                dropShown()
                result.onSuccess { pages += file }.onFailure(::failed)
                if (fromCamera) showCamera() else nextFromPictures()
            }
        }
    }

    private fun dropShown() {
        shown?.recycle()
        shown = null
    }

    // --- Saving ----------------------------------------------------------------

    private fun finishScan() {
        if (pages.isEmpty()) return finish()
        camera?.stop()
        onCamera = false
        val prefs = Prefs(this)
        var colour = ScanColour.of(prefs.scanColour)
        val papers = listOf(Paper.A4, Paper.LETTER, Paper.FIT)
        var paper = papers.firstOrNull { it.name == prefs.scanPaper } ?: Paper.A4
        val nameField = EditText(this).apply {
            setText(name)
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(color(R.color.text))
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(8))
            addView(sectionLabel(getString(R.string.scan_name)))
            addView(nameField)
            addView(sectionLabel(getString(R.string.scan_colour)))
            addView(chipGroup(listOf(R.string.scan_colour_colour, R.string.scan_colour_grey, R.string.scan_colour_bw).map(::getString), colour.ordinal) {
                colour = ScanColour.entries[it]
            })
            addView(sectionLabel(getString(R.string.pdf_page_size)))
            addView(chipGroup(listOf(getString(R.string.pdf_size_a4), getString(R.string.pdf_size_letter), getString(R.string.pdf_size_fit)), papers.indexOf(paper)) {
                paper = papers[it]
            })
        }
        AlertDialog.Builder(this)
            .setTitle(resources.getQuantityString(R.plurals.scan_save_title, pages.size, pages.size))
            .setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton(R.string.scan_save) { _, _ ->
                prefs.scanColour = colour.code
                prefs.scanPaper = paper.name
                val chosen = nameField.text.toString().trim().replace('/', '-').ifEmpty { name }
                saved = true
                JobEngine.submit(this, ScanTask(pages.toList(), folder, chosen, colour, paper))
                Toast.makeText(this, R.string.scan_saving, Toast.LENGTH_SHORT).show()
                setResult(RESULT_OK)
                finish()
            }
            .setNegativeButton(if (fromCamera) R.string.scan_more else android.R.string.cancel) { _, _ -> if (fromCamera) showCamera() }
            .setOnCancelListener { if (fromCamera) showCamera() }
            .show()
    }

    // --- Parts -----------------------------------------------------------------

    private fun showWorking() {
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(topBar(getString(R.string.scan_title), wordmark = false) { onBackPressed() })
            addView(TextView(context).apply {
                text = getString(R.string.scan_working)
                gravity = Gravity.CENTER
                textSize = 15f
                setTextColor(color(R.color.muted))
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    private fun failed(e: Throwable) {
        val why = if (e is OutOfMemoryError) getString(R.string.job_error_too_large) else e.message ?: e.javaClass.simpleName
        Toast.makeText(this, getString(R.string.scan_failed, why), Toast.LENGTH_LONG).show()
    }

    private fun button(label: String, primary: Boolean, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        setTypeface(typeface, Typeface.BOLD)
        stateListAnimator = null
        setTextColor(color(if (primary) R.color.on_accent else R.color.text))
        background = if (primary) rounded(color(R.color.accent), 10) else rounded(color(R.color.panel2), 10)
        setPadding(dp(16), dp(8), dp(16), dp(8))
        minHeight = dp(44)
        setOnClickListener { onClick() }
    }

    companion object {
        /** Absolute paths of pictures to scan; without them the camera is used. */
        const val EXTRA_PICTURES = "pictures"
        /** Where a scan from the camera is saved. */
        const val EXTRA_FOLDER = "folder"
        private const val REQUEST_CAMERA = 1

        fun camera(context: Context, folder: File) =
            Intent(context, ScanActivity::class.java).putExtra(EXTRA_FOLDER, folder.absolutePath)

        fun pictures(context: Context, files: List<File>) =
            Intent(context, ScanActivity::class.java).putExtra(EXTRA_PICTURES, files.map { it.absolutePath }.toTypedArray())
    }
}
