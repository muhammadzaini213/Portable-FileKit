package id.filekit.app.core.meta

import id.filekit.app.core.convert.Registry
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import id.filekit.app.core.pdf.PdfEncrypted
import id.filekit.app.core.pdf.PdfUnreadable
import java.io.EOFException
import java.io.File

/** Remove metadata (#30): writes "name (clean).ext" next to each input; inputs stay as they are. */
class MetadataTask(private val registry: Registry, sources: List<File>) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = emptyMap<String, String>()

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            val format = registry.formatOf(source)?.id
            val ext = source.extension.ifEmpty { "bin" }
            val temp = File(ctx.workspace, "out-$index.$ext")
            try {
                if (format == null || !Metadata.supports(format)) throw MetadataUnsupported()
                Metadata.strip(format, source, temp) { ctx.isCancelled }
                ctx.checkCancelled()
                val base = source.name.substringBeforeLast('.', source.name)
                outputs += Outputs.place(temp, source.parentFile ?: throw MetadataUnsupported(), "$base (clean).$ext")
            } catch (e: CancelledException) {
                throw e
            } catch (e: MetadataUnsupported) {
                errors += JobError(source.name, "metadata_unsupported")
            } catch (e: PdfEncrypted) {
                errors += JobError(source.name, "pdf_encrypted")
            } catch (e: PdfUnreadable) {
                errors += JobError(source.name, "pdf_unreadable")
            } catch (e: EOFException) {
                errors += JobError(source.name, "unreadable")
            } catch (e: OutOfMemoryError) {
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                errors += JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)
            } finally {
                temp.delete()
            }
        }
        ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors)
    }

    companion object {
        const val KIND = "metadata"
    }
}
