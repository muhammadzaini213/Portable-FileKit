package id.filekit.app.plugin.transfer

import java.net.InetAddress
import java.security.MessageDigest

/**
 * What the waiting device shows as a QR code or as text (spec/TRANSFER.md#the-code): where it
 * listens, the fingerprint of its certificate, and a secret for this one session.
 */
class Code(
    val hostSends: Boolean,
    val addresses: List<ByteArray>,
    val port: Int,
    val fingerprint: ByteArray,
    val secret: ByteArray,
) {
    init {
        require(addresses.size in 1..3 && addresses.all { it.size == 4 } && port in 1..65535)
        require(fingerprint.size == FINGERPRINT && secret.size == SECRET)
    }

    fun hosts(): List<InetAddress> = addresses.map(InetAddress::getByAddress)

    override fun toString(): String {
        val head = (VERSION shl 4) or ((addresses.size - 1) shl 1) or (if (hostSends) 1 else 0)
        var bytes = byteArrayOf(head.toByte())
        for (address in addresses) bytes += address
        bytes += byteArrayOf((port shr 8).toByte(), port.toByte())
        bytes += fingerprint
        bytes += secret
        return PREFIX + base32(bytes + sha256(bytes)[0])
    }

    companion object {
        const val PREFIX = "FILEKIT:"
        const val VERSION = 1
        const val FINGERPRINT = 12
        const val SECRET = 6
        // Crockford's alphabet: no I, L, O or U, so nothing looks like something else.
        private const val LETTERS = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

        private fun base32(bytes: ByteArray): String {
            val out = StringBuilder()
            var held = 0
            var bits = 0
            for (b in bytes) {
                held = (held shl 8) or (b.toInt() and 0xff)
                bits += 8
                while (bits >= 5) {
                    bits -= 5
                    out.append(LETTERS[(held shr bits) and 31])
                }
                held = held and ((1 shl bits) - 1)
            }
            if (bits > 0) out.append(LETTERS[(held shl (5 - bits)) and 31])
            return out.toString()
        }

        private fun unbase32(text: String): ByteArray? {
            val out = ArrayList<Byte>()
            var held = 0
            var bits = 0
            for (letter in text) {
                val value = LETTERS.indexOf(letter)
                if (value < 0) return null
                held = (held shl 5) or value
                bits += 5
                if (bits >= 8) {
                    bits -= 8
                    out += (held shr bits).toByte()
                }
                held = held and ((1 shl bits) - 1)
            }
            return if (bits < 5 && held == 0) out.toByteArray() else null
        }

        /** Null if it is not a whole FileKit code. Spaces, dashes and small letters are fine. */
        fun parse(text: String): Code? {
            var clean = text.filterNot { it.isWhitespace() || it == '-' }.uppercase()
            if (clean.length > 120) return null
            clean = clean.removePrefix(PREFIX).replace('O', '0').replace('I', '1').replace('L', '1')
            val all = unbase32(clean) ?: return null
            if (all.size < 2) return null
            val bytes = all.copyOf(all.size - 1)
            if (sha256(bytes)[0] != all.last()) return null
            val head = bytes[0].toInt() and 0xff
            val count = ((head shr 1) and 3) + 1
            if (head shr 4 != VERSION || head and 8 != 0 || count > 3) return null
            if (bytes.size != 1 + 4 * count + 2 + FINGERPRINT + SECRET) return null
            var at = 1
            fun take(n: Int) = bytes.copyOfRange(at, at + n).also { at += n }
            val addresses = List(count) { take(4) }
            val port = take(2).let { ((it[0].toInt() and 0xff) shl 8) or (it[1].toInt() and 0xff) }
            if (port == 0) return null
            return Code(head and 1 == 1, addresses, port, take(FINGERPRINT), take(SECRET))
        }
    }
}
