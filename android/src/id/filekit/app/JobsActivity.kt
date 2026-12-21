package id.filekit.app

import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import id.filekit.app.core.jobs.JobEngine
import id.filekit.app.core.jobs.JobRecord
import id.filekit.app.core.jobs.JobState
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.JobCard
import id.filekit.app.ui.JobText
import id.filekit.app.ui.cardBackground
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.iconButton
import id.filekit.app.ui.sectionLabel
import id.filekit.app.ui.topBar
import java.io.File

/** Running jobs and the history. Tapping a finished job opens its result. */
class JobsActivity : BaseActivity() {

    private lateinit var box: LinearLayout
    private lateinit var clearAction: View
    private val listener = JobEngine.Listener { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        JobEngine.init(this)
        box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(24))
        }
        val bar = topBar(getString(R.string.history), wordmark = false) { finish() }
        clearAction = iconButton(R.drawable.ic_delete, getString(R.string.clear_history)) {
            AlertDialog.Builder(this)
                .setMessage(R.string.clear_history_confirm)
                .setPositiveButton(R.string.clear_history) { _, _ -> JobEngine.history.clearFinished(); render() }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        bar.addView(clearAction)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(ScrollView(context).apply { addView(box) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    override fun onResume() {
        super.onResume()
        JobEngine.addListener(listener)
        render()
    }

    override fun onPause() {
        JobEngine.removeListener(listener)
        super.onPause()
    }

    private fun render() {
        box.removeAllViews()
        val running = JobEngine.snapshot()
        if (running.isNotEmpty()) {
            box.addView(sectionLabel(getString(R.string.jobs)))
            running.forEach { job ->
                box.addView(JobCard(this).apply { bind(job) }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, 0, 0, dp(8)) })
            }
        }
        val finished = JobEngine.history.list().filter { it.state.finished }
        clearAction.visibility = if (finished.isEmpty()) View.GONE else View.VISIBLE
        box.addView(sectionLabel(getString(R.string.history)))
        if (finished.isEmpty()) {
            box.addView(TextView(this).apply {
                text = getString(R.string.history_empty)
                gravity = Gravity.CENTER
                setTextColor(color(R.color.muted))
                background = cardBackground()
                setPadding(dp(16), dp(32), dp(16), dp(32))
            })
            return
        }
        box.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            clipToOutline = true
            finished.forEach { addView(row(it)) }
        })
    }

    private fun row(record: JobRecord): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(12))
        isClickable = true
        foreground = getDrawable(android.R.drawable.list_selector_background)
        setOnClickListener { showResult(record) }
        val ok = record.state == JobState.DONE && record.errors.isEmpty()
        addView(ImageView(context).apply {
            setImageResource(
                when {
                    ok -> R.drawable.ic_check
                    record.state == JobState.CANCELLED -> R.drawable.ic_close
                    else -> R.drawable.ic_error
                },
            )
            imageTintList = ColorStateList.valueOf(
                color(if (ok) R.color.accent_text else if (record.state == JobState.CANCELLED) R.color.muted else R.color.error),
            )
        }, LinearLayout.LayoutParams(dp(22), dp(22)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            addView(TextView(context).apply {
                text = JobText.title(context, record)
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text))
            })
            addView(TextView(context).apply {
                val ago = DateUtils.getRelativeTimeSpanString(record.finishedAt.takeIf { it > 0 } ?: record.createdAt)
                val state = if (record.state == JobState.DONE && record.errors.isNotEmpty()) {
                    resources.getQuantityString(R.plurals.job_with_errors, record.errors.size, record.errors.size)
                } else JobText.state(context, record.state)
                text = "$state · $ago"
                textSize = 12f
                setTextColor(color(R.color.muted))
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.END
            })
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    /** Result screen: what came out, what went wrong, and a way to the files. */
    private fun showResult(record: JobRecord) {
        val lines = buildList {
            add(JobText.summary(this@JobsActivity, record))
            // Problems first: in a large batch they would be lost below the output.
            fun part(title: Int, items: List<String>) {
                if (items.isEmpty()) return
                add("")
                add(getString(title))
                items.take(MAX_LISTED).forEach { add("• $it") }
                val more = items.size - MAX_LISTED
                if (more > 0) add(resources.getQuantityString(R.plurals.meta_more, more, more))
            }
            part(R.string.job_errors, record.errors.map { JobText.error(this@JobsActivity, it) })
            part(R.string.job_outputs, record.outputs.map { File(it).name })
        }
        val folder = record.options["destination"]
            ?: record.outputs.firstOrNull()?.let { File(it).parent }
        val dialog = AlertDialog.Builder(this)
            .setTitle(JobText.title(this, record))
            .setMessage(lines.joinToString("\n"))
            .setNegativeButton(R.string.close, null)
        if (folder != null && File(folder).isDirectory) {
            dialog.setPositiveButton(R.string.show_in_files) { _, _ ->
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_OPEN_FOLDER, folder)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                )
                finish()
            }
        }
        dialog.show()
    }

    private companion object { const val MAX_LISTED = 25 }
}
