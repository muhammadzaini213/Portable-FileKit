package id.filekit.app.core.plugins

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import id.filekit.app.FilesProvider
import id.filekit.app.core.jobs.JobContext
import id.filekit.plugin.Protocol
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A plugin job that did not finish: [code] is a Protocol error code or one of FileKit's own. */
class PluginError(val code: String, detail: String = "") : RuntimeException(detail)

/**
 * Runs one conversion in a plugin's process (spec/PLUGINS.md#calling-a-plugin). Blocking: call
 * it from the job thread. The input gets a temporary read grant and the output (a file in the
 * job workspace) a temporary write grant; both are revoked afterwards. If the plugin process
 * dies, the job fails with "plugin_crashed" and FileKit keeps running.
 */
class PluginClient(private val context: Context, private val plugin: InstalledPlugin) {

    fun convert(
        input: File, inputFormat: String,
        output: File, outputFormat: String,
        options: Map<String, String>,
        ctx: JobContext,
        onProgress: (Float) -> Unit,
    ) {
        val jobId = UUID.randomUUID().toString()
        val inUri = FilesProvider.uriFor(input)
        val outUri = FilesProvider.uriFor(output)
        val thread = HandlerThread("plugin-${plugin.id}").apply { start() }
        val finished = CountDownLatch(1)
        var failure: PluginError? = null

        val replies = Messenger(Handler(thread.looper) { msg ->
            val data = msg.data
            if (data.getString(Protocol.KEY_JOB) == jobId) when (msg.what) {
                Protocol.MSG_PROGRESS -> onProgress(data.getFloat(Protocol.KEY_PROGRESS))
                Protocol.MSG_DONE -> finished.countDown()
                Protocol.MSG_ERROR -> {
                    failure = PluginError(data.getString(Protocol.KEY_CODE) ?: Protocol.ERROR_FAILED, data.getString(Protocol.KEY_DETAIL).orEmpty())
                    finished.countDown()
                }
            }
            true
        })

        val connected = CountDownLatch(1)
        var service: Messenger? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                service = Messenger(binder)
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                // The plugin process died (crash, out of memory, uninstalled).
                if (finished.count > 0) {
                    failure = PluginError(CRASHED)
                    finished.countDown()
                }
            }

            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        }

        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        context.grantUriPermission(plugin.packageName, inUri, flags)
        context.grantUriPermission(plugin.packageName, outUri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION or flags)
        val intent = Intent(Protocol.ACTION).setComponent(plugin.component)
        try {
            if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) throw PluginError(MISSING)
            try {
                if (!connected.await(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)) throw PluginError(CRASHED, "no answer")
                send(service, Protocol.MSG_RUN, replies, Bundle().apply {
                    putString(Protocol.KEY_JOB, jobId)
                    putParcelable(Protocol.KEY_INPUT, inUri)
                    putString(Protocol.KEY_INPUT_FORMAT, inputFormat)
                    putParcelable(Protocol.KEY_OUTPUT, outUri)
                    putString(Protocol.KEY_OUTPUT_FORMAT, outputFormat)
                    putBundle(Protocol.KEY_OPTIONS, Bundle().apply { options.forEach { (k, v) -> putString(k, v) } })
                })
                while (!finished.await(POLL_MS, TimeUnit.MILLISECONDS)) {
                    if (ctx.isCancelled) {
                        runCatching { send(service, Protocol.MSG_CANCEL, replies, Bundle().apply { putString(Protocol.KEY_JOB, jobId) }) }
                        output.delete()
                        ctx.checkCancelled()
                    }
                }
                failure?.let { output.delete(); throw it }
                if (!output.isFile || output.length() == 0L) throw PluginError(Protocol.ERROR_FAILED, "no output")
            } finally {
                runCatching { context.unbindService(connection) }
            }
        } finally {
            context.revokeUriPermission(inUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            context.revokeUriPermission(outUri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            thread.quitSafely()
        }
    }

    private fun send(to: Messenger?, what: Int, replyTo: Messenger, data: Bundle) {
        val target = to ?: throw PluginError(CRASHED)
        try {
            target.send(Message.obtain(null, what).apply { this.replyTo = replyTo; this.data = data })
        } catch (e: RemoteException) {
            throw PluginError(CRASHED, e.message.orEmpty())
        }
    }

    companion object {
        const val MISSING = "plugin_missing"
        const val CRASHED = "plugin_crashed"
        private const val CONNECT_TIMEOUT_S = 20L
        private const val POLL_MS = 200L
    }
}
