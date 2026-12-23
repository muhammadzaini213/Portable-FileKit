package id.filekit.app.plugin.transfer

import id.filekit.plugin.TransferException
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket

/** Addresses of the local network. */
object Lan {
    /** Never the mobile network, a VPN or this device itself. */
    private val NOT_LOCAL = listOf("rmnet", "r_rmnet", "ccmni", "pdp", "ppp", "wwan", "tun", "tap", "lo", "dummy", "docker", "veth", "br-", "virbr")
    /** Cables first, then Wi-Fi, then this phone's own hotspot. */
    private val ORDER = listOf("usb", "rndis", "eth", "en", "wlan", "wl")

    fun isLocal(address: InetAddress) = address is Inet4Address && (address.isSiteLocalAddress || address.isLinkLocalAddress)

    fun rank(name: String) = ORDER.indexOfFirst { name.startsWith(it) }.let { if (it < 0) ORDER.size else it }

    fun usable(name: String) = NOT_LOCAL.none { name.startsWith(it) }

    fun addresses(): List<InetAddress> = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        .filter { usable(it.name) && runCatching { it.isUp }.getOrDefault(false) }
        .sortedBy { rank(it.name) }
        .flatMap { it.inetAddresses.toList() }
        .filter(::isLocal)
        .take(3)
}

/** An encrypted connection to a device that proved itself. */
class Link(private val raw: Socket, private val socket: SSLSocket) : Closeable {
    val input = DataInputStream(BufferedInputStream(socket.inputStream, 64 * 1024))
    val output = DataOutputStream(BufferedOutputStream(socket.outputStream, 64 * 1024))

    /** How long to wait for the other side, in milliseconds. */
    fun patience(ms: Int) { socket.soTimeout = ms }

    /** Says goodbye first. */
    override fun close() { runCatching { socket.close() } }

    /** At once, also while another thread waits in it. */
    fun abort() { runCatching { raw.close() } }
}

private val MAGIC = "FKT1".toByteArray()

/** Waits for one device that knows the code. Everything stops with [close]. */
class Host(
    addresses: List<InetAddress>,
    hostSends: Boolean,
    private val local: (InetAddress) -> Boolean = Lan::isLocal,
) : Closeable {

    private val identity = Identity()
    private val secret = ByteArray(Code.SECRET).also { SecureRandom().nextBytes(it) }
    private val context = identity.context()
    private val listeners = mutableListOf<ServerSocket>()
    val code: Code

    private val found = LinkedBlockingQueue<Any>()
    private val taken = AtomicBoolean()
    private val wrong = AtomicInteger()
    /** Strangers can hold at most this many places, each for a few seconds. */
    private val places = Semaphore(4)
    private val threads = Executors.newCachedThreadPool { Thread(it, "transfer").apply { isDaemon = true } }
    private val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "transfer-clock").apply { isDaemon = true } }
    @Volatile private var closed = false

    init {
        val open = mutableListOf<InetAddress>()
        var port = 0
        for (address in addresses) {
            // Only on the addresses of the local network, not on every one there is.
            runCatching { ServerSocket().apply { bind(InetSocketAddress(address, port), 4) } }.onSuccess {
                listeners += it
                open += address
                port = it.localPort
            }
        }
        if (open.isEmpty()) throw TransferException("no_network")
        code = Code(hostSends, open.map { it.address }, port, identity.fingerprint, secret)
        for (listener in listeners) threads.execute { listen(listener) }
    }

    private fun listen(listener: ServerSocket) {
        while (!closed && !taken.get()) {
            val socket = try { listener.accept() } catch (e: IOException) { return }
            if (!local(socket.inetAddress) || !places.tryAcquire()) {
                runCatching { socket.close() }
                continue
            }
            threads.execute { try { greet(socket) } finally { places.release() } }
        }
    }

    private fun greet(raw: Socket) {
        var kept = false
        // Not only silent ones: a device that sends a byte now and then is cut off too.
        val end = clock.schedule({ runCatching { raw.close() } }, GREETING_MS, TimeUnit.MILLISECONDS)
        try {
            raw.soTimeout = GREETING_MS.toInt()
            raw.tcpNoDelay = true
            val socket = context.socketFactory.createSocket(raw, null, raw.port, true) as SSLSocket
            socket.useClientMode = false
            Identity.strict(socket)
            socket.startHandshake()
            val link = Link(raw, socket)
            val said = ByteArray(MAGIC.size + Code.SECRET).also(link.input::readFully)
            val right = MessageDigest.isEqual(said, MAGIC + secret)
            if (right && end.cancel(false) && taken.compareAndSet(false, true)) {
                link.output.writeByte(0)
                link.output.flush()
                kept = true
                found.put(link)
                return
            }
            link.output.writeByte(1)
            link.output.flush()
            if (!right && wrong.incrementAndGet() >= MOST_WRONG) found.put(TransferException("too_many_wrong"))
        } catch (e: Exception) {
            // Not somebody with the code: keep waiting.
        } finally {
            end.cancel(false)
            if (!kept) runCatching { raw.close() }
        }
    }

    /** The first device with the right code. Throws after [ms] milliseconds without one. */
    fun await(ms: Long = IDLE_MS): Link {
        val got = found.poll(ms, TimeUnit.MILLISECONDS)
        close()
        // Somebody who came at the very last moment is sent away.
        if (got !is Link) generateSequence { found.poll() }.forEach { (it as? Link)?.close() }
        return when (got) {
            is Link -> got
            is IOException -> throw got
            else -> throw TransferException("nobody_came")
        }
    }

    /** Closes the port. A connection that [await] gave stays. */
    override fun close() {
        if (closed) return
        closed = true
        taken.set(true) // whoever is still greeting is told no, not left waiting
        listeners.forEach { runCatching { it.close() } }
        clock.shutdown()
        threads.shutdown()
        found.offer(TransferException("cancelled"))
    }

    private companion object {
        const val GREETING_MS = 10_000L
        const val IDLE_MS = 5 * 60_000L
        const val MOST_WRONG = 3
    }
}

/** The device that read the code. */
object Guest {
    /**
     * [socketFor] makes an unconnected socket for an address: on Android one that goes over Wi-Fi
     * even when the phone prefers mobile data.
     */
    fun connect(
        code: Code,
        local: (InetAddress) -> Boolean = Lan::isLocal,
        socketFor: (InetAddress) -> Socket = { Socket() },
    ): Link {
        // A code from a stranger must not make this device call somewhere on the internet.
        val hosts = code.hosts().filter(local)
        if (hosts.isEmpty()) throw TransferException("not_local")
        val context = Identity.guestContext(code.fingerprint)
        var problem: TransferException? = null
        for (host in hosts) {
            val raw = try {
                socketFor(host).apply { connect(InetSocketAddress(host, code.port), 5_000) }
            } catch (e: IOException) {
                problem = problem ?: TransferException("not_reached", e.message)
                continue
            }
            try {
                raw.soTimeout = 15_000
                raw.tcpNoDelay = true
                val socket = context.socketFactory.createSocket(raw, null, code.port, true) as SSLSocket
                Identity.strict(socket)
                socket.startHandshake()
                val link = Link(raw, socket)
                link.output.write(MAGIC + code.secret)
                link.output.flush()
                if (link.input.readUnsignedByte() == 0) return link
                problem = TransferException("code_refused")
            } catch (e: SSLHandshakeException) {
                problem = TransferException("wrong_device", e.message)
            } catch (e: IOException) {
                problem = TransferException("not_reached", e.message)
            }
            runCatching { raw.close() }
        }
        throw problem ?: TransferException("not_reached")
    }
}
