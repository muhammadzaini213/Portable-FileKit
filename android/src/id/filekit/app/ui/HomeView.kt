package id.filekit.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.Tool
import id.filekit.app.core.Tools
import id.filekit.app.core.books.Book
import id.filekit.app.core.books.Books
import id.filekit.app.core.formatSize
import id.filekit.app.core.jobs.JobEngine
import java.io.File

/** Home tab: grid of tools and the recent output files. */
class HomeView(
    context: Context,
    private val onTool: (Tool) -> Unit,
    private val onRecent: (File) -> Unit,
) : ScrollView(context) {

    private val recentBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val bookBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val jobsBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    init {
        isFillViewport = true
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // Bottom padding leaves room for the "+" button.
            setPadding(context.dp(16), 0, context.dp(16), context.dp(96))
            addView(jobsBox)
            addView(bookBox)
            addView(context.sectionLabel(context.getString(R.string.tools)))
            addView(toolGrid())
            addView(context.sectionLabel(context.getString(R.string.recent)))
            addView(recentBox)
        })
    }

    /** Running and queued jobs above the tools; hidden when there are none. */
    fun showJobs(jobs: List<JobEngine.Active>) {
        if (jobs.isEmpty()) {
            jobsBox.removeAllViews()
            return
        }
        if (jobsBox.childCount == 0) jobsBox.addView(context.sectionLabel(context.getString(R.string.jobs)))
        // Reuse cards so the progress bars do not flicker on every update.
        while (jobsBox.childCount - 1 > jobs.size) jobsBox.removeViewAt(jobsBox.childCount - 1)
        jobs.forEachIndexed { i, job ->
            val card = jobsBox.getChildAt(i + 1) as? JobCard ?: JobCard(context).also {
                jobsBox.addView(it, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(0, 0, 0, context.dp(8)) })
            }
            card.bind(job)
        }
    }

    /** The book that was read last, above the tools; nothing before the first one. */
    fun showBook(books: Books, onOpen: (Book) -> Unit) {
        bookBox.removeAllViews()
        val book = books.list().firstOrNull() ?: return
        bookBox.addView(context.sectionLabel(context.getString(R.string.tool_books)))
        bookBox.addView(context.bookRow(books, book, onOpen = { onOpen(book) }).apply {
            background = context.cardBackground()
            clipToOutline = true
        })
    }

    fun showRecents(files: List<File>) {
        recentBox.removeAllViews()
        if (files.isEmpty()) {
            recentBox.addView(TextView(context).apply {
                text = context.getString(R.string.recent_empty)
                textSize = 14f
                setTextColor(context.color(R.color.muted))
                gravity = Gravity.CENTER
                background = context.cardBackground()
                setPadding(context.dp(16), context.dp(24), context.dp(16), context.dp(24))
            })
            return
        }
        recentBox.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.cardBackground()
            clipToOutline = true
            files.forEach { addView(recentRow(it)) }
        })
    }

    private fun toolGrid(): View {
        val grid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        Tools.all.chunked(COLUMNS).forEach { rowTools ->
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            repeat(COLUMNS) { i ->
                val cell = rowTools.getOrNull(i)?.let(::toolTile) ?: View(context)
                row.addView(cell, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    val gap = context.dp(4)
                    setMargins(gap, gap, gap, gap)
                })
            }
            grid.addView(row)
        }
        return grid
    }

    private fun toolTile(tool: Tool): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        background = context.cardBackground()
        setPadding(context.dp(8), context.dp(14), context.dp(8), context.dp(12))
        isClickable = true
        isFocusable = true
        showTouch()
        contentDescription = context.getString(tool.name)
        setOnClickListener { onTool(tool) }

        addView(FrameLayout(context).apply {
            background = context.rounded(context.color(R.color.accent_bg), 12)
            addView(ImageView(context).apply {
                setImageResource(tool.icon)
                imageTintList = ColorStateList.valueOf(context.color(R.color.accent_text))
            }, FrameLayout.LayoutParams(context.dp(24), context.dp(24), Gravity.CENTER))
        }, LinearLayout.LayoutParams(context.dp(44), context.dp(44)))

        addView(TextView(context).apply {
            text = context.getString(tool.name)
            textSize = 13f
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(context.color(R.color.text))
            setPadding(0, context.dp(8), 0, context.dp(4))
        })

        if (!tool.available) addView(TextView(context).apply {
            text = context.milestoneLabel(tool.since)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(context.color(R.color.muted))
            background = context.rounded(context.color(R.color.panel2), 6)
            setPadding(context.dp(6), context.dp(1), context.dp(6), context.dp(1))
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }

    private fun recentRow(file: File): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(16), context.dp(10), context.dp(16), context.dp(10))
        isClickable = true
        showTouch()
        setOnClickListener { onRecent(file) }
        addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_file)
            imageTintList = ColorStateList.valueOf(context.color(R.color.accent_text))
        }, LinearLayout.LayoutParams(context.dp(22), context.dp(22)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), 0, 0, 0)
            addView(TextView(context).apply {
                text = file.name
                textSize = 15f
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.MIDDLE
                setTextColor(context.color(R.color.text))
            })
            addView(TextView(context).apply {
                text = "${formatSize(file.length())} · ${file.parentFile?.name ?: ""}"
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(context.color(R.color.muted))
            })
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

    private companion object {
        const val COLUMNS = 3
    }
}
