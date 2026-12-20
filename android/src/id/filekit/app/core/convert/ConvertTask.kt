package id.filekit.app.core.convert

import android.graphics.Bitmap
import id.filekit.app.core.FileOps
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Progress
import java.io.File

/**
 * Convert each input to [target] along its planned route. Output goes next to the original
 * as "name (converted).ext" (never overwrites). Writes into the job workspace first and moves
 * the finished file into place, so a cancel or crash never leaves half a file behind.
 */
class ConvertTask(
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
                outputs += convertOne(source, ctx)
            } catch (e: CancelledException) {
                throw e
            } catch (e: UnsupportedRoute) {
                errors += JobError(source.name, "no_route")
            } catch (e: ImageCodec.UnreadableImage) {
                errors += JobError(source.name, "unreadable", e.message.orEmpty())
            } catch (e: OutOfMemoryError) {
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                errors += JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)
            }
        }
        ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors)
    }

    private fun convertOne(source: File, ctx: JobContext): File {
        val from = registry.formatOf(source) ?: throw UnsupportedRoute()
        val route = planner.routesFrom(from).firstOrNull { it.to.id == target.id } ?: throw UnsupportedRoute()
        if (route.lockedBy(registry).isNotEmpty()) throw UnsupportedRoute()

        var bitmap: Bitmap? = null
        for (edge in route.edges) {
            ctx.checkCancelled()
            when {
                edge.engine == "image" && edge.to == "hub:bitmap" -> bitmap = ImageCodec.decode(source, edge.from)
                edge.engine == "image" && edge.from == "hub:bitmap" -> Unit // encoded below
                else -> throw UnsupportedRoute()
            }
        }
        val image = bitmap ?: throw UnsupportedRoute()
        val ext = target.extensions.first()
        val temp = File(ctx.workspace, "out.$ext")
        temp.outputStream().use { ImageCodec.encode(image, target.id, quality, it) }
        image.recycle()
        ctx.checkCancelled()

        val dir = source.parentFile ?: throw UnsupportedRoute()
        val name = FileOps.freeName(dir, "${source.nameWithoutFormat(from)} (converted).$ext")
        val output = File(dir, name)
        // Same volume for cache → storage is not guaranteed, so copy then delete.
        if (!temp.renameTo(output)) {
            try {
                temp.copyTo(output)
            } catch (e: Exception) {
                output.delete()
                throw e
            } finally {
                temp.delete()
            }
        }
        return output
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
    }
}
