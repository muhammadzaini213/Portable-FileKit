package id.filekit.app.core.jobs

import id.filekit.app.core.FileOps
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Copy or move files and folders into [destination]. Never overwrites: a taken name
 * becomes "name (2)". A move on the same volume is a rename; otherwise it is a copy,
 * then the source is deleted once its copy is complete.
 *
 * Cancel: a copy removes everything it wrote; a move removes only the item it was in
 * the middle of (items already moved are complete, and their sources are gone).
 * One failing item does not stop the others.
 */
class TransferTask(
    sources: List<File>,
    private val destination: File,
    private val move: Boolean,
) : JobTask {

    override val kind = if (move) KIND_MOVE else KIND_COPY
    override val inputs = sources
    override val options = mapOf("destination" to destination.absolutePath)

    override fun run(ctx: JobContext): JobResult {
        val total = inputs.sumOf(::sizeOf).coerceAtLeast(1L)
        var done = 0L
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()

        inputs.forEachIndexed { index, source ->
            fun report() = ctx.report(Progress(index, inputs.size, source.name, done.toFloat() / total))
            report()
            val problem = check(source)
            if (problem != null) {
                errors += JobError(source.name, problem)
                done += sizeOf(source)
                return@forEachIndexed
            }
            val target = File(destination, FileOps.freeName(destination, source.name))
            if (move && source.renameTo(target)) {
                outputs += target
                done += sizeOf(target)
                report()
                return@forEachIndexed
            }
            try {
                copyTree(source, target, ctx) { bytes -> done += bytes; report() }
                if (move && !FileOps.deleteTree(source)) {
                    errors += JobError(source.name, "source_kept")
                }
                outputs += target
            } catch (e: CancelledException) {
                FileOps.deleteTree(target)
                if (!move) outputs.forEach(FileOps::deleteTree)
                throw e
            } catch (e: IOException) {
                FileOps.deleteTree(target)
                errors += JobError(source.name, "io", e.message ?: "")
            }
        }
        return JobResult(outputs, errors)
    }

    /** Problems known before any byte is written. */
    private fun check(source: File): String? {
        if (!source.exists()) return "missing"
        val src = source.canonicalPath
        val dest = destination.canonicalPath
        if (source.isDirectory && (dest == src || dest.startsWith(src + File.separator))) return "into_itself"
        if (move && source.parentFile?.canonicalPath == dest) return "same_folder"
        return null
    }

    private fun copyTree(source: File, target: File, ctx: JobContext, onBytes: (Long) -> Unit) {
        ctx.checkCancelled()
        // Links are skipped: following them can loop or reach outside the selection.
        if (Files.isSymbolicLink(source.toPath())) return
        if (source.isDirectory) {
            if (!target.mkdirs() && !target.isDirectory) throw IOException("cannot create ${target.name}")
            source.listFiles()?.forEach { copyTree(it, File(target, it.name), ctx, onBytes) }
            return
        }
        source.inputStream().use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    ctx.checkCancelled()
                    val n = input.read(buffer)
                    if (n < 0) break
                    output.write(buffer, 0, n)
                    onBytes(n.toLong())
                }
                output.fd.sync()
            }
        }
        target.setLastModified(source.lastModified())
    }

    private fun sizeOf(file: File): Long =
        if (file.isDirectory) file.walkTopDown().filter { it.isFile }.sumOf { it.length() } else file.length()

    companion object {
        const val KIND_COPY = "copy"
        const val KIND_MOVE = "move"
        private const val BUFFER = 256 * 1024
    }
}
