package id.filekit.app.plugin.ocr

import android.content.Context
import android.net.Uri
import id.filekit.plugin.eachLineUntilClosed
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Runs the bundled tesseract (lib/<abi>/libtesseract.so, built by native/build-tesseract.sh) as
 * a child process on one page picture. The picture is a PGM that FileKit made; it is copied into
 * this plugin's cache first, because a child process cannot inherit the content:// descriptor.
 *
 * Tesseract writes a PDF with only the invisible text (textonly_pdf), the size of the picture
 * at [dpi]. FileKit lays it over the page, so the page itself is never encoded again.
 */
class Tesseract(private val context: Context) {

    private val binary = File(context.applicationInfo.nativeLibraryDir, "libtesseract.so")

    val available get() = binary.canExecute()

    /**
     * [output] gets the text PDF, or with [withText] a ZIP of page.pdf and page.txt.
     * [languages]: "eng", "ind" or "eng+ind".
     */
    fun recognize(
        input: Uri, output: Uri, languages: String, dpi: Int, withText: Boolean,
        isCancelled: () -> Boolean,
    ) {
        if (!available) throw Unsupported("tesseract is missing from this plugin build")
        if (languages !in LANGUAGES) throw Unsupported("language $languages")
        val tessdata = models()
        val work = File(context.cacheDir, "job-${System.nanoTime()}").apply { mkdirs() }
        try {
            val src = File(work, "page.pgm")
            context.contentResolver.openInputStream(input)?.use { i -> src.outputStream().use { i.copyTo(it) } }
                ?: throw Unreadable("cannot open input")
            if (isCancelled()) throw Cancelled()
            val base = File(work, "page")
            run(Commands.recognize(binary.path, src.path, base.path, tessdata.path, languages, dpi, withText), isCancelled)
            val pdf = File(work, "page.pdf")
            if (!pdf.isFile || pdf.length() == 0L) throw RuntimeException("tesseract wrote no PDF")
            context.contentResolver.openOutputStream(output, "wt")?.use { o ->
                if (!withText) pdf.inputStream().use { it.copyTo(o) }
                else ZipOutputStream(o).use { zip ->
                    zip.putNextEntry(ZipEntry("page.pdf")); pdf.inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                    zip.putNextEntry(ZipEntry("page.txt"))
                    File(work, "page.txt").takeIf { it.isFile }?.inputStream()?.use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            } ?: throw RuntimeException("cannot open output")
        } finally {
            work.deleteRecursively()
        }
    }

    /**
     * The models, unpacked from the APK's assets once per plugin version into a folder of their
     * own (tesseract can only read them from files).
     */
    @Synchronized
    private fun models(): File {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)
        val dir = File(context.noBackupFilesDir, "tessdata-$version")
        val done = File(dir, ".done")
        if (done.isFile) return dir
        context.noBackupFilesDir.listFiles().orEmpty().filter { it.name.startsWith("tessdata") }.forEach { it.deleteRecursively() }
        dir.mkdirs()
        for (name in context.assets.list("tessdata").orEmpty()) {
            val target = File(dir, name)
            context.assets.open("tessdata/$name").use { i -> target.outputStream().use { i.copyTo(it) } }
        }
        done.createNewFile()
        return dir
    }

    private fun run(cmd: List<String>, isCancelled: () -> Boolean) {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val log = StringBuilder()
        val reader = Thread {
            p.inputStream.eachLineUntilClosed { if (log.length < 4000) log.appendLine(it) }
        }.apply { start() }
        while (!p.waitFor(200, TimeUnit.MILLISECONDS)) {
            if (isCancelled()) {
                p.destroy()
                if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
                throw Cancelled()
            }
        }
        reader.join(2000)
        if (p.exitValue() != 0) {
            val message = log.lines().lastOrNull { it.isNotBlank() }.orEmpty()
            if ("Error in pixRead" in log || "Unsupported image" in log) throw Unreadable(message)
            throw RuntimeException(message.ifEmpty { "tesseract exit ${p.exitValue()}" })
        }
    }

    companion object {
        val LANGUAGES = setOf("eng", "ind", "eng+ind")
    }
}

/** The tesseract command line; plain so a JVM check can read it. */
object Commands {
    fun recognize(
        binary: String, input: String, outputBase: String, tessdata: String,
        languages: String, dpi: Int, withText: Boolean,
    ): List<String> = buildList {
        addAll(listOf(binary, input, outputBase, "--tessdata-dir", tessdata, "-l", languages))
        // tessdata_fast has only the LSTM engine.
        addAll(listOf("--oem", "1", "--dpi", dpi.coerceIn(70, 1200).toString()))
        addAll(listOf("-c", "tessedit_create_pdf=1", "-c", "textonly_pdf=1"))
        if (withText) addAll(listOf("-c", "tessedit_create_txt=1"))
    }
}
