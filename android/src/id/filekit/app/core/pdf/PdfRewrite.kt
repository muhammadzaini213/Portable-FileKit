package id.filekit.app.core.pdf

import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream

/**
 * Writes a whole PDF again with every object it uses: pages, links, bookmarks and form fields
 * stay. Used to add or remove a password and to remove metadata, where [PdfOps] (which builds
 * a new document out of pages) would lose them.
 */
internal object PdfRewrite {

    private val METADATA_KEYS = setOf("Metadata", "PieceInfo", "LastModified")
    /** Who wrote a comment and when; a form field needs its /T. */
    private val COMMENT_KEYS = setOf("T", "M", "CreationDate", "NM")

    fun write(
        doc: PdfDoc,
        out: File,
        encryptor: PdfEncryptor? = null,
        dropMetadata: Boolean = false,
        checkCancelled: () -> Unit = {},
    ) {
        val root = doc.rootRef ?: throw PdfUnreadable("no catalog")
        val info = doc.infoRef.takeIf { !dropMetadata }
        val ids = HashMap<Int, Int>() // old id -> new id
        val order = ArrayList<Int>()
        fun newId(old: Int) = ids.getOrPut(old) { order += old; order.size }
        val rootId = newId(root.id)
        val infoId = info?.let { newId(it.id) }

        fun map(v: P): P = when (v) {
            is P.Ref -> P.Ref(newId(v.id))
            is P.Arr -> P.Arr(v.items.map { map(it) })
            is P.Dict -> {
                val comment = dropMetadata && isComment(doc, v)
                P.Dict(LinkedHashMap<String, P>().also { m ->
                    for ((k, x) in v.map) {
                        if (dropMetadata && k in METADATA_KEYS) continue
                        if (comment && k in COMMENT_KEYS) continue
                        m[k] = map(x)
                    }
                })
            }
            is P.Stream -> P.Stream(P.Dict((map(P.Dict(v.dict.map - "Length")) as P.Dict).map), v.data)
            else -> v
        }

        CountingStream(BufferedOutputStream(out.outputStream(), 1 shl 16)).use { o ->
            o.text("%PDF-1.7\n")
            o.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))
            val offsets = ArrayList<Long>()
            var i = 0
            while (i < order.size) { // grows while objects are read
                if (i % 64 == 0) checkCancelled()
                val old = order[i++]
                var value = map(doc.obj(old) ?: P.Null)
                if (old == root.id && encryptor != null) value = withExtension(value)
                if (encryptor != null) value = encryptor.encrypt(value)
                offsets += o.count
                o.text("$i 0 obj\n")
                PdfSerializer.writeValue(value, o)
                o.text("\nendobj\n")
            }
            if (encryptor != null) {
                offsets += o.count
                o.text("${offsets.size} 0 obj\n")
                PdfSerializer.writeValue(encryptor.dict, o)
                o.text("\nendobj\n")
            }
            val xref = o.count
            o.text("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
            for (off in offsets) o.text(off.toString().padStart(10, '0') + " 00000 n \n")
            o.text("trailer\n<< /Size ${offsets.size + 1} /Root $rootId 0 R")
            if (infoId != null) o.text(" /Info $infoId 0 R")
            if (encryptor != null) {
                val id = pdfHexString(encryptor.bytes(16)).raw
                o.text(" /Encrypt ${offsets.size} 0 R /ID [$id $id]")
            }
            o.text(" >>\nstartxref\n$xref\n%%EOF\n")
        }
    }

    private fun isComment(doc: PdfDoc, d: P.Dict): Boolean {
        val subtype = doc.name(d["Subtype"]) ?: return false
        return d["Rect"] != null && subtype != "Widget"
    }

    /** Tells PDF 1.7 readers that the file uses AES-256 (extension level 8). */
    private fun withExtension(root: P): P {
        val dict = root as? P.Dict ?: throw PdfUnreadable("bad catalog")
        val adbe = P.Dict(linkedMapOf("BaseVersion" to P.Name("1.7"), "ExtensionLevel" to P.Num("8")))
        return P.Dict(dict.map - "Version" + ("Extensions" to P.Dict(mapOf("ADBE" to adbe))))
    }

    private class CountingStream(private val out: OutputStream) : OutputStream() {
        var count = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
        override fun close() = out.close()
        fun text(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))
    }
}
