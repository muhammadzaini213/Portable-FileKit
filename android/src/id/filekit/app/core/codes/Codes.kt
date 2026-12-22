package id.filekit.app.core.codes

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.MultiFormatReader
import com.google.zxing.MultiFormatWriter
import com.google.zxing.NotFoundException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.multi.GenericMultipleBarcodeReader
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/** The kinds of code FileKit makes (spec/CODES.md). */
enum class CodeFormat(val id: String, val zxing: BarcodeFormat) {
    QR("qr", BarcodeFormat.QR_CODE),
    EAN13("ean13", BarcodeFormat.EAN_13),
    EAN8("ean8", BarcodeFormat.EAN_8),
    UPCA("upca", BarcodeFormat.UPC_A),
    CODE128("code128", BarcodeFormat.CODE_128),
    CODE39("code39", BarcodeFormat.CODE_39);

    val bars get() = this != QR

    companion object {
        fun of(id: String?) = entries.firstOrNull { it.id == id } ?: QR
    }
}

enum class Ecc(val zxing: ErrorCorrectionLevel) { L(ErrorCorrectionLevel.L), M(ErrorCorrectionLevel.M), Q(ErrorCorrectionLevel.Q), H(ErrorCorrectionLevel.H) }

/** Why a text cannot be a code: [code] names the sentence, [detail] fills it in. */
class CodeProblem(val code: String, val detail: String = "") : IllegalArgumentException("$code $detail")

/** A code as modules: dark[y * width + x]; the quiet zone is included. */
class Modules(val width: Int, val height: Int, val dark: BooleanArray) {
    operator fun get(x: Int, y: Int) = dark[y * width + x]
}

/** A code found in a picture; [format] is an id of [FORMAT_IDS]. */
data class Found(val format: String, val text: String)

/** What the content of a code is, for what can be done with it. */
sealed class Content {
    data class Link(val url: String) : Content()
    data class Wifi(val ssid: String, val password: String, val security: String, val hidden: Boolean) : Content()
    data class Contact(val name: String, val phones: List<String>, val emails: List<String>, val org: String) : Content()
    data class Email(val to: String, val subject: String, val body: String) : Content()
    data class Phone(val number: String) : Content()
    data class Text(val text: String) : Content()
}

/**
 * Making and reading QR codes and barcodes with ZXing. The same rules as codes.rs in the desktop
 * app (spec/CODES.md); the checks of both use the same contents and expect the same results.
 */
object Codes {
    const val QUIET_QR = 4
    const val QUIET_BARS = 10
    /** Bars are this much of the code's width high. */
    const val BAR_HEIGHT = 0.4
    const val MAX_TEXT = 80
    const val MIN_CONTRAST = 3.0
    const val MAX_HISTORY = 200

    /** ZXing's names to FileKit's, for every format the reader knows. */
    val FORMAT_IDS = mapOf(
        BarcodeFormat.QR_CODE to "qr", BarcodeFormat.EAN_13 to "ean13", BarcodeFormat.EAN_8 to "ean8",
        BarcodeFormat.UPC_A to "upca", BarcodeFormat.UPC_E to "upce", BarcodeFormat.CODE_128 to "code128",
        BarcodeFormat.CODE_39 to "code39", BarcodeFormat.CODE_93 to "code93", BarcodeFormat.ITF to "itf",
        BarcodeFormat.CODABAR to "codabar", BarcodeFormat.DATA_MATRIX to "datamatrix",
        BarcodeFormat.PDF_417 to "pdf417", BarcodeFormat.AZTEC to "aztec",
    )

    // --- Check digits ---------------------------------------------------------------

    /** The check digit of EAN-13, EAN-8 and UPC-A for the digits before it. */
    fun checkDigit(digits: String): Int {
        // From the right, the digit next to the check digit counts three times, then one, then three…
        var sum = 0
        digits.reversed().forEachIndexed { i, c -> sum += (c - '0') * if (i % 2 == 0) 3 else 1 }
        return (10 - sum % 10) % 10
    }

    private val CODE39_CHARS = ('0'..'9').joinToString("") + ('A'..'Z').joinToString("") + " -.\$/+%"

    /**
     * The content that goes into the code: a check digit is added when it is missing and checked
     * when it is there. Throws [CodeProblem] for what does not fit the format.
     */
    fun prepare(text: String, format: CodeFormat): String {
        if (text.isEmpty()) throw CodeProblem("empty")
        val lengths = when (format) {
            CodeFormat.EAN13 -> 12
            CodeFormat.EAN8 -> 7
            CodeFormat.UPCA -> 11
            else -> 0
        }
        if (lengths > 0) {
            if (!text.all { it in '0'..'9' }) throw CodeProblem("digits")
            if (text.length != lengths && text.length != lengths + 1) throw CodeProblem("length", "$lengths")
            val check = checkDigit(text.substring(0, lengths))
            if (text.length == lengths) return text + check
            if (text.last() - '0' != check) throw CodeProblem("check", "$check")
            return text
        }
        when (format) {
            CodeFormat.CODE128 -> {
                if (text.length > MAX_TEXT) throw CodeProblem("too_long", "$MAX_TEXT")
                text.firstOrNull { it.code !in 32..126 }?.let { throw CodeProblem("chars", it.toString()) }
            }
            CodeFormat.CODE39 -> {
                if (text.length > MAX_TEXT) throw CodeProblem("too_long", "$MAX_TEXT")
                text.firstOrNull { it !in CODE39_CHARS }?.let { throw CodeProblem("chars", it.toString()) }
            }
            else -> if (text.toByteArray(Charsets.UTF_8).size > 2000) throw CodeProblem("too_long", "2000")
        }
        return text
    }

    // --- Making ---------------------------------------------------------------------

    /** The modules of a code, one per module, with the quiet zone. */
    fun modules(content: String, format: CodeFormat, ecc: Ecc = Ecc.M): Modules {
        val text = prepare(content, format)
        val hints = mutableMapOf<EncodeHintType, Any>(EncodeHintType.MARGIN to if (format.bars) QUIET_BARS else QUIET_QR)
        if (format == CodeFormat.QR) {
            hints[EncodeHintType.ERROR_CORRECTION] = ecc.zxing
            hints[EncodeHintType.CHARACTER_SET] = "UTF-8"
        }
        val matrix = try {
            MultiFormatWriter().encode(text, format.zxing, 0, if (format.bars) 1 else 0, hints)
        } catch (e: com.google.zxing.WriterException) {
            throw CodeProblem("too_long", "")
        } catch (e: IllegalArgumentException) {
            throw CodeProblem("chars", e.message.orEmpty())
        }
        val w = matrix.width
        val h = if (format.bars) max(1, (w * BAR_HEIGHT).roundToInt()) else matrix.height
        return Modules(w, h, BooleanArray(w * h) { matrix.get(it % w, if (format.bars) 0 else it / w) })
    }

    /** Whole pixels for each module, so that the image is at most [size] wide (and at least one per module). */
    fun scale(modules: Modules, size: Int) = max(1, size / modules.width)

    /** ARGB pixels of the code, [scale] pixels for each module. */
    fun pixels(modules: Modules, scale: Int, dark: Int, light: Int): IntArray {
        val w = modules.width * scale
        return IntArray(w * modules.height * scale) { p -> if (modules[p % w / scale, p / w / scale]) dark else light }
    }

    private fun hex(argb: Int) = String.format(Locale.ROOT, "#%06X", argb and 0xFFFFFF)

    /** The code as SVG, [size] pixels wide; each row's dark modules side by side become one rectangle. */
    fun svg(modules: Modules, size: Int, dark: Int, light: Int): String {
        val scale = size.toDouble() / modules.width
        val height = (modules.height * scale).roundToInt()
        val out = StringBuilder()
        out.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        out.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"$size\" height=\"$height\" viewBox=\"0 0 ${modules.width} ${modules.height}\" shape-rendering=\"crispEdges\">\n")
        out.append("<rect width=\"${modules.width}\" height=\"${modules.height}\" fill=\"${hex(light)}\"/>\n")
        out.append("<path fill=\"${hex(dark)}\" d=\"")
        runs(modules) { x, y, w -> out.append("M$x ${y}h${w}v1h-${w}z") }
        out.append("\"/>\n</svg>\n")
        return out.toString()
    }

    /** Each row's dark modules side by side, as (x, y, width). */
    private fun runs(modules: Modules, each: (Int, Int, Int) -> Unit) {
        for (y in 0 until modules.height) {
            var x = 0
            while (x < modules.width) {
                if (!modules[x, y]) { x++; continue }
                val start = x
                while (x < modules.width && modules[x, y]) x++
                each(start, y, x - start)
            }
        }
    }

    /** The code as a one-page PDF, [size] pixels at 300 dpi wide, drawn with rectangles. */
    fun pdf(modules: Modules, size: Int, dark: Int, light: Int): ByteArray {
        val unit = size * 72.0 / 300 / modules.width
        val pw = modules.width * unit
        val ph = modules.height * unit
        fun n(v: Double) = String.format(Locale.ROOT, "%.3f", v).trimEnd('0').trimEnd('.')
        fun rgb(argb: Int) = listOf(16, 8, 0).joinToString(" ") { n(((argb shr it) and 0xFF) / 255.0) }
        val draw = StringBuilder()
        draw.append("${rgb(light)} rg 0 0 ${n(pw)} ${n(ph)} re f\n${rgb(dark)} rg\n")
        runs(modules) { x, y, w -> draw.append("${n(x * unit)} ${n(ph - (y + 1) * unit)} ${n(w * unit)} ${n(unit)} re\n") }
        draw.append("f\n")
        val content = draw.toString().toByteArray(Charsets.ISO_8859_1)
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${n(pw)} ${n(ph)}] /Contents 4 0 R /Resources << >> >>",
        )
        val out = ByteArrayOutputStream()
        val offsets = mutableListOf<Int>()
        fun write(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        write("%PDF-1.4\n")
        objects.forEachIndexed { i, body ->
            offsets += out.size()
            write("${i + 1} 0 obj\n$body\nendobj\n")
        }
        offsets += out.size()
        write("4 0 obj\n<< /Length ${content.size} >>\nstream\n")
        out.write(content)
        write("\nendstream\nendobj\n")
        val xref = out.size()
        write("xref\n0 5\n0000000000 65535 f \n")
        offsets.forEach { write(String.format(Locale.ROOT, "%010d 00000 n \n", it)) }
        write("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        return out.toByteArray()
    }

    // --- Colours ----------------------------------------------------------------------

    private fun luminance(argb: Int): Double {
        fun channel(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(argb shr 16 and 0xFF) + 0.7152 * channel(argb shr 8 and 0xFF) + 0.0722 * channel(argb and 0xFF)
    }

    /** The contrast of two colours as WCAG counts it: 1 to 21. */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (kotlin.math.min(la, lb) + 0.05)
    }

    /** Readers expect dark modules on a light ground, with enough difference between them. */
    fun hardToScan(dark: Int, light: Int) = contrast(dark, light) < MIN_CONTRAST || luminance(dark) > luminance(light)

    // --- Contents -----------------------------------------------------------------

    private fun wifiEscape(s: String) = s.replace(Regex("""([\\;,:"])"""), """\\$1""")
    private fun vcardEscape(s: String) = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace("\n", "\\n")

    /** [security] is WPA, WEP or nopass. */
    fun wifi(ssid: String, password: String, security: String, hidden: Boolean): String {
        val type = if (password.isEmpty()) "nopass" else security
        val pass = if (type == "nopass") "" else "P:${wifiEscape(password)};"
        return "WIFI:T:$type;S:${wifiEscape(ssid)};$pass${if (hidden) "H:true;" else ""};"
    }

    fun contact(name: String, phone: String, email: String, org: String): String {
        val lines = mutableListOf("BEGIN:VCARD", "VERSION:3.0", "N:${vcardEscape(name)};;;;", "FN:${vcardEscape(name)}")
        if (org.isNotEmpty()) lines += "ORG:${vcardEscape(org)}"
        if (phone.isNotEmpty()) lines += "TEL:${vcardEscape(phone)}"
        if (email.isNotEmpty()) lines += "EMAIL:${vcardEscape(email)}"
        lines += "END:VCARD"
        return lines.joinToString("\n")
    }

    private fun percent(s: String): String {
        val out = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code || c.toChar() in "-._~") out.append(c.toChar())
            else out.append(String.format(Locale.ROOT, "%%%02X", c))
        }
        return out.toString()
    }

    fun email(to: String, subject: String, body: String): String {
        val query = listOfNotNull(subject.takeIf { it.isNotEmpty() }?.let { "subject=${percent(it)}" }, body.takeIf { it.isNotEmpty() }?.let { "body=${percent(it)}" })
        return "mailto:$to" + if (query.isEmpty()) "" else "?" + query.joinToString("&")
    }

    /** Spaces and dashes go; the rest stays as typed. */
    fun phone(number: String) = "tel:" + number.filter { it.isDigit() || it == '+' || it == '*' || it == '#' }

    /** A link without a scheme gets https://. */
    fun link(url: String): String {
        val trimmed = url.trim()
        return if (Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(trimmed)) trimmed else "https://$trimmed"
    }

    /** Fields of "A:b;C:d;;" with backslash escapes, as in WIFI: and MECARD:. */
    private fun fields(body: String): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        var key = StringBuilder()
        var value = StringBuilder()
        var inValue = false
        var i = 0
        while (i < body.length) {
            val c = body[i]
            when {
                c == '\\' && i + 1 < body.length -> { (if (inValue) value else key).append(body[i + 1]); i++ }
                c == ':' && !inValue -> inValue = true
                c == ';' -> {
                    if (key.isNotEmpty()) out += key.toString().uppercase(Locale.ROOT) to value.toString()
                    key = StringBuilder(); value = StringBuilder(); inValue = false
                }
                else -> (if (inValue) value else key).append(c)
            }
            i++
        }
        if (key.isNotEmpty()) out += key.toString().uppercase(Locale.ROOT) to value.toString()
        return out
    }

    private fun vcardUnescape(s: String) = s.replace("\\n", "\n").replace("\\N", "\n").replace("\\,", ",").replace("\\;", ";").replace("\\\\", "\\")

    /** What a code's text is. Only http and https are links; nothing is ever opened by itself. */
    fun classify(text: String): Content {
        val t = text.trim()
        val lower = t.lowercase(Locale.ROOT)
        when {
            lower.startsWith("http://") || lower.startsWith("https://") -> return Content.Link(t)
            lower.startsWith("wifi:") -> {
                val f = fields(t.substring(5)).toMap()
                return Content.Wifi(f["S"].orEmpty(), f["P"].orEmpty(), f["T"].orEmpty().ifEmpty { "nopass" }, f["H"].equals("true", true))
            }
            lower.startsWith("begin:vcard") -> {
                val lines = t.split(Regex("\r?\n")).filter { it.isNotBlank() }
                fun values(key: String) = lines.filter { it.substringBefore(':').substringBefore(';').equals(key, true) }
                    .map { vcardUnescape(it.substringAfter(':')) }
                val name = values("FN").firstOrNull() ?: values("N").firstOrNull()?.split(';')?.filter { it.isNotEmpty() }?.reversed()?.joinToString(" ").orEmpty()
                return Content.Contact(name, values("TEL"), values("EMAIL"), values("ORG").firstOrNull().orEmpty().replace(";", " ").trim())
            }
            lower.startsWith("mecard:") -> {
                val f = fields(t.substring(7))
                val name = f.firstOrNull { it.first == "N" }?.second.orEmpty().split(',').reversed().joinToString(" ").trim()
                return Content.Contact(name, f.filter { it.first == "TEL" }.map { it.second }, f.filter { it.first == "EMAIL" }.map { it.second }, f.firstOrNull { it.first == "ORG" }?.second.orEmpty())
            }
            lower.startsWith("mailto:") -> {
                val rest = t.substring(7)
                val query = rest.substringAfter('?', "").split('&').associate { it.substringBefore('=').lowercase(Locale.ROOT) to decodeQuery(it.substringAfter('=', "")) }
                return Content.Email(decodeQuery(rest.substringBefore('?')), query["subject"].orEmpty(), query["body"].orEmpty())
            }
            lower.startsWith("matmsg:") -> {
                val f = fields(t.substring(7)).toMap()
                return Content.Email(f["TO"].orEmpty(), f["SUB"].orEmpty(), f["BODY"].orEmpty())
            }
            lower.startsWith("tel:") -> return Content.Phone(t.substring(4))
        }
        return Content.Text(text)
    }

    /** %XX in a mailto: address or query; "+" stays a plus (RFC 6068). */
    private fun decodeQuery(s: String): String {
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < s.length) {
            val hexPair = if (s[i] == '%' && i + 2 < s.length) s.substring(i + 1, i + 3) else null
            if (hexPair != null && hexPair.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' }) {
                bytes.write(hexPair.toInt(16))
                i += 3
            } else {
                val b = s[i].toString().toByteArray(Charsets.UTF_8)
                bytes.write(b, 0, b.size)
                i++
            }
        }
        return bytes.toString("UTF-8")
    }

    // --- Lists ----------------------------------------------------------------------

    /** One CSV line: commas, and quotes around a field that has them ("" is a quote). */
    fun csvFields(line: String): List<String> {
        val out = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (quoted) {
                if (c == '"' && i + 1 < line.length && line[i + 1] == '"') { field.append('"'); i++ }
                else if (c == '"') quoted = false
                else field.append(c)
            } else when (c) {
                '"' -> quoted = true
                ',' -> { out += field.toString(); field.setLength(0) }
                else -> field.append(c)
            }
            i++
        }
        out += field.toString()
        return out
    }

    /**
     * The codes of a list: one per line, or with [csv] "name,content" per line (a first line
     * "name,content" is a header). Empty lines are skipped. Returns (name, content); the name is
     * empty when the file is named after the content.
     */
    fun list(text: String, csv: Boolean): List<Pair<String, String>> {
        val lines = text.split(Regex("\r?\n")).filter { it.isNotBlank() }
        if (!csv) return lines.map { "" to it.trim() }
        val rows = lines.map(::csvFields)
        val body = if (rows.firstOrNull()?.map { it.trim().lowercase(Locale.ROOT) } == listOf("name", "content")) rows.drop(1) else rows
        return body.map { if (it.size >= 2) it[0].trim() to it.drop(1).joinToString(",").trim() else "" to it[0].trim() }
    }

    /** A file name for a code: [name], or else the start of [content], without what file names cannot have. */
    fun fileName(name: String, content: String): String {
        val base = name.ifBlank { content }.replace(Regex("""[\\/:*?"<>|\x00-\x1F]"""), " ").replace(Regex("\\s+"), " ").trim()
            .removePrefix("https ").removePrefix("http ").trim().take(40).trim().trimEnd('.')
        return base.ifEmpty { "code" }
    }

    // --- Reading --------------------------------------------------------------------

    /** Grey values as ZXing reads them; it may turn them to find bars that stand upright. */
    private class Luma(private val data: ByteArray, width: Int, height: Int) : LuminanceSource(width, height) {
        override fun getRow(y: Int, row: ByteArray?): ByteArray {
            val out = if (row != null && row.size >= width) row else ByteArray(width)
            System.arraycopy(data, y * width, out, 0, width)
            return out
        }
        override fun getMatrix() = data
        override fun isCropSupported() = true
        override fun crop(left: Int, top: Int, w: Int, h: Int): LuminanceSource {
            val part = ByteArray(w * h)
            for (y in 0 until h) System.arraycopy(data, (top + y) * width + left, part, y * w, w)
            return Luma(part, w, h)
        }
        override fun isRotateSupported() = true
        override fun rotateCounterClockwise(): LuminanceSource {
            val turned = ByteArray(data.size)
            for (y in 0 until height) for (x in 0 until width) turned[(width - 1 - x) * height + y] = data[y * width + x]
            return Luma(turned, height, width)
        }
    }

    private val HINTS = mapOf(
        DecodeHintType.TRY_HARDER to true,
        DecodeHintType.POSSIBLE_FORMATS to FORMAT_IDS.keys.toList(),
        DecodeHintType.CHARACTER_SET to "UTF-8",
    )

    /** Every code in a picture of grey values (one byte for each pixel), each once. */
    fun read(grey: ByteArray, width: Int, height: Int, harder: Boolean = true): List<Found> {
        val reader = MultiFormatReader()
        val hints = if (harder) HINTS else HINTS - DecodeHintType.TRY_HARDER
        reader.setHints(hints)
        val results = try {
            GenericMultipleBarcodeReader(reader).decodeMultiple(BinaryBitmap(HybridBinarizer(Luma(grey, width, height))), hints).toList()
        } catch (e: NotFoundException) {
            emptyList()
        }
        return results.mapNotNull { r -> FORMAT_IDS[r.barcodeFormat]?.let { Found(it, r.text) } }.distinct()
    }

    /** [read] for ARGB pixels. */
    fun readArgb(argb: IntArray, width: Int, height: Int): List<Found> {
        val grey = ByteArray(argb.size) { i ->
            val c = argb[i]
            ((299 * (c shr 16 and 0xFF) + 587 * (c shr 8 and 0xFF) + 114 * (c and 0xFF)) / 1000).toByte()
        }
        return read(grey, width, height)
    }
}
