package id.filekit.app.plugin.transfer

import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import id.filekit.plugin.Protocol
import id.filekit.plugin.TransferException
import java.io.Closeable
import java.net.InetAddress
import java.net.Socket
import kotlin.concurrent.thread

/**
 * The only part of FileKit that may use the network (spec/TRANSFER.md). It makes one encrypted
 * connection to a device on the same network, and carries bytes between it and FileKit. Which
 * files these are, and where they go, stays in FileKit. No connection outlives the screen in
 * FileKit: when that lets go of the service, everything is closed.
 */
class TransferPluginService : Service() {

    /** One connection at a time. */
    private class Session(val job: String, val replyTo: Messenger?) {
        @Volatile var ended = false
        private val open = mutableListOf<() -> Unit>()

        /** [close] runs when the session ends; at once if it has already. */
        @Synchronized fun onEnd(close: () -> Unit) { if (ended) close() else open += close }
        fun end() {
            val all = synchronized(this) { ended = true; open.toList().also { open.clear() } }
            all.forEach { runCatching(it) }
        }

        fun reply(what: Int, vararg pairs: Pair<String, String>) {
            val data = Bundle().apply { putString(Protocol.KEY_JOB, job); pairs.forEach { (k, v) -> putString(k, v) } }
            runCatching { replyTo?.send(Message.obtain(null, what).apply { this.data = data }) }
        }
    }

    private var session: Session? = null

    // Main thread. Messages come only from apps with FileKit's key (the service's permission).
    private val messenger = Messenger(Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            Protocol.MSG_DESCRIBE -> runCatching {
                msg.replyTo?.send(Message.obtain(null, Protocol.MSG_DESCRIPTION).apply {
                    data = Bundle().apply {
                        putInt(Protocol.KEY_API, Protocol.API)
                        putString(Protocol.KEY_VERSION, packageManager.getPackageInfo(packageName, 0).versionName)
                        putStringArray(Protocol.KEY_CONVERTERS, emptyArray())
                    }
                })
            }
            Protocol.MSG_LINK -> start(msg.data, msg.replyTo)
            Protocol.MSG_CANCEL -> session?.takeIf { it.job == msg.data.getString(Protocol.KEY_JOB) }?.end()
        }
        true
    })

    override fun onBind(intent: Intent): IBinder = messenger.binder

    override fun onDestroy() {
        session?.end()
        super.onDestroy()
    }

    @Suppress("DEPRECATION") // the typed getParcelable needs Android 13
    private fun start(data: Bundle, replyTo: Messenger?) {
        val job = data.getString(Protocol.KEY_JOB) ?: return
        val from = data.getParcelable<ParcelFileDescriptor>(Protocol.KEY_FROM) ?: return
        val to = data.getParcelable<ParcelFileDescriptor>(Protocol.KEY_TO) ?: return from.close()
        session?.end()
        val mine = Session(job, replyTo).also { session = it }
        val sends = data.getBoolean(Protocol.KEY_SENDS)
        val text = data.getString(Protocol.KEY_TEXT)
        thread(name = "transfer-session") {
            try {
                val link = if (text == null) wait(mine, sends) else call(mine, sends, text)
                mine.onEnd(link::abort)
                mine.reply(Protocol.MSG_LINKED)
                Relay(
                    link,
                    ParcelFileDescriptor.AutoCloseInputStream(from),
                    ParcelFileDescriptor.AutoCloseOutputStream(to),
                ).run()
                mine.reply(Protocol.MSG_DONE)
            } catch (e: Exception) {
                val code = if (mine.ended) Protocol.ERROR_CANCELLED else (e as? TransferException)?.code ?: Protocol.ERROR_FAILED
                mine.reply(Protocol.MSG_ERROR, Protocol.KEY_CODE to code, Protocol.KEY_DETAIL to e.message.orEmpty())
            } finally {
                mine.end()
                runCatching { from.close() }
                runCatching { to.close() }
            }
        }
    }

    private fun wait(session: Session, sends: Boolean): Link {
        val host = Host(Lan.addresses(), sends)
        session.onEnd((host as Closeable)::close)
        session.reply(Protocol.MSG_CODE, Protocol.KEY_TEXT to host.code.toString())
        return host.await()
    }

    private fun call(session: Session, sends: Boolean, text: String): Link {
        val code = Code.parse(text) ?: throw TransferException("bad_code")
        // One sends, the other receives.
        if (code.hostSends == sends) throw TransferException(if (sends) "both_send" else "both_receive")
        return Guest.connect(code) { host -> socketFor(host).also { session.onEnd { it.close() } } }
    }

    /**
     * Android prefers mobile data when the Wi-Fi has no internet, and a VPN may take everything.
     * The network that [host] is directly on is the right one. None is found for this phone's own
     * hotspot, where a plain socket works.
     */
    private fun socketFor(host: InetAddress): Socket {
        val manager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        @Suppress("DEPRECATION")
        val network = manager.allNetworks.firstOrNull { network ->
            val can = manager.getNetworkCapabilities(network) ?: return@firstOrNull false
            val local = can.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || can.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            local && !can.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                manager.getLinkProperties(network)?.routes.orEmpty().any { !it.isDefaultRoute && it.matches(host) }
        }
        return Socket().also { socket -> network?.let { runCatching { it.bindSocket(socket) } } }
    }
}
