package id.filekit.app.core.pdf

import java.io.OutputStream

/** PDF objects back to file syntax. */
internal object PdfSerializer {

    fun writeValue(v: P, out: OutputStream) {
        when (v) {
            is P.Null -> out.write("null".toByteArray())
            is P.Bool -> out.write((if (v.v) "true" else "false").toByteArray())
            is P.Num -> out.write(v.raw.toByteArray(Charsets.ISO_8859_1))
            is P.Name -> out.write(escapeName(v.v).toByteArray(Charsets.ISO_8859_1))
            is P.Str -> out.write(v.raw.toByteArray(Charsets.ISO_8859_1))
            is P.Ref -> out.write("${v.id} 0 R".toByteArray())
            is P.Arr -> {
                out.write("[".toByteArray())
                v.items.forEachIndexed { i, item ->
                    if (i > 0) out.write(" ".toByteArray())
                    writeValue(item, out)
                }
                out.write("]".toByteArray())
            }
            is P.Dict -> writeDict(v, out)
            is P.Stream -> {
                val data = v.data // read once: encrypting again would give other bytes
                val dict = LinkedHashMap(v.dict.map)
                dict["Length"] = P.Num(data.size.toString())
                writeDict(P.Dict(dict), out)
                out.write("\nstream\n".toByteArray())
                out.write(data)
                out.write("\nendstream".toByteArray())
            }
        }
    }

    private fun writeDict(d: P.Dict, out: OutputStream) {
        out.write("<<".toByteArray())
        for ((k, v) in d.map) {
            out.write(" ".toByteArray())
            out.write(escapeName(k).toByteArray(Charsets.ISO_8859_1))
            out.write(" ".toByteArray())
            writeValue(v, out)
        }
        out.write(" >>".toByteArray())
    }

    private fun escapeName(name: String): String {
        val sb = StringBuilder("/")
        for (c in name) {
            val code = c.code
            if (code in 33..126 && c !in "#()<>[]{}/%") sb.append(c)
            else sb.append(String.format("#%02X", code and 0xFF))
        }
        return sb.toString()
    }
}
