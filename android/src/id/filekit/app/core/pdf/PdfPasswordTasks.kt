package id.filekit.app.core.pdf

import id.filekit.app.core.convert.Registry
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import java.io.File
import java.security.SecureRandom

/** One new PDF per input, next to it. Passwords stay in memory and never reach [options]. */
abstract class PdfPasswordTask(
    private val registry: Registry,
    sources: List<File>,
    private val suffix: String,
) : JobTask {

    override val inputs = sources
    override val options = emptyMap<String, String>()

    protected abstract fun convert(source: File, out: File, ctx: JobContext)

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            val temp = File(ctx.workspace, "out-$index.pdf")
            try {
                if (registry.formatOf(source)?.id != "pdf") throw NotPdf()
                convert(source, temp, ctx)
                ctx.checkCancelled()
                val base = source.name.substringBeforeLast('.', source.name)
                outputs += Outputs.place(temp, source.parentFile ?: throw PdfUnreadable("no folder"), "$base ($suffix).pdf")
            } catch (e: CancelledException) {
                throw e
            } catch (e: NotPdf) {
                errors += JobError(source.name, "not_pdf")
            } catch (e: PdfEncrypted) {
                errors += JobError(source.name, "pdf_already_protected")
            } catch (e: PdfWrongPassword) {
                errors += JobError(source.name, "pdf_wrong_password")
            } catch (e: NotProtected) {
                errors += JobError(source.name, "pdf_not_protected")
            } catch (e: PdfUnreadable) {
                errors += JobError(source.name, "pdf_unreadable", e.message.orEmpty())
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

    private class NotPdf : RuntimeException()
    protected class NotProtected : RuntimeException()
}

/**
 * Protect PDFs with AES-256 (#29). [open] is asked on opening; it may be empty when only
 * [permissions] are limited. [owner] lifts the limits.
 */
class ProtectPdfTask(
    registry: Registry,
    sources: List<File>,
    private val open: String,
    private val owner: String,
    private val permissions: PdfPermissions,
) : PdfPasswordTask(registry, sources, "protected") {

    override val kind = KIND

    override fun convert(source: File, out: File, ctx: JobContext) {
        // Without an owner password the limits get a random one nobody knows.
        val master = owner.ifEmpty { if (permissions == PdfPermissions()) open else randomPassword() }
        PdfRewrite.write(PdfDoc(source), out, PdfEncryptor(open, master, permissions), checkCancelled = ctx::checkCancelled)
    }

    private fun randomPassword() = pdfHexString(ByteArray(24).also { SecureRandom().nextBytes(it) }).raw

    companion object { const val KIND = "protect_pdf" }
}

/** Remove a password the user knows, either the open or the owner password (#29). */
class UnlockPdfTask(
    registry: Registry,
    sources: List<File>,
    private val password: String,
) : PdfPasswordTask(registry, sources, "unlocked") {

    override val kind = KIND

    override fun convert(source: File, out: File, ctx: JobContext) {
        val doc = PdfDoc(source, password)
        if (!doc.encrypted) throw NotProtected()
        PdfRewrite.write(doc, out, checkCancelled = ctx::checkCancelled)
    }

    companion object { const val KIND = "unlock_pdf" }
}
