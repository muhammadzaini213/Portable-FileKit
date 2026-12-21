package id.filekit.app.core

import java.io.File

/**
 * New names for many files at once. The same rules as
 * rename.rs of the desktop app: the extension stays, nothing is overwritten, and names can be
 * swapped within the selection.
 */
object Rename {

    enum class Order { NAME, DATE, SIZE }

    data class Rule(
        /** Takes the place of the old name; empty keeps it. */
        val name: String = "",
        val find: String = "",
        val replace: String = "",
        val before: String = "",
        val after: String = "",
        /** The first number; without [number] there is none. */
        val number: Boolean = false,
        val start: Long = 1,
        /** At least this many digits: 3 makes "007". */
        val digits: Int = 3,
        val order: Order = Order.NAME,
    )

    /** [problem] is "invalid_name", "exists" or "twice"; a name that does not change is no problem. */
    data class Planned(val file: File, val name: String, val problem: String?)

    data class Move(val from: File, val to: File)

    class Failed(val code: String) : Exception(code)

    /** "photo.jpg" is "photo" and ".jpg", "a.tar.gz" is "a" and ".tar.gz"; a folder or ".profile" has none. */
    private fun split(name: String, folder: Boolean): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || folder) return name to ""
        val at = if (dot > 4 && name.substring(0, dot).endsWith(".tar", ignoreCase = true)) dot - 4 else dot
        return name.substring(0, at) to name.substring(at)
    }

    /** The new name of a file, the [index]-th in the order of the rule. */
    fun newName(rule: Rule, name: String, folder: Boolean, index: Long): String {
        val (stem, extension) = split(name, folder)
        var base = rule.name.trim().ifEmpty { stem }
        if (rule.find.isNotEmpty()) base = base.replace(rule.find, rule.replace)
        val new = StringBuilder(rule.before + base)
        if (rule.number) {
            if (new.isNotEmpty() && new.last() !in " -_(") new.append(' ')
            new.append((rule.start + index).toString().padStart(rule.digits.coerceAtMost(9), '0'))
        }
        new.append(rule.after)
        return new.toString().trim() + extension
    }

    /** The new names of [files], in the order of the numbers, with what stops each one. */
    fun plan(files: List<File>, rule: Rule): List<Planned> {
        val byName = Comparator<File> { a, b -> FileOps.compareNames(a.name, b.name) }
        val order = when (rule.order) {
            Order.NAME -> byName
            Order.DATE -> compareBy<File> { it.lastModified() }.then(byName)
            Order.SIZE -> compareBy<File> { if (it.isDirectory) 0L else it.length() }.then(byName)
        }
        val sorted = files.sortedWith(order)
        val moves = sorted.mapIndexed { i, f -> Move(f, File(f.parentFile, newName(rule, f.name, f.isDirectory, i.toLong()))) }
        return moves.zip(problems(moves)).map { (m, problem) -> Planned(m.from, m.to.name, problem) }
    }

    /** What stops each move. Names are told apart without case, as on Windows, macOS and USB sticks. */
    private fun problems(moves: List<Move>): List<String?> {
        fun lower(f: File) = f.path.lowercase()
        val sources = moves.map { lower(it.from) }.toSet()
        val count = moves.groupingBy { lower(it.to) }.eachCount()
        val names = HashMap<File?, Set<String>>()
        fun taken(f: File) = f.name.lowercase() in names.getOrPut(f.parentFile) {
            f.parentFile?.list()?.mapTo(HashSet()) { it.lowercase() } ?: emptySet()
        }
        return moves.map { m ->
            val (old, new) = m.from.name to m.to.name
            // A name of only an extension would hide the file.
            val hidden = new.startsWith(".") && !old.startsWith(".")
            // "a/b" would move the file into another folder.
            val elsewhere = m.to.parentFile != m.from.parentFile
            when {
                m.to == m.from -> null
                !FileOps.isValidName(new) || new.trim() != new || hidden || elsewhere -> "invalid_name"
                count.getValue(lower(m.to)) > 1 -> "twice"
                taken(m.to) && lower(m.to) !in sources -> "exists"
                else -> null
            }
        }
    }

    /**
     * Renames all of them, or none: by way of free names, so that names can be swapped. Returns
     * the moves that were made, to undo them. Throws [Failed].
     */
    fun apply(all: List<Move>): List<Move> {
        val moves = all.filter { it.to != it.from }
        problems(moves).firstNotNullOfOrNull { it }?.let { throw Failed(it) }
        // First every file gets a free name next to it, then its new one. On a problem every file goes back.
        val parked = mutableListOf<File>()
        fun back() = moves.zip(parked).asReversed().forEach { (m, park) -> park.renameTo(m.from) }
        for ((i, m) in moves.withIndex()) {
            val park = park(m.from, i)
            if (!m.from.exists() || !m.from.renameTo(park)) {
                back()
                throw Failed(if (m.from.exists()) "failed" else "missing")
            }
            parked += park
        }
        for ((i, m) in moves.withIndex()) {
            // A file that came in meanwhile is not overwritten.
            val taken = m.to.exists()
            if (taken || !parked[i].renameTo(m.to)) {
                moves.take(i).zip(parked).asReversed().forEach { (done, park) -> done.to.renameTo(park) }
                back()
                throw Failed(if (taken) "exists" else "failed")
            }
        }
        return moves
    }

    private fun park(file: File, index: Int): File =
        generateSequence(0) { it + 1 }.map { File(file.parentFile, ".filekit-rename-$index-$it") }.first { !it.exists() }

    /** Puts the old names back. */
    fun undo(moves: List<Move>): List<Move> = apply(moves.map { Move(it.to, it.from) })
}
