package id.filekit.app.core.codes

import android.graphics.Bitmap
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import java.io.File

/** How a made code is saved. */
enum class CodeFile(val extension: String) { PNG("png"), SVG("svg"), PDF("pdf") }

/** Everything about the look of made codes. */
data class CodeStyle(
    val format: CodeFormat,
    val ecc: Ecc = Ecc.M,
    val size: Int = 600,
    val dark: Int = 0xFF000000.toInt(),
    val light: Int = -1,
    val file: CodeFile = CodeFile.PNG,
)

/** Codes as (name, content) → one file each in [folder]; see [Codes.list] and [Codes.fileName]. */
class CreateCodesTask(
    private val codes: List<Pair<String, String>>,
    private val folder: File,
    private val style: CodeStyle,
) : JobTask {
    override val kind = KIND
    override val inputs = emptyList<File>()
    override val options = mapOf(
        "count" to codes.size.toString(), "format" to style.format.id, "file" to style.file.extension,
        "size" to style.size.toString(), "ecc" to style.ecc.name,
    )

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        codes.forEachIndexed { index, (name, content) ->
            ctx.checkCancelled()
            val fileName = "${Codes.fileName(name, content)}.${style.file.extension}"
            ctx.report(Progress(index, codes.size, fileName, index.toFloat() / codes.size))
            try {
                val temp = File(ctx.workspace, "code-$index.${style.file.extension}")
                write(Codes.modules(content, style.format, style.ecc), temp)
                outputs += Outputs.place(temp, folder, fileName)
            } catch (e: CancelledException) {
                throw e
            } catch (e: CodeProblem) {
                errors += JobError(name.ifBlank { content.take(40) }, "code_${e.code}", e.detail)
            } catch (e: Exception) {
                errors += JobError(fileName, "failed", e.message ?: e.javaClass.simpleName)
            }
        }
        return JobResult(outputs, errors)
    }

    private fun write(modules: Modules, file: File) {
        when (style.file) {
            CodeFile.PNG -> {
                val scale = Codes.scale(modules, style.size)
                val bitmap = Bitmap.createBitmap(Codes.pixels(modules, scale, style.dark, style.light),
                    modules.width * scale, modules.height * scale, Bitmap.Config.ARGB_8888)
                file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            CodeFile.SVG -> file.writeText(Codes.svg(modules, style.size, style.dark, style.light))
            CodeFile.PDF -> file.writeBytes(Codes.pdf(modules, style.size, style.dark, style.light))
        }
    }

    companion object {
        const val KIND = "codes"
    }
}
