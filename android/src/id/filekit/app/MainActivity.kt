package id.filekit.app

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.core.Recents
import id.filekit.app.core.Tool
import id.filekit.app.core.Tools
import id.filekit.app.core.archive.CreateArchiveTask
import id.filekit.app.core.archive.ExtractArchiveTask
import id.filekit.app.core.compress.CompressAllTask
import id.filekit.app.core.convert.ConvertTask
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.image.ImageEditTask
import id.filekit.app.core.jobs.JobEngine
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.TransferTask
import id.filekit.app.core.media.AudioTask
import id.filekit.app.core.media.VideoTask
import id.filekit.app.core.ocr.OcrTask
import id.filekit.app.core.pdf.ImagesToPdfTask
import id.filekit.app.core.pdf.MergePdfTask
import id.filekit.app.core.pdf.PdfEditTask
import id.filekit.app.core.pdf.PdfToImagesTask
import id.filekit.app.core.pdf.SplitPdfTask
import id.filekit.app.core.plugins.PluginInstaller
import id.filekit.app.core.plugins.Plugins
import id.filekit.app.ui.ArchiveCreateDialog
import id.filekit.app.ui.AudioDialog
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.CompressDialog
import id.filekit.app.ui.ConvertFlow
import id.filekit.app.ui.ExtractArchiveDialog
import id.filekit.app.ui.FileActions
import id.filekit.app.ui.FilesView
import id.filekit.app.ui.FoldersDialog
import id.filekit.app.ui.HomeView
import id.filekit.app.ui.ImageToolsDialog
import id.filekit.app.ui.JobText
import id.filekit.app.ui.MergePdfDialog
import id.filekit.app.ui.OcrDialog
import id.filekit.app.ui.PdfEditDialog
import id.filekit.app.ui.PdfToImagesDialog
import id.filekit.app.ui.SheetsDialog
import id.filekit.app.ui.SplitPdfDialog
import id.filekit.app.ui.VideoDialog
import id.filekit.app.ui.allowed
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.iconButton
import id.filekit.app.ui.milestoneLabel
import id.filekit.app.ui.rounded
import id.filekit.app.ui.showTouch
import id.filekit.app.ui.topBar
import java.io.File

/**
 * App shell: top bar, Home / Files tabs and the "+" action. UI is built in code with
 * framework views only, so the APK needs nothing but android.jar and the Kotlin stdlib.
 */
class MainActivity : BaseActivity() {

    private enum class Tab { HOME, FILES }

    private val root: File = Environment.getExternalStorageDirectory()
    private var tab = Tab.HOME
    private var filesPath: File = root

    private val actions by lazy { FileActions(this) }
    private val convertFlow by lazy {
        ConvertFlow(this) { sources, target ->
            files?.clearSelection()
            submit(ConvertTask(applicationContext, Registry.get(this), sources, target))
        }
    }
    private val imageTools by lazy {
        ImageToolsDialog(this) { sources, edit ->
            files?.clearSelection()
            submit(ImageEditTask(Registry.get(this), sources, edit))
        }
    }
    private val protectPdf by lazy {
        id.filekit.app.ui.ProtectPdfDialog(this) { sources, open, owner, permissions ->
            files?.clearSelection()
            submit(id.filekit.app.core.pdf.ProtectPdfTask(Registry.get(this), sources, open, owner, permissions))
        }
    }
    private val unlockPdf by lazy {
        id.filekit.app.ui.UnlockPdfDialog(this) { sources, password ->
            files?.clearSelection()
            submit(id.filekit.app.core.pdf.UnlockPdfTask(Registry.get(this), sources, password))
        }
    }
    private val pageNumbers by lazy {
        id.filekit.app.ui.PageNumbersDialog(this) { sources, numbers ->
            files?.clearSelection()
            submit(id.filekit.app.core.pdf.StampPdfTask(Registry.get(this), sources, numbers))
        }
    }
    private val watermark by lazy {
        id.filekit.app.ui.WatermarkDialog(this) { sources, watermark ->
            files?.clearSelection()
            submit(id.filekit.app.core.pdf.StampPdfTask(Registry.get(this), sources, watermark))
        }
    }
    private val redact by lazy {
        id.filekit.app.ui.RedactDialog(this) { sources, redaction ->
            files?.clearSelection()
            submit(id.filekit.app.core.pdf.RedactPdfTask(Registry.get(this), sources, redaction, ::jpegRaster))
        }
    }
    private val sign by lazy {
        id.filekit.app.ui.SignDialog(this) { sources, signature ->
            files?.clearSelection()
            submit(id.filekit.app.core.pdf.StampPdfTask(Registry.get(this), sources, signature))
        }
    }
    private val metadataDialog by lazy {
        id.filekit.app.ui.MetadataDialog(this) { sources ->
            files?.clearSelection()
            submit(id.filekit.app.core.meta.MetadataTask(Registry.get(this), sources))
        }
    }
    private val compressDialog by lazy {
        CompressDialog(this) { sources, options ->
            files?.clearSelection()
            submit(CompressAllTask.of(Registry.get(this), sources, options, root))
        }
    }
    private val imagesToPdf by lazy {
        SheetsDialog(this) { sources, sheet, turns, name ->
            files?.clearSelection()
            submit(ImagesToPdfTask(Registry.get(this), sources, sheet, turns, name))
        }
    }
    private val pdfToImages by lazy {
        PdfToImagesDialog(this) { sources, dpi ->
            files?.clearSelection()
            submit(PdfToImagesTask(Registry.get(this), sources, dpi))
        }
    }
    private val ocr by lazy {
        OcrDialog(this) { sources, language, withText ->
            files?.clearSelection()
            submit(OcrTask(applicationContext, Registry.get(this), sources, language, withText))
        }
    }
    private val mergePdf by lazy {
        MergePdfDialog(this) { sources ->
            files?.clearSelection()
            submit(MergePdfTask(Registry.get(this), sources))
        }
    }
    private val splitPdf by lazy {
        SplitPdfDialog(this) { file, mode, pages, range ->
            files?.clearSelection()
            submit(SplitPdfTask(Registry.get(this), file, mode, pages, range))
        }
    }
    private val pdfEdit by lazy {
        PdfEditDialog(this) { file, edits ->
            files?.clearSelection()
            submit(PdfEditTask(Registry.get(this), file, edits))
        }
    }
    private val archiveCreate by lazy {
        ArchiveCreateDialog(this) { sources, format, level, password ->
            files?.clearSelection()
            submit(CreateArchiveTask(Registry.get(this), sources, format, level, password))
        }
    }
    private val archiveExtract by lazy {
        ExtractArchiveDialog(this) { sources, password ->
            files?.clearSelection()
            submit(ExtractArchiveTask(Registry.get(this), sources, password))
        }
    }
    private val audioDialog by lazy {
        AudioDialog(this) { sources, target, level, mono, keep ->
            files?.clearSelection()
            submit(AudioTask(Registry.get(this), sources, target, level, mono, keep, root))
        }
    }
    private val videoDialog by lazy {
        VideoDialog(this) { sources, mode, level, startUs, endUs, keep ->
            files?.clearSelection()
            submit(VideoTask(Registry.get(this), sources, mode, level, startUs, endUs, keep, root))
        }
    }
    private val framesDialog by lazy {
        id.filekit.app.ui.FramesDialog(this) { sources, pick, everyUs, count, startUs, endUs, format ->
            files?.clearSelection()
            submit(id.filekit.app.core.media.FramesTask(Registry.get(this), sources, pick, everyUs, count, startUs, endUs, format))
        }
    }
    private val slideshowDialog by lazy {
        id.filekit.app.ui.SlideshowDialog(this) { pictures, audio, seconds, width, height, cover, webm ->
            files?.clearSelection()
            submit(id.filekit.app.core.media.SlideshowTask(Registry.get(this), pictures, audio, seconds, width, height, cover, webm))
        }
    }
    private val folderTools by lazy { FoldersDialog(this, ::startTool) }
    private var home: HomeView? = null
    private var files: FilesView? = null
    private lateinit var content: FrameLayout
    private lateinit var fab: ImageButton
    private val tabViews = mutableMapOf<Tab, LinearLayout>()

    private val jobListener = JobEngine.Listener { finished ->
        home?.showJobs(JobEngine.snapshot())
        if (finished != null) {
            home?.showRecents(Recents(this).list())
            files?.refresh()
            val text = JobText.summary(this, finished).replace("\n", " · ")
            Toast.makeText(this, "${JobText.title(this, finished)}: $text", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.let { state ->
            state.getString(KEY_TAB)?.let { name -> tab = Tab.values().firstOrNull { it.name == name } ?: Tab.HOME }
            state.getString(KEY_PATH)?.let { filesPath = File(it) }
        }
        JobEngine.init(this)
        openFolderFrom(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFolderFrom(intent)
    }

    /** "Show in Files" from a job result. */
    private fun openFolderFrom(intent: Intent?) {
        val path = intent?.getStringExtra(EXTRA_OPEN_FOLDER) ?: return
        intent.removeExtra(EXTRA_OPEN_FOLDER)
        filesPath = File(path)
        tab = Tab.FILES
        files?.let { it.open(filesPath); select(Tab.FILES) }
    }

    private var pluginWatcher: android.content.BroadcastReceiver? = null

    override fun onPause() {
        Plugins.unwatch(this, pluginWatcher)
        pluginWatcher = null
        JobEngine.removeListener(jobListener)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // A plugin may have been installed, updated or removed while FileKit was away.
        Registry.refresh(this)
        convertFlow.resumePending()
        ocr.resumePending()
        pluginWatcher = Plugins.watch(this) { Registry.refresh(this); convertFlow.resumePending(); ocr.resumePending() }
        // Re-check on every resume: the user may come back from the system settings screen.
        if (!hasStorageAccess()) {
            showPermissionScreen()
        } else if (home == null) {
            showShell()
        } else {
            home?.showRecents(Recents(this).list())
            home?.showBook(ReaderActivity.books(this)) { ReaderActivity.open(this, it) }
            files?.refresh()
        }
        JobEngine.addListener(jobListener)
        home?.showJobs(JobEngine.snapshot())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TAB, tab.name)
        outState.putString(KEY_PATH, (files?.current ?: filesPath).absolutePath)
    }

    @Deprecated("Framework Activity back handling")
    override fun onBackPressed() {
        when {
            tab == Tab.FILES && files?.isSelecting == true -> files?.clearSelection()
            tab == Tab.FILES && files?.up() == true -> Unit
            tab == Tab.FILES && files?.isPasting == true -> files?.cancelPaste()
            tab == Tab.FILES && home != null -> select(Tab.HOME)
            else -> super.onBackPressed()
        }
    }

    // --- Shell -----------------------------------------------------------------

    private fun showShell() {
        home = HomeView(this, onTool = ::onTool, onRecent = { actions.open(it, listOf(it)) }).apply {
            showRecents(Recents(this@MainActivity).list())
            showBook(ReaderActivity.books(this@MainActivity)) { ReaderActivity.open(this@MainActivity, it) }
        }
        files = FilesView(
            this, root, filesPath, actions,
            onOpenTrash = { startActivity(Intent(this, TrashActivity::class.java)) },
            onSelectionChanged = { updateFab() },
            onTransfer = ::startTransfer,
            onTool = ::startTool,
        )

        content = FrameLayout(this)
        fab = ImageButton(this).apply {
            setImageResource(R.drawable.ic_add)
            imageTintList = ColorStateList.valueOf(color(R.color.on_accent))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color(R.color.accent))
            }
            elevation = dp(6).toFloat()
            setOnClickListener {
                if (tab == Tab.HOME) chooseTool()
                else files?.let { f -> actions.newFolder(f.current) { f.refresh() } }
            }
        }
        content.addView(home)
        content.addView(files)
        content.addView(fab, FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(20), dp(20))
        })

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(appBar())
            addView(content, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottomBar())
        })
        select(tab)
    }

    private fun appBar() = topBar(getString(R.string.app_name), wordmark = true).apply {
        addView(iconButton(R.drawable.ic_history, getString(R.string.history)) {
            startActivity(Intent(this@MainActivity, JobsActivity::class.java))
        })
        addView(iconButton(R.drawable.ic_settings, getString(R.string.settings)) {
            startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
        })
    }

    private fun bottomBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(View(context).apply { setBackgroundColor(color(R.color.border)) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(color(R.color.panel))
            listOf(
                Triple(Tab.HOME, R.drawable.ic_home, R.string.home),
                Triple(Tab.FILES, R.drawable.ic_folder, R.string.files),
            ).forEach { (t, icon, label) ->
                val item = tabItem(icon, getString(label)) { select(t) }
                tabViews[t] = item
                addView(item, LinearLayout.LayoutParams(0, dp(64), 1f))
            }
        })
    }

    private fun tabItem(icon: Int, label: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        isClickable = true
        contentDescription = label
        showTouch()
        setOnClickListener { onClick() }
        addView(ImageView(context).apply { setImageResource(icon) },
            LinearLayout.LayoutParams(dp(24), dp(24)))
        addView(TextView(context).apply {
            text = label
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(2), 0, 0)
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun select(t: Tab) {
        tab = t
        home?.visibility = if (t == Tab.HOME) View.VISIBLE else View.GONE
        files?.visibility = if (t == Tab.FILES) View.VISIBLE else View.GONE
        updateFab()
        tabViews.forEach { (key, item) ->
            val c = color(if (key == t) R.color.accent_text else R.color.muted)
            (item.getChildAt(0) as ImageView).imageTintList = ColorStateList.valueOf(c)
            (item.getChildAt(1) as TextView).setTextColor(c)
            item.isSelected = key == t
        }
    }

    /** "+" starts a job on Home and makes a folder in Files; hidden while selecting. */
    private fun updateFab() {
        if (!::fab.isInitialized) return
        val onFiles = tab == Tab.FILES
        fab.setImageResource(if (onFiles) R.drawable.ic_new_folder else R.drawable.ic_add)
        fab.contentDescription = getString(if (onFiles) R.string.new_folder else R.string.new_job)
        val busy = files?.isSelecting == true || files?.isPasting == true
        fab.visibility = if (onFiles && busy) View.GONE else View.VISIBLE
    }

    // --- Tools -----------------------------------------------------------------

    private fun chooseTool() {
        val names = Tools.all.map { tool ->
            if (tool.available) getString(tool.name)
            else "${getString(tool.name)}  ·  ${milestoneLabel(tool.since)}"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_tool)
            .setItems(names) { _, which -> onTool(Tools.all[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun onTool(tool: Tool) {
        // Tools that work on files start from a selection in Files.
        val hint = when (tool.id) {
            "convert" -> R.string.convert_pick_files
            "images" -> R.string.image_tools_pick_files
            "compress" -> R.string.compress_pick_files
            "images_to_pdf" -> R.string.pdf_images_pick
            "pdf_to_images" -> R.string.pdf_to_images_pick
            "merge_pdf" -> R.string.pdf_merge_pick
            "split_pdf" -> R.string.pdf_split_pick
            "pdf_pages" -> R.string.pdf_edit_pick
            "zip" -> R.string.archive_pick
            "extract" -> R.string.archive_extract_pick
            "audio" -> R.string.audio_pick
            "video" -> R.string.video_pick
            "frames" -> R.string.frames_pick
            "slideshow" -> R.string.slideshow_pick
            "metadata" -> R.string.meta_pick
            "protect_pdf" -> R.string.pdf_protect_pick
            "unlock_pdf" -> R.string.pdf_unlock_pick
            "number_pdf" -> R.string.stamp_numbers_pick
            "watermark_pdf" -> R.string.stamp_watermark_pick
            "redact_pdf" -> R.string.redact_pick
            "sign_pdf" -> R.string.sign_pick
            "ocr" -> R.string.ocr_pick
            else -> null
        }
        if (tool.id == "books") {
            startActivity(Intent(this, BooksActivity::class.java))
            return
        }
        if (tool.id == "scan_code") {
            startActivity(Intent(this, CodeScanActivity::class.java))
            return
        }
        if (tool.id == "create_code") {
            val folder = files?.current ?: filesPath
            id.filekit.app.ui.CreateCodeDialog(this) { codes, style ->
                submit(id.filekit.app.core.codes.CreateCodesTask(codes, folder, style))
            }.show()
            return
        }
        if (tool.id == "transfer") {
            AlertDialog.Builder(this)
                .setTitle(R.string.tool_transfer)
                .setItems(arrayOf(getString(R.string.transfer_send_files), getString(R.string.transfer_receive_files))) { _, which ->
                    if (which == 1) TransferActivity.receive(this, files?.current ?: filesPath)
                    else {
                        select(Tab.FILES)
                        Toast.makeText(this, R.string.transfer_pick, Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        if (tool.id == "scan") {
            startActivity(ScanActivity.camera(this, files?.current ?: filesPath))
            return
        }
        if (hint != null && tool.available) {
            select(Tab.FILES)
            Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
            return
        }
        if (!tool.available) {
            val text = if (tool.since == Tools.AFTER_V1) getString(R.string.after_v1)
            else getString(R.string.coming_in, tool.since)
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            return
        }
        // TODO(#6): start the tool's job.
    }

    /** A tool for [picked]. Only an archive and a transfer take folders as they are; the others ask which files inside. */
    private fun startTool(id: String, picked: List<File>) {
        if (id == "transfer") {
            if (TransferActivity.send(this, picked)) files?.clearSelection()
            return
        }
        if (id != "zip" && picked.any { it.isDirectory }) return folderTools.start(picked)
        when (id) {
            "convert" -> convertFlow.start(picked)
            "images" -> imageTools.start(picked)
            "compress" -> compressDialog.start(picked)
            "audio" -> audioDialog.start(picked)
            "video" -> videoDialog.start(picked)
            "frames" -> framesDialog.start(picked)
            "slideshow" -> slideshowDialog.start(picked)
            "metadata" -> metadataDialog.start(picked)
            "protect_pdf" -> protectPdf.start(picked)
            "unlock_pdf" -> unlockPdf.start(picked)
            "number_pdf" -> pageNumbers.start(picked)
            "watermark_pdf" -> watermark.start(picked)
            "redact_pdf" -> redact.start(picked)
            "sign_pdf" -> sign.start(picked)
            "ocr" -> ocr.start(picked)
            "read_codes" -> {
                files?.clearSelection()
                CodeScanActivity.readPictures(this, picked)
            }
            "scan" -> {
                val registry = Registry.get(this)
                val pictures = picked.filter { it.isFile && registry.formatOf(it)?.kind == "image" }
                if (pictures.isEmpty()) Toast.makeText(this, R.string.scan_none, Toast.LENGTH_LONG).show()
                else {
                    files?.clearSelection()
                    startActivity(ScanActivity.pictures(this, pictures))
                }
            }
            "images_to_pdf" -> imagesToPdf.start(picked)
            "pdf_to_images" -> pdfToImages.start(picked)
            "merge_pdf" -> mergePdf.start(picked)
            "split_pdf" -> splitPdf.start(picked)
            "pdf_pages" -> pdfEdit.start(picked)
            "zip" -> archiveCreate.start(picked)
            "extract" -> archiveExtract.start(picked)
        }
    }

    // --- Jobs ------------------------------------------------------------------

    private fun startTransfer(sources: List<File>, destination: File, move: Boolean) =
        submit(TransferTask(sources, destination, move))

    private fun submit(task: JobTask) {
        // Progress lives in a notification; ask once on Android 13+, the job runs either way.
        if (Build.VERSION.SDK_INT >= 33 &&
            !allowed(Manifest.permission.POST_NOTIFICATIONS)
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        }
        JobEngine.submit(this, task)
    }

    // --- Permission ------------------------------------------------------------

    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            allowed(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val intent = Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName"),
            )
            try {
                startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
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
        home = null
        files = null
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
            addView(Button(context).apply {
                text = getString(R.string.grant_access)
                isAllCaps = false
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.on_accent))
                stateListAnimator = null
                background = rounded(color(R.color.accent), 10)
                setPadding(dp(20), dp(12), dp(20), dp(12))
                setOnClickListener { requestStorageAccess() }
            })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(appBar())
            addView(body, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    @Deprecated("Activity result API needs AndroidX; this app has no dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        if (!PluginInstaller.onActivityResult(this, requestCode, resultCode, data)) {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (code == REQUEST_STORAGE && hasStorageAccess()) showShell()
    }

    companion object {
        const val EXTRA_OPEN_FOLDER = "open_folder"
        private const val KEY_TAB = "tab"
        private const val KEY_PATH = "current_path"
        private const val REQUEST_STORAGE = 1
        private const val REQUEST_NOTIFICATIONS = 2
    }

    /** A JPEG inside a PDF as pixels, for redaction: grey or RGB, eight bits each. */
    private fun jpegRaster(bytes: ByteArray): id.filekit.app.core.pdf.Raster? {
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        bitmap.recycle()
        val data = ByteArray(pixels.size * 3)
        for ((i, c) in pixels.withIndex()) {
            data[i * 3] = (c shr 16).toByte(); data[i * 3 + 1] = (c shr 8).toByte(); data[i * 3 + 2] = c.toByte()
        }
        return id.filekit.app.core.pdf.Raster(bitmap.width, bitmap.height, 3, data)
    }
}
