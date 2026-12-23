package id.filekit.app.core.transfer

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
import android.os.ParcelFileDescriptor
import id.filekit.app.core.plugins.InstalledPlugin
import id.filekit.app.core.plugins.PluginClient
import id.filekit.plugin.Protocol
import id.filekit.plugin.TransferException
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * An encrypted connection to another device, made by the Transfer plugin (spec/TRANSFER.md). FileKit
 * itself has no network access: it writes to one pipe and reads from another. [link] blocks, so it
 * runs on a thread of its own; [cancel] ends everything from any thread.
 */
class Tunnel(private val context: Context, private val plugin: InstalledPlugin) : Closeable {
    private val job = UUID.randomUUID().toString()
    private val thread = HandlerThread("transfer-replies").apply { start() }
    private val connected = CountDownLatch(1)
    private val linked = CountDownLatch(1)
    private val done = CountDownLatch(1)
    @Volatile private var service: Messenger? = null
    @Volatile private var problem: String? = null
    @Volatile private var onCode: (String) -> Unit = {}
    private var bound = false

    lateinit var input: DataInputStream
        private set
    lateinit var output: DataOutputStream
        private set

    private val replies = Messenger(Handler(thread.looper) { msg ->
        val data = msg.data
        if (data.getString(Protocol.KEY_JOB) == job) when (msg.what) {
            Protocol.MSG_CODE -> data.getString(Protocol.KEY_TEXT)?.let(onCode)
            Protocol.MSG_LINKED -> linked.countDown()
            Protocol.MSG_DONE -> done.countDown()
            Protocol.MSG_ERROR -> fail(data.getString(Protocol.KEY_CODE) ?: Protocol.ERROR_FAILED)
        }
        true
    })

    private fun fail(code: String) {
        if (problem == null) problem = code
        connected.countDown()
        linked.countDown()
        done.countDown()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            service = Messenger(binder)
            connected.countDown()
        }
        override fun onServiceDisconnected(name: ComponentName) = fail(PluginClient.CRASHED)
        override fun onBindingDied(name: ComponentName) = fail(PluginClient.CRASHED)
    }

    /** With a [code] calls the device that shows it; without one waits, and hands the code to show to [showCode]. */
    fun link(sends: Boolean, code: String?, showCode: (String) -> Unit = {}) {
        onCode = showCode
        synchronized(this) {
            problem?.let { throw TransferException(it) }
            bound = context.bindService(Intent(Protocol.ACTION).setComponent(plugin.component), connection, Context.BIND_AUTO_CREATE)
        }
        if (!bound) throw TransferException(PluginClient.MISSING)
        if (!connected.await(20, TimeUnit.SECONDS)) fail(PluginClient.CRASHED)
        problem?.let { throw TransferException(it) }
        val (from, ours) = ParcelFileDescriptor.createPipe()
        val (theirs, to) = ParcelFileDescriptor.createPipe()
        output = DataOutputStream(ParcelFileDescriptor.AutoCloseOutputStream(ours).buffered(64 * 1024))
        input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(theirs).buffered(64 * 1024))
        try {
            tell(Protocol.MSG_LINK, Bundle().apply {
                putString(Protocol.KEY_JOB, job)
                putBoolean(Protocol.KEY_SENDS, sends)
                putString(Protocol.KEY_TEXT, code)
                putParcelable(Protocol.KEY_FROM, from)
                putParcelable(Protocol.KEY_TO, to)
            })
        } finally {
            // The plugin has its own copies; a pipe only ends when every copy is closed.
            from.close()
            to.close()
        }
        linked.await()
        problem?.let { throw TransferException(it) }
    }

    private fun tell(what: Int, data: Bundle) {
        try {
            service?.send(Message.obtain(null, what).apply { replyTo = replies; this.data = data })
        } catch (e: Exception) {
            throw TransferException(PluginClient.CRASHED, e.message)
        }
    }

    /** [reason] is what [link] and the pipes fail with. */
    fun cancel(reason: String = Protocol.ERROR_CANCELLED) {
        fail(reason)
        runCatching { tell(Protocol.MSG_CANCEL, Bundle().apply { putString(Protocol.KEY_JOB, job) }) }
        unbind()
    }

    /** Why it ended, if somebody ended it or the plugin gave up. */
    val reason: String? get() = problem

    /** Lets the last bytes reach the other device, then lets go of the plugin. */
    override fun close() {
        if (::output.isInitialized) {
            runCatching { output.close() }
            runCatching { input.close() }
            done.await(5, TimeUnit.SECONDS)
        }
        unbind()
        thread.quitSafely()
    }

    @Synchronized private fun unbind() {
        if (bound) runCatching { context.unbindService(connection) }
        bound = false
    }
}
