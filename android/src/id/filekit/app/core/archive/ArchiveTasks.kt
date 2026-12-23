package id.filekit.app.core.archive

import id.filekit.app.core.FileOps
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import java.io.File

private fun baseName(file: File) = file.name.substringBeforeLast('.', file.name)

private fun archiveError(source: File, e: Throwable): JobError? = when (e) {
    is CancelledException -> throw e
    is ArchivePassword -> JobError(source.name, "archive_password")
    is ArchiveUnsafe -> JobError(source.name, "archive_unsafe", e.why)
    is ArchiveBomb -> JobError(source.name, "archive_bomb")
    is ArchiveTooLarge, is OutOfMemoryError -> JobError(source.name, "too_large")
    is ArchiveNeedsAndroid -> JobError(source.name, "archive_needs_android")
    is ArchiveUnreadable -> JobError(source.name, "archive_unreadable", e.message.orEmpty())
    else -> null
}

/** Make one archive out of the selected files and folders. */
class CreateArchiveTask(
    private val registry: Registry,
    sources: List<File>,
    private val format: ArchiveOps.Format,
    private val level: Level,
    private val password: String?,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = mapOf(
        "format" to format.id,
        "level" to level.name.lowercase(),
        "encrypted" to (!password.isNullOrEmpty()).toString(),
    )

    override fun run(ctx: JobContext): JobResult {
        val usable = inputs.filter { it.exists() }
        if (usable.isEmpty()) return JobResult(emptyList(), listOf(JobError(inputs.firstOrNull()?.name.orEmpty(), "missing")))
        val first = usable.first()
        val dir = first.parentFile ?: return JobResult(emptyList(), listOf(JobError(first.name, "failed", "no folder")))
        val temp = File(ctx.workspace, "out.${format.ext}")
        return try {
            ctx.report(Progress(0, 1, first.name, 0f))
            ArchiveOps.create(
                temp, format, usable, level, password,
                check = { ctx.checkCancelled() },
                onProgress = { done, total ->
                    ctx.report(Progress(0, 1, first.name, (done.toFloat() / total.coerceAtLeast(1)) * 0.95f))
                },
            )
            ctx.checkCancelled()
            val name = if (usable.size == 1) "${baseName(first)}.${format.ext}" else "${baseName(first)} (archive).${format.ext}"
            val output = Outputs.place(temp, dir, name)
            ctx.report(Progress(0, 1, first.name, 1f))
            JobResult(listOf(output), emptyList())
        } catch (e: CancelledException) {
            throw e
        } catch (e: OutOfMemoryError) {
            JobResult(emptyList(), listOfNotNull(archiveError(first, e)))
        } catch (e: Exception) {
            archiveError(first, e)?.let { return JobResult(emptyList(), listOf(it)) }
            JobResult(emptyList(), listOf(JobError(first.name, "failed", e.message ?: e.javaClass.simpleName)))
        }
    }

    companion object { const val KIND = "archive_create" }
}

/** Extract each selected archive next to itself. GZ and BZ2 make one file; others a folder. */
class ExtractArchiveTask(
    private val registry: Registry,
    sources: List<File>,
    private val password: String?,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = mapOf("encrypted" to (!password.isNullOrEmpty()).toString())

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            val formatInfo = registry.formatOf(source)
            val format = formatInfo?.let { ArchiveOps.formatOf(it.id) }
            if (format == null) {
                errors += JobError(source.name, "not_archive")
                return@forEachIndexed
            }
            try {
                val dir = source.parentFile ?: throw ArchiveUnreadable("no folder")
                val lower = source.name.lowercase()
                val ext = formatInfo.extensions.filter { lower.endsWith(".$it") }.maxByOrNull { it.length }
                val base = if (ext != null) source.name.dropLast(ext.length + 1) else baseName(source)
                if (format == ArchiveOps.Format.GZ || format == ArchiveOps.Format.BZ2) {
                    val outName = base.ifEmpty { "extracted" }
                    val temp = File(ctx.workspace, "s$index")
                    ArchiveOps.extractSingle(source, format, temp) { ctx.checkCancelled() }
                    ctx.checkCancelled()
                    outputs += Outputs.place(temp, dir, outName)
                } else {
                    val work = File(ctx.workspace, "x$index").apply { mkdirs() }
                    ArchiveOps.extract(
                        source, format, work, password,
                        check = { ctx.checkCancelled() },
                        onEntry = { name, bytes ->
                            ctx.report(Progress(index, inputs.size, "$name  $bytes", (index + 0.5f) / inputs.size))
                        },
                    )
                    ctx.checkCancelled()
                    val dest = File(dir, FileOps.freeName(dir, base.ifEmpty { "extracted" }))
                    moveDir(work, dest)
                    outputs += dest
                }
            } catch (e: CancelledException) {
                throw e
            } catch (e: OutOfMemoryError) {
                errors += listOfNotNull(archiveError(source, e))
            } catch (e: Exception) {
                val known = archiveError(source, e)
                if (known != null) errors += known
                else errors += JobError(source.name, "archive_unreadable", e.message ?: e.javaClass.simpleName)
            }
        }
        if (inputs.isNotEmpty()) ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors)
    }

    private fun moveDir(from: File, to: File) {
        if (from.renameTo(to)) return
        from.copyRecursively(to, overwrite = false)
        FileOps.deleteTree(from)
    }

    companion object { const val KIND = "archive_extract" }
}
