package id.filekit.app.core.transfer

import id.filekit.plugin.TransferException
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest

/** One file on offer. [path] is relative, with "/" between folders. */
class Item(val path: String, val size: Long)

class Offer(val device: String, val items: List<Item>) {
    val bytes: Long get() = items.sumOf { it.size }
}

/** Where the files to send come from. */
interface Outbox {
    val offer: Offer
    /** Null if the file cannot be read any more; the others still go. */
    fun open(index: Int): InputStream?
    fun moved(bytes: Long)
}

/** Where received files go. */
interface Inbox {
    /** Asks the person. An exception (no room, a bad name) refuses too. */
    fun accept(offer: Offer): Boolean
    /** Throws if there is no room or the place is gone: that ends the transfer. */
    fun create(index: Int): OutputStream
    /** [whole]: every byte came and the checksum fits. Otherwise the piece has to be thrown away. */
    fun finish(index: Int, whole: Boolean)
    fun moved(bytes: Long)
}

/** The conversation after both sides proved themselves (spec/TRANSFER.md#messages). */
object Wire {
    const val MOST_FILES = 10_000
    const val MOST_PATH = 1024
    private const val MOST_DEVICE = 80
    private const val CHUNK = 128 * 1024
    private const val FAILED = -1

    private fun text(out: DataOutputStream, value: String, most: Int) {
        val bytes = value.toByteArray()
        if (bytes.size > most) throw TransferException("name_too_long", value)
        out.writeShort(bytes.size)
        out.write(bytes)
    }

    private fun text(input: DataInputStream, most: Int): String {
        val size = input.readUnsignedShort()
        if (size > most) throw TransferException("protocol", "text of $size bytes")
        val bytes = ByteArray(size).also(input::readFully)
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            throw TransferException("protocol", "not UTF-8")
        }
    }

    /** Returns how many files arrived whole. */
    fun send(input: DataInputStream, out: DataOutputStream, outbox: Outbox, onAccepted: () -> Unit = {}): Int {
        val offer = outbox.offer
        if (offer.items.size !in 1..MOST_FILES) throw TransferException("too_many_files")
        text(out, offer.device.take(20), MOST_DEVICE)
        out.writeInt(offer.items.size)
        for (item in offer.items) {
            text(out, item.path, MOST_PATH)
            out.writeLong(item.size)
        }
        out.flush()
        if (input.readUnsignedByte() != 0) throw TransferException("refused")
        onAccepted()
        val chunk = ByteArray(CHUNK)
        offer.items.forEachIndexed { index, item ->
            val hash = MessageDigest.getInstance("SHA-256")
            var left = item.size
            // The other side expects exactly the size on offer; a file that changed is not sent.
            val whole = try {
                outbox.open(index)?.use { file ->
                    while (left > 0) {
                        val n = file.read(chunk, 0, minOf(left, chunk.size.toLong()).toInt())
                        if (n < 0) break
                        hash.update(chunk, 0, n)
                        writeChunk(out, chunk, n)
                        left -= n
                        outbox.moved(n.toLong())
                    }
                    left == 0L && file.read() < 0
                } ?: false
            } catch (e: Unsent) {
                throw e.cause as IOException
            } catch (e: IOException) {
                false
            }
            if (whole) {
                out.writeInt(0)
                out.write(hash.digest())
            } else {
                out.writeInt(FAILED)
            }
        }
        out.flush()
        return input.readInt()
    }

    /** A problem of the connection, unlike one of the file being read. */
    private class Unsent(cause: IOException) : IOException(cause)

    private fun writeChunk(out: DataOutputStream, chunk: ByteArray, size: Int) = try {
        out.writeInt(size)
        out.write(chunk, 0, size)
    } catch (e: IOException) {
        throw Unsent(e)
    }

    fun readOffer(input: DataInputStream): Offer {
        val device = text(input, MOST_DEVICE)
        val count = input.readInt()
        if (count !in 1..MOST_FILES) throw TransferException("protocol", "$count files")
        var total = 0L
        val items = List(count) {
            val path = text(input, MOST_PATH)
            val size = input.readLong()
            if (size < 0 || size > Long.MAX_VALUE - total) throw TransferException("protocol", "size $size")
            total += size
            Item(path, size)
        }
        return Offer(device, items)
    }

    /** Returns how many files arrived whole. */
    fun receive(input: DataInputStream, out: DataOutputStream, inbox: Inbox): Int {
        val offer = readOffer(input)
        val accepted = try {
            inbox.accept(offer)
        } catch (e: IOException) {
            out.writeByte(1)
            out.flush()
            throw e
        }
        out.writeByte(if (accepted) 0 else 1)
        out.flush()
        if (!accepted) throw TransferException("refused_here")
        val chunk = ByteArray(CHUNK)
        var whole = 0
        offer.items.forEachIndexed { index, item ->
            var good = false
            val file = inbox.create(index)
            try {
                file.use { good = receiveOne(input, it, item, chunk, inbox) }
            } finally {
                inbox.finish(index, good)
            }
            if (good) whole++
        }
        out.writeInt(whole)
        out.flush()
        return whole
    }

    private fun receiveOne(input: DataInputStream, file: OutputStream, item: Item, chunk: ByteArray, inbox: Inbox): Boolean {
        val hash = MessageDigest.getInstance("SHA-256")
        var left = item.size
        while (true) {
            val size = input.readInt()
            if (size == FAILED) return false
            if (size == 0) {
                val said = ByteArray(32).also(input::readFully)
                return left == 0L && MessageDigest.isEqual(said, hash.digest())
            }
            // Never more than was agreed to, whatever the other side says.
            if (size < 0 || size > chunk.size || size > left) throw TransferException("protocol", "chunk of $size bytes")
            input.readFully(chunk, 0, size)
            hash.update(chunk, 0, size)
            file.write(chunk, 0, size)
            left -= size
            inbox.moved(size.toLong())
        }
    }
}
