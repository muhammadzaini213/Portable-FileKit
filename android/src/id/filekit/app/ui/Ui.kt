package id.filekit.app.ui

import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Process
import android.view.Gravity
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import id.filekit.app.R

/** Small helpers so screens built in code share one look (dark-gold tokens). */
fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

@Suppress("DEPRECATION")
fun Context.color(id: Int): Int = if (Build.VERSION.SDK_INT >= 23) getColor(id) else resources.getColor(id)

/** Before Android 6 every permission is given with the install. */
fun Context.allowed(permission: String): Boolean =
    checkPermission(permission, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED

/** The number people know an Android version by, for "needs Android 8.0 or newer". */
fun androidName(api: Int): String = if (api == 26) "8.0" else "API $api"

/** Shows a touch on a row; Android 5 cannot draw it over what is in the row. */
fun View.showTouch() {
    if (Build.VERSION.SDK_INT >= 23) foreground = context.getDrawable(android.R.drawable.list_selector_background)
}

/** Rounded card background: panel fill, 1dp border, 16dp corners. */
fun Context.cardBackground(fill: Int = color(R.color.panel)): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(16).toFloat()
        setStroke(dp(1), color(R.color.border))
    }

/**
 * Top bar: optional back button, gold wordmark or title, and optional actions on the right.
 * Returns the bar; add action buttons with [iconButton].
 */
fun Context.topBar(title: String, wordmark: Boolean, onBack: (() -> Unit)? = null): LinearLayout =
    LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(8), dp(8), dp(8))
        minimumHeight = dp(56)
        setBackgroundColor(color(R.color.bg))
        if (onBack != null) {
            addView(iconButton(R.drawable.ic_back, getString(R.string.back)) { onBack() })
        }
        addView(TextView(context).apply {
            text = if (wordmark) title.uppercase() else title
            textSize = if (wordmark) 18f else 20f
            letterSpacing = if (wordmark) 0.18f else 0f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(color(if (wordmark) R.color.accent_text else R.color.text))
            setPadding(dp(if (onBack == null) 8 else 4), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    }

fun Context.iconButton(icon: Int, description: String, onClick: (View) -> Unit): ImageButton =
    ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(color(R.color.text))
        contentDescription = description
        background = null
        setPadding(dp(12), dp(12), dp(12), dp(12))
        setOnClickListener(onClick)
    }

/** Small uppercase section label (11sp, letter-spaced, muted). */
fun Context.sectionLabel(text: String): TextView = TextView(this).apply {
    this.text = text.uppercase()
    textSize = 11f
    letterSpacing = 0.16f
    setTypeface(typeface, Typeface.BOLD)
    setTextColor(color(R.color.muted))
    setPadding(dp(4), dp(20), dp(4), dp(8))
}

/** Says how many of the selected files a tool skips, and why; null if it uses all of them. */
fun Context.skippedNote(skipped: Int, why: Int): TextView? = if (skipped <= 0) null else TextView(this).apply {
    text = resources.getQuantityString(why, skipped, skipped)
    textSize = 14f
    setTextColor(color(R.color.text))
    setPadding(dp(4), dp(8), dp(4), dp(4))
}

/** Plain rounded fill, optional 1dp border. */
fun Context.rounded(fill: Int, radiusDp: Int, stroke: Int? = null): GradientDrawable =
    GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

/** Milestone label for a tool that is not out yet: "v0.4" or "After v1.0". */
fun Context.milestoneLabel(since: String): String =
    if (since == id.filekit.app.core.Tools.AFTER_V1) getString(R.string.after_v1) else "v$since"
