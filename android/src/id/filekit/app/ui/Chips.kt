package id.filekit.app.ui

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import id.filekit.app.R

/** One-of-many pill chips in a horizontal scroller. */
fun Context.chipGroup(labels: List<String>, selected: Int, onSelect: (Int) -> Unit): View {
    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
    labels.forEachIndexed { i, label ->
        row.addView(chip(label).apply {
            setOnClickListener {
                for (k in 0 until row.childCount) (row.getChildAt(k) as TextView).let { it.isSelected = k == i; styleChip(it) }
                onSelect(i)
            }
        }, chipParams())
    }
    for (k in 0 until row.childCount) (row.getChildAt(k) as TextView).let { it.isSelected = k == selected; styleChip(it) }
    return HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }
}

/** Independent on/off chips. */
fun Context.toggleChips(labels: List<String>, onToggle: (Int, Boolean) -> Unit): View {
    val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, 0) }
    labels.forEachIndexed { i, label ->
        val v = chip(label)
        v.setOnClickListener { v.isSelected = !v.isSelected; styleChip(v); onToggle(i, v.isSelected) }
        styleChip(v)
        row.addView(v, chipParams())
    }
    return row
}

/** Selected look shared by chips and option cards: gold tint and border. */
fun Context.styleSelectable(v: View, radiusDp: Int) {
    v.background = if (v.isSelected) rounded(color(R.color.accent_bg), radiusDp, color(R.color.accent_text))
    else rounded(color(R.color.panel), radiusDp, color(R.color.border))
}

private fun Context.chip(label: String) = TextView(this).apply {
    text = label
    textSize = 14f
    gravity = Gravity.CENTER
    minWidth = dp(48)
    setPadding(dp(14), dp(8), dp(14), dp(8))
}

private fun Context.styleChip(v: TextView) {
    styleSelectable(v, 999)
    v.setTextColor(color(if (v.isSelected) R.color.accent_text else R.color.text))
    v.setTypeface(null, if (v.isSelected) Typeface.BOLD else Typeface.NORMAL)
}

private fun Context.chipParams() = LinearLayout.LayoutParams(
    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
).apply { marginEnd = dp(8) }
