package id.filekit.app.core.meta

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import id.filekit.app.core.image.MetadataStripper
import id.filekit.app.core.pdf.P
import id.filekit.app.core.pdf.PagePick
import id.filekit.app.core.pdf.PdfDoc
import id.filekit.app.core.pdf.PdfOps
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** One piece of metadata found in a file; [key] picks the label shown to the user. */
data class Found(val key: String, val value: String)

/** The file's format has no metadata remover yet (Ogg, MKV, HEIC …). */
class MetadataUnsupported : RuntimeException("metadata removal not supported for this format")

/**
 * Shows and removes metadata (#30): PDF document info and XMP, photo EXIF/GPS/XMP, audio
 * and video tags, cover art and recording location. Content is never re-encoded.
 */
object Metadata {

    val IMAGE = MetadataStripper.SUPPORTED
    private val ID3 = setOf("mp3")
    private val MP4 = setOf("aac", "mp4", "mov", "3gp")
    val SUPPORTED = IMAGE + ID3 + MP4 + setOf("pdf", "flac", "wav", "webm")

    fun supports(formatId: String?): Boolean = formatId in SUPPORTED

    // --- Show ------------------------------------------------------------------

    fun inspect(formatId: String, file: File): List<Found> = runCatching {
        when (formatId) {
            "pdf" -> pdf(file)
            in IMAGE -> image(file)
            "wav" -> riffInfo(file) + media(file)
            "webm" -> matroska(file)
            else -> media(file)
        }
    }.getOrDefault(emptyList())

    private fun pdf(file: File): List<Found> {
        val doc = PdfDoc(file)
        val (info, xmp) = doc.metadata()
        val out = mutableListOf<Found>()
        doc.dict(info)?.map?.forEach { (k, v) ->
            val text = (doc.resolve(v) as? P.Str)?.let { pdfText(it.raw) }?.trim().orEmpty()
            if (text.isEmpty()) return@forEach
            val key = when (k) {
                "Title" -> "title"; "Author" -> "author"; "Subject" -> "subject"; "Keywords" -> "keywords"
                "Creator" -> "creator"; "Producer" -> "producer"
                "CreationDate" -> "created"; "ModDate" -> "modified"
                else -> "other"
            }
            out += Found(key, if (key == "created" || key == "modified") pdfDate(text) else text)
        }
        if (xmp != null) out += Found("xmp", "")
        return out
    }

    private fun image(file: File): List<Found> {
        val exif = android.media.ExifInterface(file.path)
        val out = mutableListOf<Found>()
        fun tag(name: String) = exif.getAttribute(name)?.trim()?.takeIf { it.isNotEmpty() }
        val make = tag("Make")
        val model = tag("Model")
        val camera = if (make != null && model?.startsWith(make, true) == true) model
            else listOfNotNull(make, model).joinToString(" ")
        if (camera.isNotEmpty()) out += Found("camera", camera)
        (tag("DateTimeOriginal") ?: tag("DateTime"))?.let { out += Found("created", exifDate(it)) }
        val latLong = FloatArray(2)
        if (exif.getLatLong(latLong)) out += Found("location", "%.5f, %.5f".format(java.util.Locale.ROOT, latLong[0], latLong[1]))
        tag("Software")?.let { out += Found("software", it) }
        tag("Artist")?.let { out += Found("author", it) }
        tag("Copyright")?.let { out += Found("copyright", it) }
        tag("ImageDescription")?.let { out += Found("subject", it) }
        tag("UserComment")?.let { out += Found("comment", it) }
        if (out.isEmpty() && exif.getAttribute("ExifVersion") != null) out += Found("exif", "")
        if (tag("Xmp") != null) out += Found("xmp", "")
        return out
    }

    private fun media(file: File): List<Found> {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.path)
            val out = mutableListOf<Found>()
            fun add(key: String, code: Int) {
                r.extractMetadata(code)?.trim()?.takeIf { it.isNotEmpty() }?.let { out += Found(key, it) }
            }
            add("title", MediaMetadataRetriever.METADATA_KEY_TITLE)
            add("artist", MediaMetadataRetriever.METADATA_KEY_ARTIST)
            add("album", MediaMetadataRetriever.METADATA_KEY_ALBUM)
            add("author", MediaMetadataRetriever.METADATA_KEY_AUTHOR)
            add("composer", MediaMetadataRetriever.METADATA_KEY_COMPOSER)
            add("genre", MediaMetadataRetriever.METADATA_KEY_GENRE)
            add("year", MediaMetadataRetriever.METADATA_KEY_YEAR)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                ?.takeIf { it.isNotBlank() && !it.startsWith("1904") && !it.startsWith("1970") }
                ?.let { out += Found("created", it) }
            add("location", MediaMetadataRetriever.METADATA_KEY_LOCATION)
            if (r.embeddedPicture != null) out += Found("picture", "")
            return out
        } finally {
            r.release()
        }
    }

    /** WAV LIST/INFO tags; Android's reader does not show them. */
    private fun riffInfo(file: File): List<Found> {
        val out = mutableListOf<Found>()
        RandomAccessFile(file, "r").use { f ->
            if (f.length() < 12) return out
            var pos = 12L
            val ch = ByteArray(8)
            while (pos + 8 <= f.length()) {
                f.seek(pos); f.readFully(ch)
                val id = String(ch, 0, 4, Charsets.ISO_8859_1)
                val size = le32(ch, 4)
                if (id == "LIST" && size in 4..MAX_TAGS) {
                    val body = ByteArray(size.toInt()).also { f.readFully(it) }
                    if (String(body, 0, 4, Charsets.ISO_8859_1) == "INFO") {
                        var p = 4
                        while (p + 8 <= body.size) {
                            val sub = String(body, p, 4, Charsets.ISO_8859_1)
                            val len = le32(body, p + 4).toInt().coerceIn(0, body.size - p - 8)
                            val text = String(body, p + 8, len, Charsets.UTF_8).trimEnd('\u0000').trim()
                            val key = when (sub) {
                                "INAM" -> "title"; "IART" -> "artist"; "IPRD" -> "album"; "IGNR" -> "genre"
                                "ICRD" -> "created"; "ICMT" -> "comment"; "ISFT" -> "software"; "ICOP" -> "copyright"
                                else -> "other"
                            }
                            if (text.isNotEmpty()) out += Found(key, text)
                            p += 8 + len + (len and 1)
                        }
                    }
                } else if (id == "id3 " || id == "ID3 " || id == "bext" || id == "iXML") {
                    out += Found("other", id.trim())
                }
                pos += 8 + size + (size and 1)
            }
        }
        return out
    }

    /** WebM/Matroska: segment title and Tags; clusters are skipped by their size. */
    private fun matroska(file: File): List<Found> {
        val out = mutableListOf<Found>()
        RandomAccessFile(file, "r").use { f ->
            fun vint(keepMarker: Boolean): Long {
                val first = f.read()
                if (first <= 0) return -1
                var len = 1
                while (len <= 8 && first and (0x80 ushr (len - 1)) == 0) len++
                if (len > 8) return -1
                var v = if (keepMarker) first.toLong() else (first and (0xff ushr len)).toLong()
                repeat(len - 1) { v = (v shl 8) or f.read().toLong() }
                if (!keepMarker && v == (1L shl (7 * len)) - 1) return Long.MAX_VALUE // unknown size
                return v
            }
            fun walk(end: Long, depth: Int, onText: (Long, String) -> Unit) {
                while (f.filePointer < end) {
                    val id = vint(true)
                    val size = vint(false)
                    if (id < 0 || size < 0) return
                    val start = f.filePointer
                    when (id) {
                        0x18538067L, 0x1549A966L, 0x1254C367L, 0x7373L, 0x67C8L -> // containers
                            walk(if (size == Long.MAX_VALUE) end else minOf(end, start + size), depth + 1, onText)
                        0x1F43B675L -> if (size == Long.MAX_VALUE) return // live cluster: stop
                        0x7BA9L, 0x45A3L, 0x4487L, 0x5741L -> if (size <= 4096) {
                            val b = ByteArray(size.toInt()).also { f.readFully(it) }
                            onText(id, String(b, Charsets.UTF_8).trimEnd('\u0000'))
                        }
                    }
                    if (size == Long.MAX_VALUE) return
                    f.seek(start + size)
                }
            }
            var name: String? = null
            walk(f.length(), 0) { id, text ->
                when (id) {
                    0x7BA9L -> out += Found("title", text)
                    0x5741L -> out += Found("software", text)
                    0x45A3L -> name = text.uppercase()
                    0x4487L -> {
                        val key = when (name) {
                            "TITLE" -> "title"; "ARTIST" -> "artist"; "ALBUM" -> "album"; "GENRE" -> "genre"
                            "DATE", "DATE_RECORDED", "DATE_RELEASED" -> "created"; "COMMENT" -> "comment"
                            "ENCODER", "DURATION" -> null
                            else -> "other"
                        }
                        if (key != null && text.isNotBlank()) out += Found(key, text)
                    }
                }
            }
        }
        return out.distinct()
    }

    // --- Remove ----------------------------------------------------------------

    /** Writes [input] without metadata to [output]; the content is copied as it is. */
    fun strip(formatId: String, input: File, output: File, isCancelled: () -> Boolean) {
        when {
            formatId == "pdf" -> PdfDoc(input).let { doc -> PdfOps.write(output, doc.pages().indices.map { PagePick(doc, it) }) }
            formatId in IMAGE -> output.outputStream().use { MetadataStripper.strip(formatId, input, it) }
            // "aac" is both raw ADTS (.aac, ID3 tags only) and MP4 audio (.m4a).
            formatId in ID3 || (formatId == "aac" && input.extension.equals("aac", true)) ->
                output.outputStream().use { id3(input, it) }
            formatId == "flac" -> output.outputStream().use { flac(input, it) }
            formatId == "wav" -> output.outputStream().use { wav(input, it) }
            formatId in MP4 -> {
                remux(input, output, if (formatId == "3gp") MediaMuxer.OutputFormat.MUXER_OUTPUT_3GPP
                    else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4, isCancelled)
                RandomAccessFile(output, "rw").use { blankMp4(it, 0, it.length()) }
            }
            formatId == "webm" -> remux(input, output, MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM, isCancelled)
            else -> throw MetadataUnsupported()
        }
    }

    /** MP3 / ADTS: drop the ID3v2 tag at the start, and the ID3v1 / APE tags at the end. */
    private fun id3(input: File, out: OutputStream) {
        RandomAccessFile(input, "r").use { f ->
            var start = 0L
            val head = ByteArray(10)
            while (true) { // some files carry more than one ID3v2 tag
                f.seek(start)
                if (f.read(head) != 10 || head[0] != 'I'.code.toByte() || head[1] != 'D'.code.toByte() || head[2] != '3'.code.toByte()) break
                val size = (head[6].toLong() and 0x7f shl 21) or (head[7].toLong() and 0x7f shl 14) or
                    (head[8].toLong() and 0x7f shl 7) or (head[9].toLong() and 0x7f)
                val footer = if (head[5].toInt() and 0x10 != 0) 10 else 0
                start += 10 + size + footer
            }
            var end = f.length()
            if (end - start >= 128) {
                f.seek(end - 128)
                val tag = ByteArray(3).also { f.readFully(it) }
                if (String(tag, Charsets.ISO_8859_1) == "TAG") end -= 128
            }
            if (end - start >= 32) { // APEv2 footer
                f.seek(end - 32)
                val footer = ByteArray(32).also { f.readFully(it) }
                if (String(footer, 0, 8, Charsets.ISO_8859_1) == "APETAGEX") {
                    val size = le32(footer, 12)
                    val hasHeader = footer[23].toInt() and 0x80 != 0
                    end -= size + if (hasHeader) 32 else 0
                }
            }
            if (end <= start) throw IOException("no audio after the tags")
            copyRange(f, start, end, out)
        }
    }

    /** FLAC: keep STREAMINFO, SEEKTABLE and CUESHEET; drop comments, pictures and padding. */
    private fun flac(input: File, out: OutputStream) {
        DataInputStream(input.inputStream().buffered()).use { inp ->
            val magic = ByteArray(4).also { inp.readFully(it) }
            if (String(magic, Charsets.ISO_8859_1) != "fLaC") throw IOException("not a FLAC file")
            val kept = mutableListOf<Pair<Int, ByteArray>>()
            while (true) {
                val header = inp.readInt()
                val last = header ushr 31 == 1
                val type = (header ushr 24) and 0x7f
                val body = ByteArray(header and 0xffffff).also { inp.readFully(it) }
                if (type == 0 || type == 3 || type == 5) kept += type to body
                if (last) break
            }
            if (kept.firstOrNull()?.first != 0) throw IOException("FLAC without STREAMINFO")
            out.write(magic)
            kept.forEachIndexed { i, (type, body) ->
                val flag = if (i == kept.lastIndex) 0x80 else 0
                out.write(byteArrayOf((flag or type).toByte(), (body.size ushr 16).toByte(), (body.size ushr 8).toByte(), body.size.toByte()))
                out.write(body)
            }
            inp.copyTo(out)
        }
    }

    /** WAV: keep fmt, fact and data; drop LIST/INFO, id3, bext, iXML and others. */
    private fun wav(input: File, out: OutputStream) {
        RandomAccessFile(input, "r").use { f ->
            val head = ByteArray(12).also { f.readFully(it) }
            if (String(head, 0, 4, Charsets.ISO_8859_1) != "RIFF" || String(head, 8, 4, Charsets.ISO_8859_1) != "WAVE") {
                throw MetadataUnsupported() // RF64 / broken
            }
            val chunks = mutableListOf<Triple<String, Long, Long>>() // id, body offset, body size
            var pos = 12L
            val ch = ByteArray(8)
            while (pos + 8 <= f.length()) {
                f.seek(pos)
                f.readFully(ch)
                val id = String(ch, 0, 4, Charsets.ISO_8859_1)
                val size = le32(ch, 4)
                val body = minOf(size, f.length() - pos - 8)
                if (id == "fmt " || id == "fact" || id == "data") chunks += Triple(id, pos + 8, body)
                pos += 8 + size + (size and 1)
            }
            if (chunks.none { it.first == "data" } || chunks.none { it.first == "fmt " }) throw IOException("WAV without fmt or data")
            val total = 4 + chunks.sumOf { 8 + it.third + (it.third and 1) }
            out.write("RIFF".toByteArray(Charsets.ISO_8859_1)); out.write(le32bytes(total)); out.write("WAVE".toByteArray(Charsets.ISO_8859_1))
            for ((id, offset, size) in chunks) {
                out.write(id.toByteArray(Charsets.ISO_8859_1)); out.write(le32bytes(size))
                copyRange(f, offset, offset + size, out)
                if (size and 1L == 1L) out.write(0)
            }
        }
    }

    /** MP4/M4A/MOV/3GP/WebM: copy the audio and video samples into a fresh container. */
    private fun remux(input: File, output: File, format: Int, isCancelled: () -> Boolean) {
        val ex = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            ex.setDataSource(input.path)
            if (ex.trackCount == 0) throw java.io.EOFException("no tracks") // cut off or damaged
            muxer = MediaMuxer(output.path, format)
            val map = IntArray(ex.trackCount) { -1 }
            var maxSample = 1 shl 20
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (!mime.startsWith("audio/") && !mime.startsWith("video/")) continue
                if (mime.startsWith("video/") && f.containsKey(MediaFormat.KEY_ROTATION)) {
                    muxer.setOrientationHint(f.getInteger(MediaFormat.KEY_ROTATION))
                }
                if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxSample = maxOf(maxSample, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                map[i] = muxer.addTrack(f)
                ex.selectTrack(i)
            }
            if (map.all { it < 0 }) throw MetadataUnsupported()
            muxer.start()
            val buf = ByteBuffer.allocateDirect(maxSample)
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (isCancelled()) throw id.filekit.app.core.jobs.CancelledException()
                val track = ex.sampleTrackIndex
                if (track < 0) break
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                val key = ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                info.set(0, size, ex.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(map[track], buf, info)
                ex.advance()
            }
            muxer.stop()
        } catch (e: IllegalStateException) {
            throw MetadataUnsupported() // a codec the muxer cannot store (ALAC, AC-3 …)
        } catch (e: IllegalArgumentException) {
            throw MetadataUnsupported()
        } finally {
            runCatching { muxer?.release() }
            ex.release()
        }
    }

    /**
     * MediaMuxer writes its own metadata: the time of the job and the Android version.
     * Zero the times and turn the metadata boxes into free space, so no offset moves.
     */
    private fun blankMp4(f: RandomAccessFile, from: Long, to: Long) {
        var pos = from
        while (pos + 8 <= to) {
            f.seek(pos)
            var size = f.readInt().toLong() and 0xffffffffL
            val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.ISO_8859_1)
            var head = 8L
            if (size == 1L) { size = f.readLong(); head = 16 }
            if (size == 0L) size = to - pos
            if (size < head || pos + size > to) return
            when (type) {
                "moov", "trak", "mdia" -> blankMp4(f, pos + head, pos + size)
                "mvhd", "tkhd", "mdhd" -> {
                    val version = f.read()
                    f.skipBytes(3)
                    f.write(ByteArray(if (version == 1) 16 else 8)) // creation and modification time
                }
                "udta", "meta" -> {
                    f.write(ByteArray((size - head).toInt()))
                    f.seek(pos + 4)
                    f.write("free".toByteArray(Charsets.ISO_8859_1))
                }
            }
            pos += size
        }
    }

    // --- Helpers ---------------------------------------------------------------

    private fun copyRange(f: RandomAccessFile, from: Long, to: Long, out: OutputStream) {
        f.seek(from)
        val buf = ByteArray(64 * 1024)
        var left = to - from
        while (left > 0) {
            val n = f.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) break
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun le32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xff) or (b[off + 1].toLong() and 0xff shl 8) or
            (b[off + 2].toLong() and 0xff shl 16) or (b[off + 3].toLong() and 0xff shl 24)

    private fun le32bytes(v: Long) = byteArrayOf(v.toByte(), (v ushr 8).toByte(), (v ushr 16).toByte(), (v ushr 24).toByte())

    /** A PDF text string: literal "(…)" with escapes or hex "<…>", PDFDocEncoding or UTF-16BE. */
    internal fun pdfText(raw: String): String {
        val bytes = java.io.ByteArrayOutputStream()
        if (raw.startsWith("<")) {
            val hex = raw.trim('<', '>').filter { it.isLetterOrDigit() }.let { if (it.length % 2 == 1) it + "0" else it }
            hex.chunked(2).forEach { bytes.write(it.toInt(16)) }
        } else {
            val s = raw.removePrefix("(").removeSuffix(")")
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c != '\\' || i + 1 >= s.length) { bytes.write(c.code and 0xff); i++; continue }
                val n = s[i + 1]
                i += 2
                when (n) {
                    'n' -> bytes.write('\n'.code); 'r' -> bytes.write('\r'.code); 't' -> bytes.write('\t'.code)
                    'b' -> bytes.write(8); 'f' -> bytes.write(12)
                    '\r' -> if (i < s.length && s[i] == '\n') i++
                    '\n' -> Unit
                    in '0'..'7' -> {
                        var v = n - '0'
                        var k = 0
                        while (k < 2 && i < s.length && s[i] in '0'..'7') { v = v * 8 + (s[i] - '0'); i++; k++ }
                        bytes.write(v and 0xff)
                    }
                    else -> bytes.write(n.code and 0xff)
                }
            }
        }
        val b = bytes.toByteArray()
        return when {
            b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte() -> String(b, 2, b.size - 2, Charsets.UTF_16BE)
            b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte() -> String(b, 3, b.size - 3, Charsets.UTF_8)
            else -> String(b, Charsets.ISO_8859_1)
        }
    }

    /** EXIF "2024:12:31 23:59:59" → "2024-12-31 23:59". */
    private fun exifDate(s: String): String =
        if (s.length >= 16 && s[4] == ':' && s[7] == ':') "${s.substring(0, 4)}-${s.substring(5, 7)}-${s.substring(8, 10)} ${s.substring(11, 16)}" else s

    private const val MAX_TAGS = 1L shl 20

    /** "D:20241231235959+07'00'" → "2024-12-31 23:59". */
    private fun pdfDate(s: String): String {
        val d = s.removePrefix("D:").filter { it.isDigit() }
        if (d.length < 8) return s
        val time = if (d.length >= 12) " ${d.substring(8, 10)}:${d.substring(10, 12)}" else ""
        return "${d.substring(0, 4)}-${d.substring(4, 6)}-${d.substring(6, 8)}$time"
    }
}
