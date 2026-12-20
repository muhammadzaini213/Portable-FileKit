package id.filekit.app.core.jobs

import id.filekit.app.core.FileOps
import java.io.File

/** Moving a finished file out of the job workspace. */
object Outputs {

    /**
     * Moves [temp] into [dir] as [name], or "name (2).ext" when taken: never overwrites.
     * The workspace may be on another volume, so it falls back to copy + delete.
     */
    fun place(temp: File, dir: File, name: String): File {
        val output = File(dir, FileOps.freeName(dir, name))
        moveOrCopy(temp, output)
        return output
    }

    fun moveOrCopy(from: File, to: File) {
        if (from.renameTo(to)) return
        try {
            from.copyTo(to)
        } catch (e: Exception) {
            to.delete()
            throw e
        } finally {
            from.delete()
        }
    }
}
