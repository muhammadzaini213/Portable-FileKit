package id.filekit.app.core.ocr

import android.content.Context
import android.graphics.Bitmap
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import id.filekit.app.core.pdf.ImageSource
import id.filekit.app.core.pdf.PagePick
import id.filekit.app.core.pdf.Paper
import id.filekit.app.core.pdf.PdfDoc
import id.filekit.app.core.pdf.PdfEncrypted
import id.filekit.app.core.pdf.PdfOps
import id.filekit.app.core.pdf.PdfRender
import id.filekit.app.core.pdf.PdfUnreadable
import id.filekit.app.core.pdf.Sheet
import id.filekit.app.core.pdf.TextLayer
import id.filekit.app.core.plugins.InstalledPlugin
import id.filekit.app.core.plugins.PluginClient
import id.filekit.app.core.plugins.PluginError
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipInputStream

/** The languages the OCR plugin reads; [code] is what tesseract calls them. */
enum class OcrLanguage(val code: String) {
    ENGLISH("eng"), INDONESIAN("ind"), BOTH("eng+ind");

    companion object {
        fun of(code: String?) = entries.firstOrNull { it.code == code } ?: ENGLISH
    }
}

/**
 * OCR: scanned PDFs and pictures → "name (OCR).pdf" next to them, a searchable PDF: the page
 * as it was, with the text the OCR plugin read laid over it, invisible. [withText] also writes
 * "name (OCR).txt".
 *
 * Each page is drawn with the app's page renderer (a picture is made into a one-page PDF first,
 * the same way as Images → PDF), sent to the plugin as a grey PGM, and the plugin answers with a
 * PDF page of invisible text that is laid over the original page, so nothing is encoded again.
 */
class OcrTask(
    private val context: Context,
    private val registry: Registry,
    sources: List<File>,
    private val language: OcrLanguage,
    private val withText: Boolean,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = buildMap {
        put("languages", language.code)
        if (withText) put("txt", "true")
    }

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        val plugin = registry.installed[PLUGIN]?.takeIf { it.compatible }
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            val format = registry.formatOf(source)
            if (format == null || (format.id != "pdf" && format.kind != "image")) {
                errors += JobError(source.name, "ocr_not_scannable")
                return@forEachIndexed
            }
            if (plugin == null) {
                errors += JobError(source.name, PluginClient.MISSING)
                return@forEachIndexed
            }
            val work = File(ctx.workspace, "ocr-$index").apply { mkdirs() }
            try {
                val pdf = if (format.id == "pdf") source else File(work, "image.pdf").also {
                    PdfRender.imagesToPdf(it, listOf(ImageSource(source, format.id)), Sheet(paper = Paper.FIT)) {}
                }
                val made = recognize(plugin, source, pdf, work, format.id == "pdf", ctx) { page, count ->
                    val overall = (index + page.toFloat() / count) / inputs.size
                    ctx.report(Progress(index, inputs.size, "${source.name} $page/$count", overall))
                }
                val dir = source.parentFile ?: throw PdfUnreadable("no folder")
                val base = source.name.substringBeforeLast('.', source.name)
                outputs += Outputs.place(made.first, dir, "$base (OCR).pdf")
                made.second?.let { outputs += Outputs.place(it, dir, "$base (OCR).txt") }
            } catch (e: CancelledException) {
                throw e
            } catch (e: PdfEncrypted) {
                errors += JobError(source.name, "pdf_encrypted")
            } catch (e: PdfUnreadable) {
                errors += JobError(source.name, "pdf_unreadable", e.message.orEmpty())
            } catch (e: PluginError) {
                errors += JobError(source.name, if (e.code.startsWith("plugin_")) e.code else "plugin_" + e.code, e.message.orEmpty())
            } catch (e: OutOfMemoryError) {
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                errors += JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)
            } finally {
                work.deleteRecursively()
            }
        }
        if (inputs.isNotEmpty()) ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors)
    }

    /** The searchable PDF and, with [withText], the text file; both in [work]. */
    private fun recognize(
        plugin: InstalledPlugin, source: File, pdf: File, work: File, scanned: Boolean, ctx: JobContext,
        onPage: (done: Int, count: Int) -> Unit,
    ): Pair<File, File?> {
        val doc = PdfDoc(pdf)
        val pages = doc.pages()
        if (pages.isEmpty()) throw PdfUnreadable("no pages")
        val client = PluginClient(context, plugin)
        val layers = arrayOfNulls<File>(pages.size)
        val text = if (withText) File(work, "text.txt") else null
        text?.writeText("")
        onPage(0, pages.size)
        val dpi = if (scanned) DPI else IMAGE_DPI
        PdfRender.renderPages(pdf, dpi) { i, count, bitmap ->
            ctx.checkCancelled()
            if (count != pages.size || i >= pages.size) throw PdfUnreadable("page count")
            val pgm = File(work, "page.pgm")
            pgm.outputStream().buffered().use { writePgm(bitmap, it) }
            // The resolution tesseract is told: of the page itself, or a usual one for a photo.
            val page = pages[i]
            val rotation = ((((doc.resolve(page.dict["Rotate"]) as? id.filekit.app.core.pdf.P.Num)?.int ?: 0) % 360) + 360) % 360
            val (shownWidth, _) = TextLayer.shown(TextLayer.box(doc, page.dict), rotation)
            val readDpi = if (scanned) (bitmap.width * 72 / shownWidth).toInt() else DPI
            val answer = File(work, "page-$i.${if (withText) "zip" else "pdf"}")
            client.convert(pgm, "pgm", answer, if (withText) "zip" else "pdf",
                mapOf("languages" to language.code, "dpi" to readDpi.toString()), ctx) {}
            pgm.delete()
            layers[i] = if (!withText) answer else unzip(answer, File(work, "page-$i.pdf"), text!!).also { answer.delete() }
            onPage(i + 1, count)
        }
        val picks = pages.indices.map { i ->
            val layer = layers[i] ?: throw PdfUnreadable("page ${i + 1} was not read")
            PagePick(doc, i, overlay = PdfDoc(layer).pages().firstOrNull())
        }
        val out = File(work, "out.pdf")
        PdfOps.write(out, picks)
        return out to text
    }

    /** The plugin's ZIP: page.pdf to [pdf], page.txt added to the end of [text]. */
    private fun unzip(zip: File, pdf: File, text: File): File {
        ZipInputStream(zip.inputStream().buffered()).use { z ->
            while (true) {
                val entry = z.nextEntry ?: break
                when (entry.name) {
                    "page.pdf" -> pdf.outputStream().use { z.copyTo(it) }
                    "page.txt" -> java.io.FileOutputStream(text, true).use { z.copyTo(it) }
                }
            }
        }
        if (!pdf.isFile) throw PluginError("failed", "no page.pdf")
        return pdf
    }

    companion object {
        const val KIND = "ocr"
        const val PLUGIN = "ocr"
        /** Scans: what tesseract reads best. */
        private const val DPI = 300
        /** A picture made into a page is 96 dpi (0.75 pt a pixel): drawn at its own size. */
        private const val IMAGE_DPI = 96

        /** Grey PGM (P5): Leptonica reads it without any image library. */
        fun writePgm(bitmap: Bitmap, out: OutputStream) {
            val w = bitmap.width
            val h = bitmap.height
            out.write("P5\n$w $h\n255\n".toByteArray(Charsets.US_ASCII))
            val row = IntArray(w)
            val grey = ByteArray(w)
            for (y in 0 until h) {
                bitmap.getPixels(row, 0, w, 0, y, w, 1)
                for (x in 0 until w) grey[x] = luma(row[x]).toByte()
                out.write(grey)
            }
        }

        /** Rec. 601 luma of an opaque ARGB colour, 0..255. */
        fun luma(argb: Int): Int {
            val r = argb shr 16 and 0xFF
            val g = argb shr 8 and 0xFF
            val b = argb and 0xFF
            return (r * 299 + g * 587 + b * 114 + 500) / 1000
        }
    }
}
