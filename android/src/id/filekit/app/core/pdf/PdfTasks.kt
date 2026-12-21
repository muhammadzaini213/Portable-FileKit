package id.filekit.app.core.pdf

import android.graphics.Bitmap
import id.filekit.app.core.Trash
import id.filekit.app.core.compress.CompressOptions
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import java.io.File

private fun baseName(file: File) = file.name.substringBeforeLast('.', file.name)

private fun isPdf(registry: Registry, file: File) = registry.formatOf(file)?.id == "pdf"

private fun isImage(registry: Registry, file: File) = registry.formatOf(file)?.kind == "image"

/**
 * Images (one or many) → one PDF, laid out as [sheet] says. [turns] are quarter turns to the right
 * for each source. [name] is the PDF's name without extension; empty for one from the first image.
 */
class ImagesToPdfTask(
    private val registry: Registry,
    sources: List<File>,
    private val sheet: Sheet = Sheet(),
    private val turns: List<Int> = emptyList(),
    private val name: String = "",
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = mapOf("page_size" to sheet.paper.name.lowercase(), "per_sheet" to sheet.perSheet.toString())

    override fun run(ctx: JobContext): JobResult {
        val errors = mutableListOf<JobError>()
        val images = mutableListOf<ImageSource>()
        inputs.forEachIndexed { index, source ->
            val format = registry.formatOf(source)
            if (format?.kind == "image") images += ImageSource(source, format.id, turns.getOrElse(index) { 0 })
            else errors += JobError(source.name, "not_image")
        }
        if (images.isEmpty()) return JobResult(emptyList(), errors)

        val temp = File(ctx.workspace, "out.pdf")
        var current = images.first().file
        fun failed(code: String, detail: String = "") = JobResult(emptyList(), errors + JobError(current.name, code, detail))
        try {
            for (image in images) {
                ctx.checkCancelled()
                current = image.file
                image.size
            }
            current = images.first().file
            PdfRender.imagesToPdf(temp, images, sheet) { index ->
                ctx.checkCancelled()
                current = images[index].file
                ctx.report(Progress(index, images.size, current.name, index.toFloat() / images.size))
            }
        } catch (e: CancelledException) {
            throw e
        } catch (e: SheetLayout.MarginsTooLarge) {
            return failed("margins_too_large")
        } catch (e: ImageCodec.UnreadableImage) {
            return failed("unreadable", e.message.orEmpty())
        } catch (e: OutOfMemoryError) {
            return failed("too_large")
        } catch (e: Exception) {
            return failed("failed", e.message ?: e.javaClass.simpleName)
        }
        ctx.checkCancelled()

        val first = images.first().file
        val dir = first.parentFile ?: return JobResult(emptyList(), errors + JobError(first.name, "failed", "no folder"))
        val output = Outputs.place(temp, dir, "${name.ifEmpty { defaultName(first, images.size) }}.pdf")
        ctx.report(Progress(images.size - 1, images.size, first.name, 1f))
        return JobResult(listOf(output), errors)
    }

    companion object {
        const val KIND = "images_to_pdf"
        fun defaultName(first: File, count: Int) = if (count == 1) baseName(first) else "${baseName(first)} (images)"
    }
}

/** PDF → one image per page (PNG), at the chosen DPI. */
class PdfToImagesTask(
    private val registry: Registry,
    sources: List<File>,
    private val dpi: Int = 150,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = mapOf("dpi" to dpi.toString(), "format" to "png")

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            if (!isPdf(registry, source)) {
                errors += JobError(source.name, "not_pdf")
                return@forEachIndexed
            }
            try {
                val dir = source.parentFile ?: throw PdfUnreadable("no folder")
                val base = baseName(source)
                var pageNo = 0
                PdfRender.renderPages(source, dpi) { pageIndex, pageCount, bitmap ->
                    ctx.checkCancelled()
                    pageNo = pageIndex + 1
                    val temp = File(ctx.workspace, "page$pageNo.png")
                    temp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    outputs += Outputs.place(temp, dir, "$base-page-$pageNo.png")
                    val overall = (index + (pageIndex + 1f) / pageCount) / inputs.size
                    ctx.report(Progress(index, inputs.size, "${source.name} ${pageIndex + 1}/$pageCount", overall))
                }
            } catch (e: CancelledException) {
                throw e
            } catch (e: PdfEncrypted) {
                errors += JobError(source.name, "pdf_encrypted")
            } catch (e: PdfUnreadable) {
                errors += JobError(source.name, "pdf_unreadable", e.message.orEmpty())
            } catch (e: OutOfMemoryError) {
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                errors += JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)
            }
        }
        if (inputs.isNotEmpty()) ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors)
    }

    companion object { const val KIND = "pdf_to_images" }
}

/** Merge two or more PDFs into one, keeping pages in order. */
class MergePdfTask(
    private val registry: Registry,
    sources: List<File>,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = emptyMap<String, String>()

    override fun run(ctx: JobContext): JobResult {
        val errors = mutableListOf<JobError>()
        val picks = mutableListOf<PagePick>()
        for ((index, source) in inputs.withIndex()) {
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            if (!isPdf(registry, source)) {
                errors += JobError(source.name, "not_pdf")
                continue
            }
            try {
                val doc = PdfDoc(source)
                val pages = doc.pages()
                for (p in pages.indices) picks += PagePick(doc, p)
            } catch (e: PdfEncrypted) {
                errors += JobError(source.name, "pdf_encrypted")
            } catch (e: PdfUnreadable) {
                errors += JobError(source.name, "pdf_unreadable", e.message.orEmpty())
            }
        }
        if (picks.isEmpty()) return JobResult(emptyList(), errors)
        val first = inputs.first { isPdf(registry, it) }
        val dir = first.parentFile ?: return JobResult(emptyList(), errors)
        return try {
            val temp = File(ctx.workspace, "out.pdf")
            ctx.checkCancelled()
            PdfOps.write(temp, picks)
            ctx.checkCancelled()
            val output = Outputs.place(temp, dir, "${baseName(first)} (merged).pdf")
            ctx.report(Progress(inputs.size - 1, inputs.size, first.name, 1f))
            JobResult(listOf(output), errors)
        } catch (e: CancelledException) {
            throw e
        } catch (e: PdfUnreadable) {
            JobResult(emptyList(), errors + JobError(first.name, "pdf_unreadable", e.message.orEmpty()))
        } catch (e: OutOfMemoryError) {
            JobResult(emptyList(), errors + JobError(first.name, "too_large"))
        } catch (e: Exception) {
            JobResult(emptyList(), errors + JobError(first.name, "failed", e.message ?: e.javaClass.simpleName))
        }
    }

    companion object { const val KIND = "merge_pdf" }
}

/** One entry of the page editor: which source page (0-based) and how much extra rotation. */
data class PageEdit(val page: Int, val rotation: Int = 0)

/** Reorder, rotate and delete pages of one PDF. */
class PdfEditTask(
    private val registry: Registry,
    source: File,
    private val edits: List<PageEdit>,
) : JobTask {

    override val kind = KIND
    override val inputs = listOf(source)
    override val options = mapOf("pages" to edits.joinToString(",") { "${it.page + 1}:${it.rotation}" })

    override fun run(ctx: JobContext): JobResult {
        val source = inputs.first()
        if (!isPdf(registry, source)) return JobResult(emptyList(), listOf(JobError(source.name, "not_pdf")))
        if (edits.isEmpty()) return JobResult(emptyList(), listOf(JobError(source.name, "pdf_no_pages")))
        val dir = source.parentFile ?: return JobResult(emptyList(), listOf(JobError(source.name, "failed", "no folder")))
        return try {
            ctx.checkCancelled()
            val doc = PdfDoc(source)
            val picks = edits.map { e ->
                if (e.page !in 0 until doc.pageCount) throw PdfUnreadable("page ${e.page + 1} is missing")
                PagePick(doc, e.page, e.rotation)
            }
            val temp = File(ctx.workspace, "out.pdf")
            ctx.checkCancelled()
            PdfOps.write(temp, picks)
            ctx.checkCancelled()
            val output = Outputs.place(temp, dir, "${baseName(source)} (edited).pdf")
            JobResult(listOf(output), emptyList())
        } catch (e: CancelledException) {
            throw e
        } catch (e: PdfEncrypted) {
            JobResult(emptyList(), listOf(JobError(source.name, "pdf_encrypted")))
        } catch (e: PdfUnreadable) {
            JobResult(emptyList(), listOf(JobError(source.name, "pdf_unreadable", e.message.orEmpty())))
        } catch (e: OutOfMemoryError) {
            JobResult(emptyList(), listOf(JobError(source.name, "too_large")))
        } catch (e: Exception) {
            JobResult(emptyList(), listOf(JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)))
        }
    }

    companion object { const val KIND = "pdf_edit" }
}

/** Split one PDF: each page, every N pages, or extract the typed page ranges. */
class SplitPdfTask(
    private val registry: Registry,
    source: File,
    private val mode: Mode,
    private val pagesPerFile: Int = 1,
    private val range: String = "",
) : JobTask {

    enum class Mode { EACH, EVERY, EXTRACT }

    override val kind = KIND
    override val inputs = listOf(source)
    override val options = mapOf(
        "mode" to mode.name.lowercase(),
        "pages_per_file" to pagesPerFile.toString(),
        "pages" to range,
    )

    override fun run(ctx: JobContext): JobResult {
        val source = inputs.first()
        if (!isPdf(registry, source)) return JobResult(emptyList(), listOf(JobError(source.name, "not_pdf")))
        val dir = source.parentFile ?: return JobResult(emptyList(), listOf(JobError(source.name, "failed", "no folder")))
        return try {
            ctx.checkCancelled()
            val doc = PdfDoc(source)
            val count = doc.pageCount
            if (count == 0) throw PdfUnreadable("no pages")
            val base = baseName(source)
            val outputs = mutableListOf<File>()
            when (mode) {
                Mode.EXTRACT -> {
                    val indices = try { PageRanges.parse(range, count) } catch (e: PageRanges.BadRange) {
                        return JobResult(emptyList(), listOf(JobError(source.name, "pdf_bad_range", count.toString())))
                    }
                    val temp = File(ctx.workspace, "out.pdf")
                    PdfOps.write(temp, indices.map { PagePick(doc, it) })
                    ctx.checkCancelled()
                    outputs += Outputs.place(temp, dir, "$base (extracted).pdf")
                }
                Mode.EACH, Mode.EVERY -> {
                    val step = if (mode == Mode.EACH) 1 else pagesPerFile.coerceAtLeast(1)
                    var part = 1
                    var start = 0
                    while (start < count) {
                        ctx.checkCancelled()
                        val end = minOf(count, start + step)
                        val temp = File(ctx.workspace, "part$part.pdf")
                        val picks = (start until end).map { PagePick(doc, it) }
                        PdfOps.write(temp, picks)
                        ctx.checkCancelled()
                        outputs += Outputs.place(temp, dir, "$base-part-$part.pdf")
                        ctx.report(Progress(0, 1, source.name, end.toFloat() / count))
                        part++
                        start = end
                    }
                }
            }
            JobResult(outputs, emptyList())
        } catch (e: CancelledException) {
            throw e
        } catch (e: PdfEncrypted) {
            JobResult(emptyList(), listOf(JobError(source.name, "pdf_encrypted")))
        } catch (e: PdfUnreadable) {
            JobResult(emptyList(), listOf(JobError(source.name, "pdf_unreadable", e.message.orEmpty())))
        } catch (e: OutOfMemoryError) {
            JobResult(emptyList(), listOf(JobError(source.name, "too_large")))
        } catch (e: Exception) {
            JobResult(emptyList(), listOf(JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)))
        }
    }

    companion object { const val KIND = "split_pdf" }
}

/** Compress PDFs at a level: drop unused objects and recompress images. */
class CompressPdfTask(
    private val registry: Registry,
    sources: List<File>,
    private val opts: CompressOptions,
    private val storageRoot: File,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = opts.toMap()

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        val level = opts.level ?: Level.MEDIUM
        var before = 0L
        var after = 0L
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            if (!isPdf(registry, source)) {
                errors += JobError(source.name, "not_pdf")
                return@forEachIndexed
            }
            try {
                val size = source.length()
                val doc = PdfDoc(source)
                val pages = doc.pages()
                if (pages.isEmpty()) throw PdfUnreadable("no pages")
                val temp = File(ctx.workspace, "out.pdf")
                ctx.checkCancelled()
                PdfOps.compress(
                    doc, temp, level,
                    greyscale = level == Level.LOW && opts.greyscale,
                    keepMetadata = !opts.stripMetadata,
                    checkCancelled = ctx::checkCancelled,
                )
                ctx.checkCancelled()
                if (temp.length() >= size) {
                    errors += JobError(source.name, "not_smaller")
                    return@forEachIndexed
                }
                val dir = source.parentFile ?: throw PdfUnreadable("no folder")
                if (!opts.keepOriginal) {
                    if (Trash(storageRoot).moveIn(listOf(source)).isEmpty()) {
                        Outputs.moveOrCopy(temp, source)
                        outputs += source
                        before += size; after += source.length()
                        return@forEachIndexed
                    }
                }
                outputs += Outputs.place(temp, dir, "${baseName(source)} (compressed).pdf").also {
                    before += size; after += it.length()
                }
            } catch (e: CancelledException) {
                throw e
            } catch (e: PdfEncrypted) {
                errors += JobError(source.name, "pdf_encrypted")
            } catch (e: PdfUnreadable) {
                errors += JobError(source.name, "pdf_unreadable", e.message.orEmpty())
            } catch (e: OutOfMemoryError) {
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                errors += JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)
            }
        }
        if (inputs.isNotEmpty()) ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors, before, after)
    }

    companion object { const val KIND = "compress_pdf" }
}
