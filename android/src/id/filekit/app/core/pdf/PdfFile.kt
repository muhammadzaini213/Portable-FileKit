package id.filekit.app.core.pdf

import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.OutputStream

/** An output stream that knows its position. */
internal class CountingStream(private val out: OutputStream) : OutputStream() {
    var count = 0L
        private set
    override fun write(b: Int) { out.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    override fun flush() = out.flush()
    override fun close() = out.close()
    fun text(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))
}

/** Writes a PDF object by object straight to disk; only the positions stay in memory. */
internal class PdfFile(file: File) : Closeable {

    private val out = CountingStream(BufferedOutputStream(file.outputStream(), 1 shl 16))
    private val offsets = arrayListOf(0L) // by object id; 0 = not written

    init {
        out.text("%PDF-1.7\n")
        out.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))
    }

    /** A new object id, to be written later in any order. */
    fun reserve(): Int { offsets += 0L; return offsets.size - 1 }

    fun put(id: Int, value: P) {
        begin(id)
        PdfSerializer.writeValue(value, out)
        out.text("\nendobj\n")
    }

    fun add(value: P): Int = reserve().also { put(it, value) }

    /** A stream whose size is not known before [write] is done. */
    fun addStream(dict: Map<String, P>, write: (OutputStream) -> Unit): Int {
        val id = reserve()
        val length = reserve()
        begin(id)
        PdfSerializer.writeValue(P.Dict(dict + ("Length" to P.Ref(length))), out)
        out.text("\nstream\n")
        val start = out.count
        write(object : OutputStream() { // must not close the file
            override fun write(b: Int) = out.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
        })
        val size = out.count - start
        out.text("\nendstream\nendobj\n")
        put(length, P.Num(size.toString()))
        return id
    }

    private fun begin(id: Int) {
        offsets[id] = out.count
        out.text("$id 0 obj\n")
    }

    fun finish(rootId: Int, infoId: Int? = null) {
        for (id in 1 until offsets.size) if (offsets[id] == 0L) put(id, P.Null)
        val xref = out.count
        out.text("xref\n0 ${offsets.size}\n0000000000 65535 f \n")
        for (id in 1 until offsets.size) out.text(offsets[id].toString().padStart(10, '0') + " 00000 n \n")
        out.text("trailer\n<< /Size ${offsets.size} /Root $rootId 0 R")
        if (infoId != null) out.text(" /Info $infoId 0 R")
        out.text(" >>\nstartxref\n$xref\n%%EOF\n")
    }

    override fun close() = out.close()
}
