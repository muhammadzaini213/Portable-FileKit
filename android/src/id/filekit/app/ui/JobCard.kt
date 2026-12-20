package id.filekit.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.jobs.JobEngine

/** Card for a running or queued job: title, progress bar, current file and a cancel button. */
class JobCard(context: Context) : LinearLayout(context) {

    private val title = TextView(context).apply {
        textSize = 15f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(context.color(R.color.text))
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.END
    }
    private val detail = TextView(context).apply {
        textSize = 12f
        setTextColor(context.color(R.color.muted))
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.MIDDLE
    }
    private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1000
        progressTintList = ColorStateList.valueOf(context.color(R.color.accent))
        progressBackgroundTintList = ColorStateList.valueOf(context.color(R.color.panel2))
    }
    private var jobId: String? = null

    init {
        orientation = VERTICAL
        background = context.cardBackground()
        setPadding(context.dp(16), context.dp(8), context.dp(4), context.dp(12))
        addView(LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(context.iconButton(R.drawable.ic_close, context.getString(R.string.cancel_job)) {
                jobId?.let(JobEngine::cancel)
            })
        })
        addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(6)).apply { setMargins(0, 0, context.dp(12), 0) })
        addView(detail, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            setMargins(0, context.dp(6), context.dp(12), 0)
        })
    }

    fun bind(job: JobEngine.Active) {
        jobId = job.record.id
        title.text = JobText.title(context, job.record)
        val p = job.progress
        bar.isIndeterminate = p == null
        if (p != null) bar.progress = (p.overall * 1000).toInt()
        detail.text = if (p == null) JobText.state(context, job.record.state)
        else context.getString(R.string.job_progress, p.fileIndex + 1, p.fileCount, p.fileName)
    }
}
