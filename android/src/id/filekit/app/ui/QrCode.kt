package id.filekit.app.ui

/**
 * Minimal QR code encoder (ISO/IEC 18004): byte mode, error correction level M,
 * versions 1–10 (up to 213 bytes, enough for a download link). Pure Kotlin, no Android
 * types, so it can be checked on the JVM. Used for the plugin sheet's "Show QR".
 */
object QrCode {

    /** Encodes [text] (UTF-8). Returns modules[y][x], true = dark, without the quiet zone. */
    fun encode(text: String): Array<BooleanArray> {
        val data = text.toByteArray(Charsets.UTF_8)
        val version = (1..MAX_VERSION).firstOrNull { capacityBits(it) >= headerBits(it) + data.size * 8 }
            ?: throw IllegalArgumentException("text too long for a QR code: ${data.size} bytes")
        val codewords = addErrorCorrection(version, dataCodewords(version, data))
        return Matrix(version).apply { draw(codewords) }.modules
    }

    private const val MAX_VERSION = 10

    // Error correction level M, per version: EC codewords per block, then (blocks, data
    // codewords per block) for group 1 and group 2.
    private val EC_PER_BLOCK = intArrayOf(10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
    private val GROUPS = arrayOf(
        intArrayOf(1, 16, 0, 0), intArrayOf(1, 28, 0, 0), intArrayOf(1, 44, 0, 0),
        intArrayOf(2, 32, 0, 0), intArrayOf(2, 43, 0, 0), intArrayOf(4, 27, 0, 0),
        intArrayOf(4, 31, 0, 0), intArrayOf(2, 38, 2, 39), intArrayOf(3, 36, 2, 37),
        intArrayOf(4, 43, 1, 44),
    )
    private val ALIGNMENT = arrayOf(
        intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22), intArrayOf(6, 26), intArrayOf(6, 30),
        intArrayOf(6, 34), intArrayOf(6, 22, 38), intArrayOf(6, 24, 42), intArrayOf(6, 26, 46),
        intArrayOf(6, 28, 50),
    )

    private fun groups(version: Int) = GROUPS[version - 1]
    private fun totalDataCodewords(version: Int) = groups(version).let { it[0] * it[1] + it[2] * it[3] }
    private fun capacityBits(version: Int) = totalDataCodewords(version) * 8
    private fun headerBits(version: Int) = 4 + if (version < 10) 8 else 16

    /** Mode, count, bytes, terminator, then pad bytes up to the version's data size. */
    private fun dataCodewords(version: Int, data: ByteArray): IntArray {
        val bits = BitBuffer()
        bits.append(0b0100, 4)
        bits.append(data.size, if (version < 10) 8 else 16)
        data.forEach { bits.append(it.toInt() and 0xFF, 8) }
        val capacity = capacityBits(version)
        bits.append(0, minOf(4, capacity - bits.size))
        bits.append(0, (8 - bits.size % 8) % 8)
        var pad = 0xEC
        while (bits.size < capacity) { bits.append(pad, 8); pad = pad xor (0xEC xor 0x11) }
        return bits.toBytes()
    }

    /** Splits into blocks, adds Reed–Solomon codewords, and interleaves (spec 7.6). */
    private fun addErrorCorrection(version: Int, data: IntArray): IntArray {
        val g = groups(version)
        val ec = EC_PER_BLOCK[version - 1]
        val divisor = rsDivisor(ec)
        val blocks = ArrayList<IntArray>()
        var offset = 0
        repeat(g[0]) { blocks += data.copyOfRange(offset, offset + g[1]); offset += g[1] }
        repeat(g[2]) { blocks += data.copyOfRange(offset, offset + g[3]); offset += g[3] }
        val ecBlocks = blocks.map { rsRemainder(it, divisor) }
        val out = ArrayList<Int>(data.size + ec * blocks.size)
        for (i in 0 until blocks.maxOf { it.size }) blocks.forEach { if (i < it.size) out += it[i] }
        for (i in 0 until ec) ecBlocks.forEach { out += it[i] }
        return out.toIntArray()
    }

    // GF(256) with the QR polynomial x^8 + x^4 + x^3 + x^2 + 1.
    private fun gfMul(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            z = z xor (((y ushr i) and 1) * x)
        }
        return z
    }

    /** Generator polynomial of [degree], highest coefficient first, leading 1 left out. */
    private fun rsDivisor(degree: Int): IntArray {
        val r = IntArray(degree).also { it[degree - 1] = 1 }
        var root = 1
        repeat(degree) {
            for (j in 0 until degree) {
                r[j] = gfMul(r[j], root)
                if (j + 1 < degree) r[j] = r[j] xor r[j + 1]
            }
            root = gfMul(root, 0x02)
        }
        return r
    }

    private fun rsRemainder(data: IntArray, divisor: IntArray): IntArray {
        val r = IntArray(divisor.size)
        for (b in data) {
            val factor = b xor r[0]
            System.arraycopy(r, 1, r, 0, r.size - 1)
            r[r.size - 1] = 0
            for (i in r.indices) r[i] = r[i] xor gfMul(divisor[i], factor)
        }
        return r
    }

    private class BitBuffer {
        private val bits = ArrayList<Boolean>()
        val size get() = bits.size
        fun append(value: Int, count: Int) { for (i in count - 1 downTo 0) bits += (value ushr i) and 1 == 1 }
        fun toBytes() = IntArray(bits.size / 8) { i -> (0 until 8).fold(0) { acc, j -> (acc shl 1) or if (bits[i * 8 + j]) 1 else 0 } }
    }

    private class Matrix(val version: Int) {
        val size = 17 + 4 * version
        val modules = Array(size) { BooleanArray(size) }
        private val function = Array(size) { BooleanArray(size) }

        fun draw(codewords: IntArray) {
            drawFunctionPatterns()
            placeData(codewords)
            // Pick the mask with the lowest penalty (spec 7.8.3).
            var best = 0
            var bestPenalty = Int.MAX_VALUE
            for (mask in 0 until 8) {
                applyMask(mask); drawFormat(mask)
                val p = penalty()
                if (p < bestPenalty) { best = mask; bestPenalty = p }
                applyMask(mask) // XOR again undoes it
            }
            applyMask(best); drawFormat(best)
        }

        private fun set(x: Int, y: Int, dark: Boolean) { modules[y][x] = dark; function[y][x] = true }

        private fun drawFunctionPatterns() {
            for (i in 0 until size) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
            finder(3, 3); finder(size - 4, 3); finder(3, size - 4)
            val pos = ALIGNMENT[version - 1]
            val last = pos.size - 1
            for (i in pos.indices) for (j in pos.indices) {
                if (i == 0 && j == 0 || i == 0 && j == last || i == last && j == 0) continue
                for (dy in -2..2) for (dx in -2..2) set(pos[i] + dx, pos[j] + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
            }
            drawFormat(0) // reserves the format areas; real bits come with the mask
            if (version >= 7) drawVersion()
        }

        private fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx; val y = cy + dy
                if (x !in 0 until size || y !in 0 until size) continue
                val d = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                set(x, y, d != 2 && d != 4)
            }
        }

        private fun drawFormat(mask: Int) {
            val data = (0b00 shl 3) or mask // level M = 00
            var rem = data
            repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
            val bits = ((data shl 10) or rem) xor 0x5412
            fun bit(i: Int) = (bits ushr i) and 1 == 1
            for (i in 0..5) set(8, i, bit(i))
            set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8))
            for (i in 9 until 15) set(14 - i, 8, bit(i))
            for (i in 0 until 8) set(size - 1 - i, 8, bit(i))
            for (i in 8 until 15) set(8, size - 15 + i, bit(i))
            set(8, size - 8, true) // the dark module
        }

        private fun drawVersion() {
            var rem = version
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val bits = (version shl 12) or rem
            for (i in 0 until 18) {
                val dark = (bits ushr i) and 1 == 1
                val a = size - 11 + i % 3
                val b = i / 3
                set(a, b, dark); set(b, a, dark)
            }
        }

        /** Zigzag from the bottom right, two columns at a time, skipping the timing column. */
        private fun placeData(codewords: IntArray) {
            var i = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (vert in 0 until size) for (j in 0..1) {
                    val x = right - j
                    val upward = (right + 1) and 2 == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!function[y][x] && i < codewords.size * 8) {
                        modules[y][x] = (codewords[i ushr 3] ushr (7 - (i and 7))) and 1 == 1
                        i++
                    }
                }
                right -= 2
            }
        }

        private fun applyMask(mask: Int) {
            for (y in 0 until size) for (x in 0 until size) {
                if (function[y][x]) continue
                val flip = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                }
                if (flip) modules[y][x] = !modules[y][x]
            }
        }

        private fun penalty(): Int {
            var p = 0
            fun line(get: (Int) -> Boolean) {
                var run = 1
                for (i in 1 until size) {
                    if (get(i) == get(i - 1)) run++ else { if (run >= 5) p += run - 2; run = 1 }
                }
                if (run >= 5) p += run - 2
                // Finder-like 1:1:3:1:1 with four light modules on one side.
                for (i in 0..size - 11) {
                    val core = get(i + 4) && !get(i + 5) && get(i + 6) && get(i + 7) && get(i + 8) && !get(i + 9) && get(i + 10)
                    val coreLeft = get(i) && !get(i + 1) && get(i + 2) && get(i + 3) && get(i + 4) && !get(i + 5) && get(i + 6)
                    if (core && (0..3).none { get(i + it) }) p += 40
                    if (coreLeft && (7..10).none { get(i + it) }) p += 40
                }
            }
            for (y in 0 until size) line { modules[y][it] }
            for (x in 0 until size) line { modules[it][x] }
            for (y in 0 until size - 1) for (x in 0 until size - 1) {
                val c = modules[y][x]
                if (c == modules[y][x + 1] && c == modules[y + 1][x] && c == modules[y + 1][x + 1]) p += 3
            }
            val dark = modules.sumOf { row -> row.count { it } }
            val total = size * size
            p += (kotlin.math.abs(dark * 100 / total - 50) / 5) * 10
            return p
        }
    }
}
