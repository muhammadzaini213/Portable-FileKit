package id.filekit.app.core.convert

import id.filekit.app.core.archive.ArchiveBomb
import id.filekit.app.core.archive.ArchiveOps
import id.filekit.app.core.archive.ArchivePassword
import id.filekit.app.core.archive.ArchiveTooLarge
import id.filekit.app.core.archive.ArchiveUnreadable
import id.filekit.app.core.archive.ArchiveUnsafe
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import id.filekit.app.core.media.MediaNoAudio
import id.filekit.app.core.media.MediaOps
import id.filekit.app.core.media.MediaUnreadable
import id.filekit.app.core.media.MediaUnsupported
import id.filekit.app.core.pdf.PdfEncrypted
import id.filekit.app.core.pdf.ImageSource
import id.filekit.app.core.pdf.Paper
import id.filekit.app.core.pdf.PdfRender
import id.filekit.app.core.pdf.Sheet
import id.filekit.app.core.pdf.PdfUnreadable
import id.filekit.app.core.plugins.PluginClient
import id.filekit.app.core.plugins.PluginError
import java.io.File

/**
 * Convert each input to [target] along its planned route. Output goes next to the original
 * as "name (converted).ext" (never overwrites); PDF → images writes one file per page.
 * Writes into the job workspace first and moves the finished file into place, so a cancel or
 * crash never leaves half a file behind.
 */
class ConvertTask(
    private val context: android.content.Context,
    private val registry: Registry,
    sources: List<File>,
    private val target: Format,
    private val quality: Int = DEFAULT_QUALITY,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = mapOf("to" to target.id, "quality" to quality.toString())

    private val planner = Planner(registry)

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            try {
                outputs += convertOne(source, ctx, index)
            } catch (e: CancelledException) {
                throw e
            } catch (e: UnsupportedRoute) {
                errors += JobError(source.name, "no_route")
            } catch (e: PluginError) {
                errors += JobError(source.name, if (e.code.startsWith("plugin_")) e.code else "plugin_" + e.code, e.message.orEmpty())
            } catch (e: ArchivePassword) {
                errors += JobError(source.name, "archive_password")
            } catch (e: ArchiveUnsafe) {
                errors += JobError(source.name, "archive_unsafe", e.why)
            } catch (e: ArchiveBomb) {
                errors += JobError(source.name, "archive_bomb")
            } catch (e: ArchiveTooLarge) {
                errors += JobError(source.name, "too_large")
            } catch (e: ArchiveUnreadable) {
                errors += JobError(source.name, "archive_unreadable", e.message.orEmpty())
            } catch (e: MediaNoAudio) {
                errors += JobError(source.name, "media_no_audio")
            } catch (e: MediaUnsupported) {
                errors += JobError(source.name, "media_unsupported", e.message.orEmpty())
            } catch (e: MediaUnreadable) {
                errors += JobError(source.name, "media_unreadable", e.message.orEmpty())
            } catch (e: PdfEncrypted) {
                errors += JobError(source.name, "pdf_encrypted")
            } catch (e: PdfUnreadable) {
                errors += JobError(source.name, "pdf_unreadable", e.message.orEmpty())
            } catch (e: ImageCodec.UnreadableImage) {
                errors += JobError(source.name, "unreadable", e.message.orEmpty())
            } catch (e: OutOfMemoryError) {
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                errors += JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)
            }
        }
        if (inputs.isNotEmpty()) ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors)
    }

    private fun convertOne(source: File, ctx: JobContext, index: Int): List<File> {
        val from = registry.formatOf(source) ?: throw UnsupportedRoute()
        val route = planner.routesFrom(from).firstOrNull { it.to.id == target.id } ?: throw UnsupportedRoute()
        if (route.lockedBy(registry).isNotEmpty()) throw UnsupportedRoute()
        // A route through a plugin runs in the plugin, from the source file to the target:
        // its engine (ffmpeg, LibreOffice) reads the source itself.
        route.edges.firstNotNullOfOrNull { it.plugin }?.let { return viaPlugin(it, source, from, ctx, index) }
        val engines = route.edges.map { it.engine }
        if ("pdf-writer" in engines) return imageToPdf(source, from, ctx)
        if ("pdf-renderer" in engines) return pdfToImages(source, ctx)
        if ("zip" in engines || "commons-compress" in engines) return archiveToArchive(source, from, ctx)
        if ("mediacodec" in engines || "pcm-writer" in engines) return mediaConvert(source, from, target, ctx)

        val bitmap = route.edges.firstOrNull { it.engine == "image" && it.to == "hub:bitmap" }
            ?.let { ImageCodec.decode(source, it.from) } ?: throw UnsupportedRoute()
        val ext = target.extensions.first()
        val temp = File(ctx.workspace, "out.$ext")
        ImageCodec.encodeTo(bitmap, target.id, quality, temp, ctx::checkCancelled)
        bitmap.recycle()
        ctx.checkCancelled()

        val dir = source.parentFile ?: throw UnsupportedRoute()
        return listOf(Outputs.place(temp, dir, "${source.nameWithoutFormat(from)} (converted).$ext"))
    }

    private fun viaPlugin(pluginId: String, source: File, from: Format, ctx: JobContext, index: Int): List<File> {
        val plugin = registry.installed[pluginId] ?: throw PluginError(PluginClient.MISSING)
        val ext = target.extensions.first()
        val temp = File(ctx.workspace, "out-$index.$ext")
        PluginClient(context, plugin).convert(source, from.id, temp, target.id, mapOf("quality" to quality.toString()), ctx) { p ->
            ctx.report(Progress(index, inputs.size, source.name, (index + p.coerceIn(0f, 1f)) / inputs.size))
        }
        ctx.checkCancelled()
        val dir = source.parentFile ?: throw UnsupportedRoute()
        return listOf(Outputs.place(temp, dir, "${source.nameWithoutFormat(from)} (converted).$ext"))
    }

    private fun imageToPdf(source: File, from: Format, ctx: JobContext): List<File> {
        val temp = File(ctx.workspace, "out.pdf")
        PdfRender.imagesToPdf(temp, listOf(ImageSource(source, from.id)), Sheet(Paper.FIT)) { ctx.checkCancelled() }
        ctx.checkCancelled()
        val dir = source.parentFile ?: throw UnsupportedRoute()
        return listOf(Outputs.place(temp, dir, "${source.nameWithoutFormat(from)} (converted).pdf"))
    }

    private fun pdfToImages(source: File, ctx: JobContext): List<File> {
        val dir = source.parentFile ?: throw UnsupportedRoute()
        val ext = target.extensions.first()
        val base = source.name.substringBeforeLast('.', source.name)
        val outputs = mutableListOf<File>()
        PdfRender.renderPages(source, CONVERT_DPI) { pageIndex, _, bitmap ->
            ctx.checkCancelled()
            val temp = File(ctx.workspace, "page${pageIndex + 1}.$ext")
            ImageCodec.encodeTo(bitmap, target.id, quality, temp, ctx::checkCancelled)
            outputs += Outputs.place(temp, dir, "$base-page-${pageIndex + 1}.$ext")
        }
        ctx.checkCancelled()
        return outputs
    }

    private fun mediaConvert(source: File, from: Format, target: Format, ctx: JobContext): List<File> {
        val ext = target.extensions.first()
        val temp = File(ctx.workspace, "out.$ext")
        when {
            target.id == "mp4" && from.kind == "video" ->
                MediaOps.transcodeVideo(source, temp, Level.MEDIUM, 0L, 0L, ctx.workspace) { ctx.checkCancelled() }
            target.kind == "audio" && target.id in setOf("aac", "wav") ->
                MediaOps.transcodeAudio(source, temp, target.id, Level.MEDIUM, false, 0L, 0L) { ctx.checkCancelled() }
            else -> throw UnsupportedRoute()
        }
        ctx.checkCancelled()
        val dir = source.parentFile ?: throw UnsupportedRoute()
        return listOf(Outputs.place(temp, dir, "${source.nameWithoutFormat(from)} (converted).$ext"))
    }

    private fun archiveToArchive(source: File, from: Format, ctx: JobContext): List<File> {
        val fromFmt = ArchiveOps.formatOf(from.id) ?: throw UnsupportedRoute()
        val toFmt = ArchiveOps.formatOf(target.id) ?: throw UnsupportedRoute()
        val ext = target.extensions.first()
        val temp = File(ctx.workspace, "out.$ext")
        val tmpDir = File(ctx.workspace, "repack")
        ArchiveOps.repack(source, fromFmt, toFmt, temp, tmpDir, Level.MEDIUM) { ctx.checkCancelled() }
        ctx.checkCancelled()
        val dir = source.parentFile ?: throw UnsupportedRoute()
        return listOf(Outputs.place(temp, dir, "${source.nameWithoutFormat(from)} (converted).$ext"))
    }

    private fun File.nameWithoutFormat(format: Format): String {
        val lower = name.lowercase()
        val ext = format.extensions.filter { lower.endsWith(".$it") }.maxByOrNull { it.length } ?: return nameWithoutExtension
        return name.dropLast(ext.length + 1)
    }

    private class UnsupportedRoute : RuntimeException()

    companion object {
        const val KIND = "convert"
        const val DEFAULT_QUALITY = 90
        const val CONVERT_DPI = 150
    }
}
