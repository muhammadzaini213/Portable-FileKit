package id.filekit.app

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.os.Environment
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.core.Trash
import id.filekit.app.core.TrashItem
import id.filekit.app.ui.BaseActivity
import id.filekit.app.ui.cardBackground
import id.filekit.app.ui.color
import id.filekit.app.ui.dp
import id.filekit.app.ui.iconButton
import id.filekit.app.ui.topBar
import java.io.File

/** FileKit trash: restore or delete for good. Items go after [Trash.KEEP_DAYS] days. */
class TrashActivity : BaseActivity() {

    private val trash = Trash(Environment.getExternalStorageDirectory())
    private lateinit var listBox: LinearLayout
    private lateinit var emptyAction: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val bar = topBar(getString(R.string.trash), wordmark = false) { finish() }
        emptyAction = iconButton(R.drawable.ic_delete, getString(R.string.empty_trash)) { confirmEmpty() }
        bar.addView(emptyAction)

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(bar)
            addView(ScrollView(context).apply {
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), 0, dp(16), dp(24))
                    addView(TextView(context).apply {
                        text = getString(R.string.trash_note, Trash.KEEP_DAYS.toInt())
                        textSize = 13f
                        setTextColor(color(R.color.muted))
                        setPadding(dp(4), 0, dp(4), dp(12))
                    })
                    addView(listBox)
                })
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val items = trash.list()
        listBox.removeAllViews()
        emptyAction.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        if (items.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = getString(R.string.trash_empty)
                gravity = Gravity.CENTER
                setTextColor(color(R.color.muted))
                background = cardBackground()
                setPadding(dp(16), dp(32), dp(16), dp(32))
            })
            return
        }
        listBox.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            clipToOutline = true
            items.forEach { addView(row(it)) }
        })
    }

    private fun row(item: TrashItem): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(6), dp(4), dp(6))
        addView(ImageView(context).apply {
            setImageResource(if (item.isDirectory) R.drawable.ic_folder else R.drawable.ic_file)
            imageTintList = ColorStateList.valueOf(color(R.color.muted))
        }, LinearLayout.LayoutParams(dp(24), dp(24)))
        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
            addView(TextView(context).apply {
                text = item.name
                textSize = 15f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(color(R.color.text))
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.MIDDLE
            })
            addView(TextView(context).apply {
                val ago = DateUtils.getRelativeTimeSpanString(item.deletedAt)
                text = "${getString(R.string.deleted_from, File(item.original).parent ?: "")} · $ago"
                textSize = 12f
                setTextColor(color(R.color.muted))
                setSingleLine()
                ellipsize = TextUtils.TruncateAt.START
            })
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(iconButton(R.drawable.ic_restore, getString(R.string.restore)) {
            val back = trash.restore(item)
            toast(if (back != null) getString(R.string.restored, back.absolutePath)
                  else getString(R.string.error_failed, item.name))
            render()
        })
        addView(iconButton(R.drawable.ic_close, getString(R.string.delete_forever)) {
            confirm(getString(R.string.delete_forever_confirm, item.name)) {
                if (!trash.deleteForever(item)) toast(getString(R.string.error_failed, item.name))
                render()
            }
        })
    }

    private fun confirmEmpty() = confirm(getString(R.string.empty_trash_confirm)) {
        if (!trash.empty()) toast(getString(R.string.error_failed, getString(R.string.trash)))
        render()
    }

    private fun confirm(message: String, onYes: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(R.string.delete_forever) { _, _ -> onYes() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
}
