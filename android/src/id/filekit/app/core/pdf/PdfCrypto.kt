package id.filekit.app.core.pdf

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The password given does not open this PDF. */
class PdfWrongPassword : RuntimeException("wrong password")

/** What someone who opens the PDF with the open password may do. */
data class PdfPermissions(val print: Boolean = true, val copy: Boolean = true, val edit: Boolean = true) {
    /** /P value (ISO 32000-2, table 22). Copying for screen readers stays allowed. */
    fun bits(): Int {
        var p = -4
        if (!print) p = p and (1 shl 2 or (1 shl 11)).inv()
        if (!copy) p = p and (1 shl 4).inv()
        if (!edit) p = p and (1 shl 3 or (1 shl 5) or (1 shl 8) or (1 shl 10)).inv()
        return p
    }
}

/** Bytes of a PDF string token: "(…)" with escapes or "<…>" hex. */
internal fun pdfStringBytes(raw: String): ByteArray {
    val bytes = ByteArrayOutputStream(raw.length)
    if (raw.startsWith("<")) {
        val hex = raw.filter { Character.digit(it, 16) >= 0 }.let { if (it.length % 2 == 1) it + "0" else it }
        for (i in hex.indices step 2) bytes.write(Character.digit(hex[i], 16) * 16 + Character.digit(hex[i + 1], 16))
        return bytes.toByteArray()
    }
    val s = raw.removePrefix("(").removeSuffix(")")
    var i = 0
    while (i < s.length) {
        val c = s[i++]
        if (c == '\r') { // an unescaped line end always reads as LF
            if (i < s.length && s[i] == '\n') i++
            bytes.write('\n'.code)
            continue
        }
        if (c != '\\' || i >= s.length) { bytes.write(c.code); continue }
        when (val n = s[i++]) {
            'n' -> bytes.write('\n'.code)
            'r' -> bytes.write('\r'.code)
            't' -> bytes.write('\t'.code)
            'b' -> bytes.write(8)
            'f' -> bytes.write(12)
            '\r' -> if (i < s.length && s[i] == '\n') i++
            '\n' -> Unit
            in '0'..'7' -> {
                var v = n - '0'
                var k = 0
                while (k++ < 2 && i < s.length && s[i] in '0'..'7') v = v * 8 + (s[i++] - '0')
                bytes.write(v and 0xff)
            }
            else -> bytes.write(n.code)
        }
    }
    return bytes.toByteArray()
}

internal fun pdfHexString(data: ByteArray): P.Str {
    val sb = StringBuilder(data.size * 2 + 2).append('<')
    for (b in data) sb.append(HEX[b.toInt() shr 4 and 15]).append(HEX[b.toInt() and 15])
    return P.Str(sb.append('>').toString())
}

private const val HEX = "0123456789ABCDEF"

private fun aesCbc(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray, off: Int = 0, len: Int = data.size, pad: Boolean = false): ByteArray =
    Cipher.getInstance(if (pad) "AES/CBC/PKCS5Padding" else "AES/CBC/NoPadding").run {
        init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        doFinal(data, off, len)
    }

private fun rc4(key: ByteArray, data: ByteArray): ByteArray {
    val s = IntArray(256) { it }
    var j = 0
    for (i in 0..255) {
        j = (j + s[i] + (key[i % key.size].toInt() and 255)) and 255
        val t = s[i]; s[i] = s[j]; s[j] = t
    }
    val out = ByteArray(data.size)
    var a = 0
    var b = 0
    for (k in data.indices) {
        a = (a + 1) and 255
        b = (b + s[a]) and 255
        val t = s[a]; s[a] = s[b]; s[b] = t
        out[k] = (data[k].toInt() xor s[(s[a] + s[b]) and 255]).toByte()
    }
    return out
}

private fun utf8Password(password: String): ByteArray =
    Normalizer.normalize(password, Normalizer.Form.NFKC).toByteArray(Charsets.UTF_8).let { it.copyOf(minOf(it.size, 127)) }

/** Password hash of revision 6 (ISO 32000-2, algorithm 2.B); revision 5 is plain SHA-256. */
private fun hash(rev: Int, password: ByteArray, salt: ByteArray, user: ByteArray): ByteArray {
    var k = MessageDigest.getInstance("SHA-256").digest(password + salt + user)
    if (rev < 6) return k
    var i = 0
    var last = 0
    while (i < 64 || last > i - 32) {
        val one = password + k + user
        val block = ByteArray(one.size * 64)
        for (r in 0 until 64) one.copyInto(block, r * one.size)
        val e = aesCbc(Cipher.ENCRYPT_MODE, k.copyOf(16), k.copyOfRange(16, 32), block)
        val mod = (0 until 16).sumOf { e[it].toInt() and 255 } % 3
        k = MessageDigest.getInstance(arrayOf("SHA-256", "SHA-384", "SHA-512")[mod]).digest(e)
        last = e.last().toInt() and 255
        i++
    }
    return k.copyOf(32)
}

/** Reads PDFs protected with the standard handler: RC4 40–128 bit, AES-128 and AES-256. */
internal class PdfDecryptor(encrypt: P.Dict, id0: ByteArray, password: String, resolve: (P?) -> P?) {

    private enum class Method { NONE, RC4, AES128, AES256 }

    private val key: ByteArray
    private val strings: Method
    private val streams: Method
    private val encryptMetadata: Boolean

    init {
        fun int(k: String, default: Int) = (resolve(encrypt[k]) as? P.Num)?.raw?.toDoubleOrNull()?.toLong()?.toInt() ?: default
        fun bytes(k: String) = (resolve(encrypt[k]) as? P.Str)?.let { pdfStringBytes(it.raw) } ?: throw PdfUnreadable("bad encryption: $k")
        if ((resolve(encrypt["Filter"]) as? P.Name)?.v != "Standard") throw PdfUnreadable("unsupported encryption")
        val v = int("V", 0)
        val r = int("R", 0)
        encryptMetadata = (resolve(encrypt["EncryptMetadata"]) as? P.Bool)?.v ?: true
        when (v) {
            1, 2 -> { strings = Method.RC4; streams = Method.RC4 }
            4, 5 -> {
                val filters = resolve(encrypt["CF"]) as? P.Dict
                fun method(k: String): Method {
                    val name = (resolve(encrypt[k]) as? P.Name)?.v ?: return Method.NONE
                    if (name == "Identity") return Method.NONE
                    return when (((resolve(filters?.get(name)) as? P.Dict)?.let { resolve(it["CFM"]) } as? P.Name)?.v) {
                        "V2" -> Method.RC4
                        "AESV2" -> Method.AES128
                        "AESV3" -> Method.AES256
                        "None" -> Method.NONE
                        else -> throw PdfUnreadable("unsupported encryption")
                    }
                }
                strings = method("StrF")
                streams = method("StmF")
            }
            else -> throw PdfUnreadable("unsupported encryption")
        }
        val o = bytes("O")
        val u = bytes("U")
        key = if (v == 5) {
            if (o.size < 48 || u.size < 48) throw PdfUnreadable("bad encryption")
            aes256Key(r, utf8Password(password), o.copyOf(48), u.copyOf(48), bytes("OE"), bytes("UE"))
        } else {
            if (o.size < 32 || u.size < 16) throw PdfUnreadable("bad encryption")
            val n = when {
                v == 1 || r == 2 -> 5
                v == 4 -> 16
                else -> (int("Length", 40) / 8).coerceIn(5, 16)
            }
            legacyKey(r, n, password, o.copyOf(32), u, int("P", -4), id0)
        } ?: throw PdfWrongPassword()
    }

    private fun aes256Key(r: Int, pw: ByteArray, o: ByteArray, u: ByteArray, oe: ByteArray, ue: ByteArray): ByteArray? {
        if (oe.size < 32 || ue.size < 32) throw PdfUnreadable("bad encryption")
        val none = ByteArray(0)
        val zero = ByteArray(16)
        if (hash(r, pw, o.copyOfRange(32, 40), u).contentEquals(o.copyOf(32))) {
            return aesCbc(Cipher.DECRYPT_MODE, hash(r, pw, o.copyOfRange(40, 48), u), zero, oe, len = 32)
        }
        if (hash(r, pw, u.copyOfRange(32, 40), none).contentEquals(u.copyOf(32))) {
            return aesCbc(Cipher.DECRYPT_MODE, hash(r, pw, u.copyOfRange(40, 48), none), zero, ue, len = 32)
        }
        return null
    }

    private fun legacyKey(r: Int, n: Int, password: String, o: ByteArray, u: ByteArray, p: Int, id0: ByteArray): ByteArray? {
        fun md5(b: ByteArray) = MessageDigest.getInstance("MD5").digest(b)
        fun xored(key: ByteArray, x: Int) = ByteArray(key.size) { (key[it].toInt() xor x).toByte() }

        fun fromUser(padded: ByteArray): ByteArray? {
            var h = md5(padded + o + byteArrayOf(p.toByte(), (p shr 8).toByte(), (p shr 16).toByte(), (p shr 24).toByte()) + id0 +
                (if (r >= 4 && !encryptMetadata) ByteArray(4) { -1 } else ByteArray(0)))
            if (r >= 3) repeat(50) { h = md5(h.copyOf(n)) }
            val k = h.copyOf(n)
            if (r == 2) return k.takeIf { rc4(k, PAD).contentEquals(u.copyOf(32)) }
            var c = md5(PAD + id0)
            for (x in 0..19) c = rc4(xored(k, x), c)
            return k.takeIf { c.contentEquals(u.copyOf(16)) }
        }

        for (charset in listOf(Charsets.ISO_8859_1, Charsets.UTF_8)) {
            val padded = (password.toByteArray(charset) + PAD).copyOf(32)
            fromUser(padded)?.let { return it }
            var h = md5(padded) // as the owner password: it unlocks the open password
            if (r >= 3) repeat(50) { h = md5(h) }
            val k = h.copyOf(n)
            var user = o
            if (r == 2) user = rc4(k, user) else for (x in 19 downTo 0) user = rc4(xored(k, x), user)
            fromUser(user)?.let { return it }
        }
        return null
    }

    fun decrypt(num: Int, gen: Int, value: P): P = when (value) {
        is P.Stream -> {
            val type = (value.dict["Type"] as? P.Name)?.v
            val dict = strings(num, gen, value.dict) as P.Dict
            val filter = value.dict["Filter"]
            val ownFilter = filter == P.Name("Crypt") || (filter as? P.Arr)?.items?.firstOrNull() == P.Name("Crypt")
            when {
                type == "XRef" -> value
                ownFilter -> P.Stream(withoutCryptFilter(dict)) { value.data } // Identity in practice
                type == "Metadata" && !encryptMetadata -> P.Stream(dict) { value.data }
                else -> P.Stream(dict) { bytes(streams, num, gen, value.data) }
            }
        }
        else -> strings(num, gen, value)
    }

    private fun strings(num: Int, gen: Int, v: P): P = when (v) {
        is P.Str -> if (strings == Method.NONE) v else pdfHexString(bytes(strings, num, gen, pdfStringBytes(v.raw)))
        is P.Arr -> P.Arr(v.items.map { strings(num, gen, it) })
        is P.Dict -> P.Dict(v.map.mapValues { strings(num, gen, it.value) })
        else -> v
    }

    private fun withoutCryptFilter(dict: P.Dict): P.Dict {
        val map = LinkedHashMap(dict.map)
        for (k in listOf("Filter", "DecodeParms")) {
            val rest = (map[k] as? P.Arr)?.items?.drop(1).orEmpty()
            if (rest.isEmpty()) map.remove(k) else map[k] = P.Arr(rest)
        }
        return P.Dict(map)
    }

    private fun bytes(method: Method, num: Int, gen: Int, data: ByteArray): ByteArray {
        if (method == Method.NONE) return data
        val k = if (method == Method.AES256) key else {
            val salt = byteArrayOf(num.toByte(), (num shr 8).toByte(), (num shr 16).toByte(), gen.toByte(), (gen shr 8).toByte())
            val aes = if (method == Method.AES128) "sAlT".toByteArray(Charsets.ISO_8859_1) else ByteArray(0)
            MessageDigest.getInstance("MD5").digest(key + salt + aes).copyOf(minOf(key.size + 5, 16))
        }
        if (method == Method.RC4) return rc4(k, data)
        val len = (data.size - 16) / 16 * 16
        if (len <= 0) return ByteArray(0)
        val out = aesCbc(Cipher.DECRYPT_MODE, k, data.copyOf(16), data, 16, len)
        val pad = out.last().toInt() and 255 // some writers pad wrong: then keep every byte
        return if (pad in 1..16 && pad <= out.size) out.copyOf(out.size - pad) else out
    }

    private companion object {
        val PAD = intArrayOf(
            0x28, 0xBF, 0x4E, 0x5E, 0x4E, 0x75, 0x8A, 0x41, 0x64, 0x00, 0x4E, 0x56, 0xFF, 0xFA, 0x01, 0x08,
            0x2E, 0x2E, 0x00, 0xB6, 0xD0, 0x68, 0x3E, 0x80, 0x2F, 0x0C, 0xA9, 0xFE, 0x64, 0x53, 0x69, 0x7A,
        ).map { it.toByte() }.toByteArray()
    }
}

/** Protects a PDF with AES-256 (revision 6, PDF 2.0; opens in Acrobat X and newer readers). */
internal class PdfEncryptor(openPassword: String, ownerPassword: String, permissions: PdfPermissions) {

    private val random = SecureRandom()
    private val key = bytes(32)

    /** The /Encrypt dictionary; its own strings are never encrypted. */
    val dict: P.Dict

    init {
        val zero = ByteArray(16)
        fun entry(pw: ByteArray, user: ByteArray): Pair<ByteArray, ByteArray> {
            val check = bytes(8)
            val salt = bytes(8)
            return hash(6, pw, check, user) + check + salt to aesCbc(Cipher.ENCRYPT_MODE, hash(6, pw, salt, user), zero, key)
        }
        val (u, ue) = entry(utf8Password(openPassword), ByteArray(0))
        val (o, oe) = entry(utf8Password(ownerPassword), u)
        val p = permissions.bits()
        val perms = byteArrayOf(p.toByte(), (p shr 8).toByte(), (p shr 16).toByte(), (p shr 24).toByte(), -1, -1, -1, -1) +
            "Tadb".toByteArray(Charsets.ISO_8859_1) + bytes(4)
        val sealed = Cipher.getInstance("AES/ECB/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            doFinal(perms)
        }
        dict = P.Dict(linkedMapOf(
            "Filter" to P.Name("Standard"), "V" to P.Num("5"), "R" to P.Num("6"), "Length" to P.Num("256"),
            "P" to P.Num(p.toString()),
            "U" to pdfHexString(u), "UE" to pdfHexString(ue), "O" to pdfHexString(o), "OE" to pdfHexString(oe),
            "Perms" to pdfHexString(sealed), "EncryptMetadata" to P.Bool(true),
            "CF" to P.Dict(mapOf("StdCF" to P.Dict(linkedMapOf(
                "CFM" to P.Name("AESV3"), "AuthEvent" to P.Name("DocOpen"), "Length" to P.Num("32"),
            )))),
            "StmF" to P.Name("StdCF"), "StrF" to P.Name("StdCF"),
        ))
    }

    fun bytes(n: Int) = ByteArray(n).also { random.nextBytes(it) }

    fun encrypt(v: P): P = when (v) {
        is P.Str -> pdfHexString(seal(pdfStringBytes(v.raw)))
        is P.Arr -> P.Arr(v.items.map { encrypt(it) })
        is P.Dict -> P.Dict(v.map.mapValues { encrypt(it.value) })
        is P.Stream -> P.Stream(encrypt(v.dict) as P.Dict) { seal(v.data) }
        else -> v
    }

    private fun seal(data: ByteArray): ByteArray {
        val iv = bytes(16)
        return iv + aesCbc(Cipher.ENCRYPT_MODE, key, iv, data, pad = true)
    }
}
