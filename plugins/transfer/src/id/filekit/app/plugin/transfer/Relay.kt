package id.filekit.app.plugin.transfer

import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread

/** Carries bytes between FileKit's two pipes and the other device until both ends are closed. */
class Relay(private val link: Link, private val from: InputStream, private val to: OutputStream) {

    /** Blocks; [Link.abort] ends it early. */
    fun run() {
        link.patience(0) // FileKit watches the clock: only it knows whose turn it is.
        val coming = thread(name = "transfer-in", isDaemon = true) {
            runCatching { to.use { copy(link.input, it) } }
        }
        try {
            from.use { copy(it, link.output) }
            link.close()
        } catch (e: Exception) {
            link.abort()
        }
        coming.join()
    }

    private fun copy(source: InputStream, target: OutputStream) {
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = source.read(buffer)
            if (n < 0) return
            target.write(buffer, 0, n)
            // Nothing may wait here while the other side waits for it.
            if (n < buffer.size || source.available() == 0) target.flush()
        }
    }
}
