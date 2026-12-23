package id.filekit.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.core.Recents
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.formatSize
import id.filekit.app.core.plugins.InstalledPlugin
import id.filekit.app.core.transfer.Incoming
import id.filekit.app.core.transfer.Offer
import id.filekit.app.core.transfer.Outgoing
import id.filekit.app.core.transfer.Tunnel
import id.filekit.app.core.transfer.Wire
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.PluginSheet
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.rounded
import id.filekit.app.ui.topBar
import id.filekit.plugin.TransferException
import java.io.File
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Sends files to, or receives them from, a device on the same network (spec/TRANSFER.md). One device
 * shows a code and the other reads it; which of the two sends does not matter. The connection lives
 * exactly as long as this screen.
 */
class TransferActivity : BaseActivity() {

    private val main = Handler(Looper.getMainLooper())
    private val files: List<File>? by lazy { picked.takeIf { intent.getBooleanExtra(EXTRA_SENDS, false) } }
    private val folder by lazy { File(intent.getStringExtra(EXTRA_FOLDER) ?: Environment.getExternalStorageDirectory().path) }
    private lateinit var body: LinearLayout
    private var tunnel: Tunnel? = null

    private var bar: ProgressBar? = null
    private var barText: TextView? = null
    @Volatile private var total = 0L
    @Volatile private var moved = 0L
    /** When bytes last moved; 0 while nothing is expected to move. */
    @Volatile private var lastMoved = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android ended the app in the meantime: the choice of files is gone with it.
        if (intent.getBooleanExtra(EXTRA_SENDS, false) && picked.isEmpty()) return finish()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(24))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg))
            addView(topBar(getString(if (files != null) R.string.transfer_send_files else R.string.transfer_receive_files), wordmark = false) { onBackPressed() })
            addView(ScrollView(context).apply { addView(body) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
        showStart()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        tunnel?.cancel()
        super.onDestroy()
    }

    @Deprecated("Framework Activity back handling")
    override fun onBackPressed() {
        if (tunnel == null) return super.onBackPressed()
        AlertDialog.Builder(this)
            .setMessage(R.string.transfer_stop_question)
            .setPositiveButton(R.string.transfer_stop) { _, _ -> tunnel?.cancel(); finish() }
            .setNegativeButton(R.string.transfer_go_on, null)
            .show()
    }

    // --- Screens ---------------------------------------------------------------------

    private fun show(vararg views: View) {
        bar = null
        barText = null
        body.removeAllViews()
        views.forEach(body::addView)
    }

    private fun showStart() {
        val what = files?.let { resources.getQuantityString(R.plurals.transfer_sending, it.size, it.size) }
            ?: getString(R.string.transfer_into, folder.path)
        show(
            text(what, 17f, bold = true),
            text(getString(R.string.transfer_how), 14f, R.color.muted),
            button(R.string.transfer_show_code, primary = true) { start(null) },
            button(R.string.transfer_scan_code) {
                startActivityForResult(Intent(this, CodeScanActivity::class.java).putExtra(CodeScanActivity.EXTRA_FOR_TRANSFER, true), REQUEST_SCAN)
            },
            button(R.string.transfer_type_code) { askCode() },
            text(getString(R.string.transfer_same_network), 13f, R.color.muted),
        )
    }

    private fun showWaiting(message: Int) = show(
        ProgressBar(this).apply { layoutParams = LinearLayout.LayoutParams(dp(48), dp(48)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(40) } },
        text(getString(message), 15f).apply { gravity = Gravity.CENTER },
        button(android.R.string.cancel) { stop() },
    )

    private fun showCode(code: String) {
        val short = code.removePrefix("FILEKIT:")
        show(
            text(getString(if (files != null) R.string.transfer_code_send else R.string.transfer_code_receive), 15f),
            ImageView(this).apply {
                setImageBitmap(PluginSheet.qrBitmap(code, dp(260)))
                contentDescription = getString(R.string.transfer_code_picture)
                layoutParams = LinearLayout.LayoutParams(dp(260), dp(260)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(16) }
            },
            text(getString(R.string.transfer_or_type), 13f, R.color.muted).apply { gravity = Gravity.CENTER },
            text(short.chunked(4).joinToString(" "), 15f, bold = true).apply {
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setTextIsSelectable(true)
            },
            button(R.string.codes_copy) { copy(code) },
            text(getString(R.string.transfer_code_secret), 13f, R.color.muted),
            button(android.R.string.cancel) { stop() },
        )
    }

    private fun showProgress(device: String) {
        show(
            text(getString(if (files != null) R.string.transfer_to else R.string.transfer_from, device), 17f, bold = true),
            ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(20)).apply { topMargin = dp(24) }
                bar = this
            },
            text("", 14f, R.color.muted).also { barText = it },
            text(getString(R.string.transfer_keep_open), 13f, R.color.muted),
            button(android.R.string.cancel) { stop() },
        )
        tick()
    }

    /** Twice a second: the bar, and whether the other device still answers. */
    private fun tick() {
        val bar = bar ?: return
        val all = maxOf(total, 1)
        bar.progress = (moved.toDouble() / all * 1000).toInt()
        barText?.text = "${formatSize(moved)} / ${formatSize(total)}"
        val last = lastMoved
        if (last != 0L && SystemClock.elapsedRealtime() - last > SILENT_MS) tunnel?.cancel("silent")
        main.postDelayed(::tick, 500)
    }

    private fun showEnd(title: String, detail: String?, results: Collection<File>, retry: Boolean) {
        val views = mutableListOf<View>(text(title, 17f, bold = true))
        detail?.let { views += text(it, 14f, R.color.text) }
        results.firstOrNull()?.let { first ->
            views += button(R.string.show_in_files, primary = true) {
                startActivity(Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_OPEN_FOLDER, first.parent))
                finish()
            }
        }
        if (retry) views += button(R.string.transfer_again, primary = true) { showStart() }
        views += button(R.string.close) { finish() }
        show(*views.toTypedArray())
    }

    // --- The transfer ----------------------------------------------------------------

    /** With a [code] calls the device that shows it; without one shows a code itself. */
    private fun start(code: String?) {
        if (tunnel != null) return
        val plugin = plugin(this) ?: return
        val mine = Tunnel(applicationContext, plugin).also { tunnel = it }
        val sources = files
        val app = applicationContext
        val into = folder
        total = 0; moved = 0; lastMoved = 0
        showWaiting(if (code == null) R.string.transfer_preparing else R.string.transfer_connecting)
        thread(name = "transfer") {
            var incoming: Incoming? = null
            val result = runCatching {
                try {
                    val outgoing = sources?.let { Outgoing(Build.MODEL ?: "Android", it, ::progress) }
                    mine.link(outgoing != null, code) { text -> ui(mine) { showCode(text) } }
                    if (outgoing != null) {
                        ui(mine) { showWaiting(R.string.transfer_asking) }
                        total = outgoing.offer.bytes
                        // The first bytes move when the other person has said yes.
                        Wire.send(mine.input, mine.output, outgoing) { ui(mine) { showProgress(getString(R.string.transfer_other_device)) } } to outgoing.offer.items.size
                    } else {
                        ui(mine) { showWaiting(R.string.transfer_waiting_offer) }
                        var count = 0
                        val inbox = Incoming(into, ask = { count = it.items.size; ask(mine, it) }, onMoved = ::progress).also { incoming = it }
                        Wire.receive(mine.input, mine.output, inbox) to count
                    }
                } finally {
                    lastMoved = 0
                    mine.close()
                    incoming?.tidy()
                }
            }
            incoming?.results?.forEach { Recents(app).add(it) }
            main.post { ended(mine, result, incoming?.results.orEmpty()) }
        }
    }

    private fun progress(bytes: Long) {
        moved += bytes
        lastMoved = SystemClock.elapsedRealtime()
    }

    private fun ui(from: Tunnel, body: () -> Unit) = main.post { if (tunnel === from && !isDestroyed) body() }

    /** On the transfer's thread: shows the offer and waits for the answer. */
    private fun ask(from: Tunnel, offer: Offer): Boolean {
        val answer = ArrayBlockingQueue<Boolean>(1)
        val device = Incoming.shown(offer.device)
        ui(from) {
            val names = offer.items.take(5).joinToString("\n") { "• " + Incoming.shown(it.path) }
            val more = (offer.items.size - 5).takeIf { it > 0 }?.let { "\n" + getString(R.string.transfer_more, it) }.orEmpty()
            val count = resources.getQuantityString(R.plurals.transfer_files, offer.items.size, offer.items.size)
            AlertDialog.Builder(this)
                .setTitle(getString(R.string.transfer_accept_title, device))
                .setMessage("$count · ${formatSize(offer.bytes)}\n\n$names$more\n\n${getString(R.string.transfer_into, folder.path)}")
                .setPositiveButton(R.string.transfer_accept) { _, _ ->
                    total = offer.bytes
                    lastMoved = SystemClock.elapsedRealtime()
                    showProgress(device)
                    answer.offer(true)
                }
                .setNegativeButton(R.string.transfer_refuse) { _, _ -> answer.offer(false) }
                .setCancelable(false)
                .show()
        }
        val end = SystemClock.elapsedRealtime() + ANSWER_MS
        while (SystemClock.elapsedRealtime() < end) {
            answer.poll(500, TimeUnit.MILLISECONDS)?.let { return it }
            from.reason?.let { throw TransferException(it) }
        }
        throw TransferException("silent")
    }

    private fun stop() {
        tunnel?.cancel()
    }

    private fun ended(from: Tunnel, result: Result<Pair<Int, Int>>, results: Collection<File>) {
        if (tunnel !== from || isDestroyed) return
        tunnel = null
        val sent = files != null
        result.onSuccess { (whole, all) ->
            val title = resources.getQuantityString(if (sent) R.plurals.transfer_sent else R.plurals.transfer_received, whole, whole)
            val left = (all - whole).takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.transfer_left_out, it, it) }
            showEnd(title, left, results, retry = false)
        }.onFailure { e ->
            val code = from.reason ?: (e as? TransferException)?.code
                ?: if (e is IOException && total > 0 && !sent && folder.usableSpace < 1L shl 20) "no_space" else "broken_off"
            if (code == "cancelled" && results.isEmpty()) return showStart()
            val kept = if (results.isEmpty()) null else getString(R.string.transfer_kept)
            showEnd(problem(code), kept, results, retry = true)
        }
    }

    private fun problem(code: String) = getString(
        when (code) {
            "cancelled", "refused_here" -> R.string.transfer_cancelled
            "refused" -> R.string.transfer_refused
            "no_network" -> R.string.transfer_no_network
            "nobody_came" -> R.string.transfer_nobody
            "not_reached" -> R.string.transfer_not_reached
            "not_local" -> R.string.transfer_not_local
            "bad_code" -> R.string.transfer_bad_code
            "wrong_device", "code_refused", "too_many_wrong" -> R.string.transfer_wrong_code
            "both_send" -> R.string.transfer_both_send
            "both_receive" -> R.string.transfer_both_receive
            "too_many_files" -> R.string.transfer_too_many
            "nothing_to_send" -> R.string.transfer_nothing
            "name_too_long", "bad_name" -> R.string.transfer_bad_name
            "no_space" -> R.string.transfer_no_space
            "cannot_write" -> R.string.transfer_cannot_write
            "silent" -> R.string.transfer_silent
            else -> R.string.transfer_broken_off
        },
    )

    // --- The code --------------------------------------------------------------------

    @Deprecated("Activity result API needs AndroidX; this app has no dependencies")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQUEST_SCAN) {
            if (resultCode == RESULT_OK) data?.getStringExtra(CodeScanActivity.EXTRA_TEXT)?.let(::start)
        } else {
            @Suppress("DEPRECATION")
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    private fun askCode() {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            typeface = Typeface.MONOSPACE
            hint = getString(R.string.transfer_type_hint)
        }
        val box = FrameLayout(this).apply { setPadding(dp(20), dp(8), dp(20), 0); addView(field) }
        AlertDialog.Builder(this)
            .setTitle(R.string.transfer_type_code)
            .setView(box)
            .setPositiveButton(R.string.transfer_connect) { _, _ -> field.text.toString().takeIf { it.isNotBlank() }?.let(::start) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun copy(code: String) {
        val clip = ClipData.newPlainText("FileKit", code)
        // Keyboards and the clipboard preview do not show it.
        if (Build.VERSION.SDK_INT >= 24) clip.description.extras = PersistableBundle().apply {
            putBoolean(if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE", true)
        }
        (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
        Toast.makeText(this, R.string.transfer_copied, Toast.LENGTH_SHORT).show()
    }

    // --- Views -----------------------------------------------------------------------

    private fun text(value: String, size: Float, colour: Int = R.color.text, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color(colour))
        if (bold) setTypeface(typeface, Typeface.BOLD)
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(14) }
    }

    private fun button(label: Int, primary: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        text = getString(label)
        textSize = 15f
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(color(if (primary) R.color.on_accent else R.color.text))
        background = if (primary) rounded(color(R.color.accent), 12) else rounded(color(R.color.panel), 12, color(R.color.border))
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(12) }
    }

    companion object {
        private const val EXTRA_SENDS = "sends"
        private const val EXTRA_FOLDER = "folder"
        private const val REQUEST_SCAN = 1
        /** The other device stopped without a word: Wi-Fi gone, battery empty. */
        private const val SILENT_MS = 60_000L
        private const val ANSWER_MS = 5 * 60_000L

        /** Not in the intent: thousands of files do not fit in one. */
        private var picked = emptyList<File>()

        private fun plugin(activity: Activity): InstalledPlugin? {
            val found = Registry.get(activity).installed[PluginSheet.TRANSFER]?.takeIf { it.compatible }
            if (found == null) PluginSheet(activity).show(PluginSheet.TRANSFER)
            return found
        }

        /** False if the plugin is not there; its sheet is shown then. */
        fun send(activity: Activity, files: List<File>): Boolean {
            plugin(activity) ?: return false
            picked = files
            activity.startActivity(Intent(activity, TransferActivity::class.java).putExtra(EXTRA_SENDS, true))
            return true
        }

        fun receive(activity: Activity, folder: File) {
            plugin(activity) ?: return
            // Loose files in the storage's top folder help nobody.
            val root = Environment.getExternalStorageDirectory()
            val into = if (folder == root) Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() } else folder
            activity.startActivity(Intent(activity, TransferActivity::class.java).putExtra(EXTRA_FOLDER, into.path))
        }
    }
}
