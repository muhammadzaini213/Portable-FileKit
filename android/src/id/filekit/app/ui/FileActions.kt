package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.text.InputType
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import id.filekit.app.FilesProvider
import id.filekit.app.OpenActivity
import id.filekit.app.R
import id.filekit.app.ReaderActivity
import id.filekit.app.core.FileOps
import id.filekit.app.core.OpError
import id.filekit.app.core.Trash
import id.filekit.app.core.viewer.Viewer
import java.io.File

/** Dialogs and intents for the quick file operations. */
class FileActions(private val activity: Activity) {

    val trash = Trash(Environment.getExternalStorageDirectory())

    /** PDFs open in the reader, pictures, audio, video and EPUB books in the Viewer plugin if it is there, everything else in another app. */
    fun open(file: File, folder: List<File>) {
        if (file.extension.equals("pdf", ignoreCase = true) || (Viewer.isEpub(file) && Viewer.readsBooks(activity))) ReaderActivity.open(activity, file)
        else if (!Viewer.open(activity, file, folder)) openWith(file)
    }

    fun openWith(file: File) {
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(FilesProvider.uriFor(file), FilesProvider.mimeOf(file))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivity(Intent.createChooser(intent, activity.getString(R.string.open_with))
                .putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(activity, OpenActivity::class.java))))
        } catch (e: ActivityNotFoundException) {
            toast(R.string.no_app)
        }
    }

    fun share(files: List<File>) {
        val onlyFiles = files.filter { it.isFile }
        if (onlyFiles.isEmpty()) return toast(R.string.share_folders)
        val uris = ArrayList<Uri>(onlyFiles.map(FilesProvider::uriFor))
        val mime = onlyFiles.map(FilesProvider::mimeOf).distinct().singleOrNull() ?: "*/*"
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
        intent.type = mime
        // ClipData carries the read grant to every URI, not only the first.
        intent.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            activity.startActivity(Intent.createChooser(intent, activity.getString(R.string.share)))
        } catch (e: ActivityNotFoundException) {
            toast(R.string.no_app)
        }
        if (onlyFiles.size < files.size) toast(R.string.share_folders)
    }

    fun newFolder(parent: File, onDone: () -> Unit) =
        askName(R.string.new_folder, "", R.string.create) { name -> FileOps.newFolder(parent, name).also { if (it == null) onDone() } }

    fun rename(file: File, onDone: () -> Unit) =
        askName(R.string.rename, file.name, R.string.rename) { name -> FileOps.rename(file, name).also { if (it == null) onDone() } }

    fun moveToTrash(files: List<File>, onDone: () -> Unit) {
        AlertDialog.Builder(activity)
            .setMessage(activity.resources.getQuantityString(R.plurals.delete_confirm, files.size, files.size))
            .setPositiveButton(R.string.delete) { _, _ ->
                val failed = trash.moveIn(files)
                if (failed.isEmpty()) toast(R.string.moved_to_trash)
                else toast(activity.getString(R.string.error_failed, failed.joinToString { it.name }))
                onDone()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Name prompt that stays open and shows the problem until the name works. */
    private fun askName(title: Int, initial: String, action: Int, apply: (String) -> OpError?) {
        val input = EditText(activity).apply {
            setText(initial)
            hint = activity.getString(R.string.name_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine()
            // Select the name without the extension, like most file managers.
            val dot = initial.lastIndexOf('.')
            if (dot > 0) setSelection(0, dot) else selectAll()
        }
        val box = FrameLayout(activity).apply {
            setPadding(activity.dp(20), activity.dp(8), activity.dp(20), 0)
            addView(input)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(action, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                when (apply(input.text.toString())) {
                    null -> dialog.dismiss()
                    OpError.INVALID_NAME -> input.error = activity.getString(R.string.error_name_invalid)
                    OpError.EXISTS -> input.error = activity.getString(R.string.error_name_exists)
                    OpError.FAILED -> input.error = activity.getString(R.string.error_failed, input.text)
                }
            }
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        input.requestFocus()
    }

    private fun toast(res: Int) = toast(activity.getString(res))
    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
