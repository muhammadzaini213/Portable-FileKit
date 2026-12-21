import id.filekit.app.core.archive.ArchiveOps
import id.filekit.app.core.compress.ImageCompression
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.image.ImageEdit
import id.filekit.app.core.media.MediaOps
import id.filekit.app.core.pdf.PagePick
import id.filekit.app.core.pdf.PdfDoc
import id.filekit.app.core.pdf.PdfEncryptor
import id.filekit.app.core.pdf.PdfOps
import id.filekit.app.core.pdf.PdfPageSize
import id.filekit.app.core.pdf.PdfPermissions
import id.filekit.app.core.pdf.PdfRender
import id.filekit.app.core.pdf.PdfRewrite
import id.filekit.app.core.pdf.PdfWriteOptions
import java.io.File

/** Runs one heavy job and prints its time and peak memory (see run.sh). One job per process. */
private fun status(key: String) = File("/proc/self/status").readLines().first { it.startsWith(key) }.filter { it.isDigit() }.toLong() / 1024

private fun convert(input: File, target: String, out: File) {
    val bitmap = ImageCodec.decode(input, input.extension)
    ImageCodec.encodeTo(bitmap, target, 85, out)
    bitmap.recycle()
}

fun main(args: Array<String>) {
    val (dir, op) = args
    val input = File(dir, args.getOrElse(2) { "" })
    val option = args.getOrElse(3) { "" }
    val out = File(dir, "out-$op-${input.name}-$option")
    val work = File(dir, "work-$op").apply { mkdirs() }
    val before = status("VmRSS")
    val start = System.currentTimeMillis()
    val error = try {
        when (op) {
            "convert" -> convert(input, option, out)
            "edit" -> {
                val edited = ImageEdit(rotate = 90).apply(ImageCodec.decode(input, "jpg"))
                ImageCodec.encodeTo(edited, "jpg", 90, out)
            }
            "compress" -> out.writeBytes(ImageCompression.encode(ImageCodec.decode(input, "jpg"), "jpg", ImageCompression.preset(Level.MEDIUM, "jpg")))
            "compress-png" -> out.writeBytes(ImageCompression.encode(ImageCodec.decode(input, "jpg"), "png", ImageCompression.preset(Level.MEDIUM, "png")))
            "images-to-pdf" -> PdfRender.imagesToPdf(out, File(dir).listFiles()!!.filter { it.name.startsWith("photo") }.sorted().take(option.toInt()).map { it to "jpg" }, PdfPageSize.A4) {}
            "image-to-pdf" -> PdfRender.imagesToPdf(out, listOf(input to input.extension), PdfPageSize.FIT) {}
            "pdf-merge" -> { val doc = PdfDoc(input); PdfOps.write(out, doc.pages().indices.map { PagePick(doc, it) }) }
            "pdf-compress" -> { val doc = PdfDoc(input); PdfOps.write(out, doc.pages().indices.map { PagePick(doc, it) }, PdfWriteOptions(compress = Level.MEDIUM)) }
            "pdf-split" -> { val doc = PdfDoc(input); doc.pages().indices.forEach { PdfOps.write(File(work, "$it.pdf"), listOf(PagePick(doc, it))) } }
            "pdf-protect" -> PdfRewrite.write(PdfDoc(input), out, PdfEncryptor("a", "b", PdfPermissions()))
            "pdf-unlock" -> PdfRewrite.write(PdfDoc(input, "a"), out)
            "pdf-images" -> PdfRender.renderPages(input, 150) { _, _, _ -> }
            "pack" -> ArchiveOps.create(out, ArchiveOps.formatOf(option)!!, listOf(input), Level.LOW, null)
            "video" -> MediaOps.transcodeVideo(input, out, Level.LOW, 0L, option.toLong() * 1_000_000, work, {})
            "audio" -> MediaOps.transcodeAudio(input, out, "aac", Level.MEDIUM, false, 0L, 0L) {}
            else -> error("unknown job $op")
        }
        null
    } catch (e: Throwable) { e }
    val ms = System.currentTimeMillis() - start
    println("%-14s %-10s %-6s %6.1f s  peak %4d MB (start %d)  out %d KB%s".format(op, input.name, option, ms / 1000.0, status("VmHWM"), before,
        (if (out.length() > 0) out.length() else work.walk().sumOf { it.length() }) / 1024, if (error != null) "  FAILED: $error" else ""))
    if (System.getenv("KEEP") == null) out.delete()
    work.deleteRecursively()
    Runtime.getRuntime().halt(if (error == null) 0 else 1)
}
