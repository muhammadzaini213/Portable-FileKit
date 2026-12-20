package id.filekit.app.core.plugins

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import id.filekit.app.R
import id.filekit.plugin.Protocol
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * "Install from file" (spec/PLUGINS.md#delivery): the user picks a plugin APK they got
 * from the Releases page. FileKit never downloads it. Before Android's own install screen
 * is shown, the APK must be a known FileKit plugin signed with the same key as FileKit,
 * otherwise the plugin permission would not let it be used anyway.
 */
object PluginInstaller {

    const val REQUEST_PICK_APK = 41
    private const val APK_MIME = "application/vnd.android.package-archive"
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    fun pick(activity: Activity) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(APK_MIME)
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(APK_MIME, "application/octet-stream"))
        activity.startActivityForResult(intent, REQUEST_PICK_APK)
    }

    /** Call from onActivityResult; true when the result was ours. */
    fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_PICK_APK) return false
        val uri = data?.data
        if (resultCode == Activity.RESULT_OK && uri != null) install(activity.applicationContext, uri)
        return true
    }

    private fun install(context: Context, uri: Uri) {
        toast(context, context.getString(R.string.plugin_installing))
        io.execute {
            val apk = File(context.cacheDir, "plugin-install/plugin.apk")
            try {
                apk.parentFile?.mkdirs()
                context.contentResolver.openInputStream(uri)?.use { input -> apk.outputStream().use { input.copyTo(it) } }
                    ?: throw IllegalStateException("cannot read")
                val info = archiveInfo(context, apk)
                val pkg = info?.packageName
                if (pkg == null || !pkg.startsWith(Protocol.PACKAGE_PREFIX)) {
                    return@execute toast(context, context.getString(R.string.plugin_not_plugin))
                }
                if (certificates(info).isEmpty() || certificates(info) != certificates(ownInfo(context))) {
                    return@execute toast(context, context.getString(R.string.plugin_wrong_key))
                }
                commit(context, apk, pkg)
            } catch (e: Exception) {
                toast(context, context.getString(R.string.plugin_install_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                apk.delete()
            }
        }
    }

    private fun commit(context: Context, apk: File, pkg: String) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(pkg)
            setSize(apk.length())
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("plugin.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val status = PendingIntent.getBroadcast(context, id, Intent(context, InstallReceiver::class.java), flags)
            session.commit(status.intentSender)
        }
    }

    @Suppress("DEPRECATION")
    private fun archiveInfo(context: Context, apk: File): PackageInfo? {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        return context.packageManager.getPackageArchiveInfo(apk.path, flags)
    }

    @Suppress("DEPRECATION")
    private fun ownInfo(context: Context): PackageInfo {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        return context.packageManager.getPackageInfo(context.packageName, flags)
    }

    /** SHA-256 of each signing certificate. */
    @Suppress("DEPRECATION")
    private fun certificates(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
        } else {
            info.signatures
        } ?: return emptySet()
        return signatures.map { sig ->
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    fun toast(context: Context, text: String) {
        main.post { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
    }
}

/** Status of a plugin install session: shows Android's confirm screen, then the result. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> {
                val pkg = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME).orEmpty()
                val name = Plugins.displayName(pkg.removePrefix(Protocol.PACKAGE_PREFIX))
                PluginInstaller.toast(context, context.getString(R.string.plugin_installed, name))
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> Unit // the user said no
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"
                PluginInstaller.toast(context, context.getString(R.string.plugin_install_failed, message))
            }
        }
    }
}
