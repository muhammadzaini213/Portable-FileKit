package id.filekit.app.core

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * A file read like text (one char per byte), in small blocks, so that a large file does not
 * have to fit in memory. Not memory-mapped: a file cut off while it is read must end in an
 * exception, not in a crash. The file is closed when this object is collected.
 */
class FileBytes(file: File) : CharSequence {

    private val raf = RandomAccessFile(file, "r")
    override val length: Int = raf.length().let {
        if (it > Int.MAX_VALUE) { raf.close(); throw IOException("file over 2 GB") }
        it.toInt()
    }

    private val blocks = arrayOfNulls<ByteArray>(SLOTS)
    private val numbers = IntArray(SLOTS) { -1 }

    fun byte(index: Int): Int {
        if (index < 0 || index >= length) throw IndexOutOfBoundsException("$index of $length")
        val number = index / BLOCK
        val slot = number % SLOTS
        val block = if (numbers[slot] == number) blocks[slot]!! else load(number, slot)
        return block[index % BLOCK].toInt() and 0xFF
    }

    private fun load(number: Int, slot: Int): ByteArray {
        val block = blocks[slot] ?: ByteArray(BLOCK).also { blocks[slot] = it }
        numbers[slot] = -1
        val at = number.toLong() * BLOCK
        raf.seek(at)
        raf.readFully(block, 0, minOf(BLOCK.toLong(), length - at).toInt())
        numbers[slot] = number
        return block
    }

    /** A copy of [count] bytes from [start]. */
    fun copy(start: Int, count: Int): ByteArray {
        if (start < 0 || count < 0 || count > length - start) throw IndexOutOfBoundsException("$start+$count of $length")
        return ByteArray(count).also { raf.seek(start.toLong()); raf.readFully(it) }
    }

    override fun get(index: Int): Char = byte(index).toChar()

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
        val sb = StringBuilder(endIndex - startIndex)
        for (i in startIndex until endIndex) sb.append(get(i))
        return sb.toString()
    }

    private companion object {
        const val BLOCK = 16 * 1024
        const val SLOTS = 4
    }
}
