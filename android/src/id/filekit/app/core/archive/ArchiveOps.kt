package id.filekit.app.core.archive

import id.filekit.app.core.Links
import id.filekit.app.core.compress.Level
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.FileHeader
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.CompressionLevel
import net.lingala.zip4j.model.enums.CompressionMethod
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.MemoryLimitException
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipParameters
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

/** The archive needs a password, or the given one is wrong. */
class ArchivePassword() : RuntimeException("password required")

/** An entry would be written outside the destination folder. */
class ArchiveUnsafe(val why: String) : RuntimeException(why)

/** The archive expands far beyond its size: treated as a zip bomb. */
class ArchiveBomb : RuntimeException("archive expands too much")

/** Opening the archive needs more memory than the app may use. */
class ArchiveTooLarge : RuntimeException("archive needs too much memory")

/** This Android is too old for the library that reads or writes the format. */
class ArchiveNeedsAndroid : RuntimeException("needs a newer Android")

/** The archive is damaged or not a format FileKit can open. */
class ArchiveUnreadable(message: String) : RuntimeException(message)

/**
 * Create and extract archives with the vendored pure-Java libraries (see libs/NOTICE.md):
 * ZIP with optional AES-256 (zip4j), 7Z/TAR/TAR.GZ/TAR.XZ/GZ/BZ2 (commons-compress + xz).
 * Extraction is safe: entries with absolute paths or ".." are rejected, links are skipped,
 * and the total expanded size is capped by an absolute limit and a ratio to the archive size.
 */
object ArchiveOps {

    enum class Format(val id: String, val ext: String) {
        ZIP("zip", "zip"),
        SEVEN_Z("7z", "7z"),
        TAR("tar", "tar"),
        TAR_GZ("tar.gz", "tar.gz"),
        TAR_XZ("tar.xz", "tar.xz"),
        GZ("gz", "gz"),
        BZ2("bz2", "bz2"),
    }

    fun formatOf(id: String): Format? = Format.values().firstOrNull { it.id == id }

    /** ZIP works everywhere; the library for the others needs java.nio.file, so Android 8.0. */
    fun canUse(format: Format) = format == Format.ZIP || Links.HAS_NIO

    val CREATE_FORMATS = listOf(Format.ZIP, Format.SEVEN_Z, Format.TAR_GZ, Format.TAR_XZ).filter(::canUse)

    /** All files and folders under [sources], each with its archive-relative name. */
    fun entriesFor(sources: List<File>): List<Pair<File, String>> {
        val out = ArrayList<Pair<File, String>>()
        fun walk(file: File, rel: String) {
            out += file to rel
            if (file.isDirectory && !Links.isLink(file)) {
                file.listFiles()?.sortedBy { it.name.lowercase() }?.forEach { child ->
                    if (!Links.isLink(child)) walk(child, "$rel/${child.name}")
                }
            }
        }
        sources.forEach { if (it.exists()) walk(it, it.name) }
        return out
    }

    // --- Create ---------------------------------------------------------------

    fun create(
        out: File,
        format: Format,
        sources: List<File>,
        level: Level,
        password: String?,
        check: () -> Unit = {},
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ) {
        createEntries(out, format, entriesFor(sources), level, password, check, onProgress)
    }

    fun createEntries(
        out: File,
        format: Format,
        entries: List<Pair<File, String>>,
        level: Level,
        password: String?,
        check: () -> Unit = {},
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ) {
        if (!canUse(format)) throw ArchiveNeedsAndroid()
        when (format) {
            Format.ZIP -> createZip(out, entries, level, password, check, onProgress)
            Format.SEVEN_Z -> create7z(out, entries, level, password, check, onProgress)
            Format.TAR -> createTar(out, entries, null, 0, check, onProgress)
            Format.TAR_GZ -> createTarGz(out, entries, level, check, onProgress)
            Format.TAR_XZ -> createTarXz(out, entries, level, check, onProgress)
            Format.GZ, Format.BZ2 -> throw ArchiveUnreadable("cannot create this archive type")
        }
    }

    private fun zipParams(rel: String, dir: Boolean, level: Level, password: String?): ZipParameters =
        ZipParameters().apply {
            compressionMethod = CompressionMethod.DEFLATE
            compressionLevel = when (level) {
                Level.HIGH -> CompressionLevel.FASTEST
                Level.MEDIUM -> CompressionLevel.NORMAL
                Level.LOW -> CompressionLevel.MAXIMUM
            }
            fileNameInZip = if (dir) "$rel/" else rel
            if (!password.isNullOrEmpty()) {
                isEncryptFiles = true
                encryptionMethod = EncryptionMethod.AES
                aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
            }
        }

    private fun createZip(
        out: File, entries: List<Pair<File, String>>, level: Level, password: String?,
        check: () -> Unit, onProgress: (Int, Int) -> Unit,
    ) {
        val zip = ZipOutputStream(out.outputStream().buffered(), password?.takeIf { it.isNotEmpty() }?.toCharArray())
        try {
            entries.forEachIndexed { i, (file, rel) ->
                check()
                val dir = file.isDirectory
                zip.putNextEntry(zipParams(rel, dir, level, password))
                if (!dir) file.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        check()
                        val n = input.read(buf)
                        if (n < 0) break
                        zip.write(buf, 0, n)
                    }
                }
                zip.closeEntry()
                onProgress(i + 1, entries.size)
            }
        } finally {
            zip.close()
        }
    }

    private fun create7z(
        out: File, entries: List<Pair<File, String>>, level: Level, password: String?,
        check: () -> Unit, onProgress: (Int, Int) -> Unit,
    ) {
        val pw = password?.takeIf { it.isNotEmpty() }?.toCharArray()
        val seven = if (pw != null) SevenZOutputFile(out, pw) else SevenZOutputFile(out)
        try {
            val preset = when (level) {
                Level.HIGH -> 1
                Level.MEDIUM -> 5
                Level.LOW -> 9
            }
            seven.setContentMethods(listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, lzma(preset))))
            entries.forEachIndexed { i, (file, rel) ->
                check()
                val dir = file.isDirectory
                val entry = SevenZArchiveEntry()
                entry.name = if (dir) "$rel/" else rel
                entry.setDirectory(dir)
                entry.setHasStream(!dir)
                entry.setLastModifiedDate(file.lastModified())
                if (!dir) entry.size = file.length()
                seven.putArchiveEntry(entry)
                if (!dir) file.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        check()
                        val n = input.read(buf)
                        if (n < 0) break
                        seven.write(buf, 0, n)
                    }
                }
                seven.closeArchiveEntry()
                onProgress(i + 1, entries.size)
            }
            seven.finish()
        } finally {
            seven.close()
        }
    }

    /**
     * The dictionary decides the memory: about 12 times its size while packing, so preset 9
     * would want 674 MB. It is kept to what the app's heap allows.
     */
    private fun lzma(preset: Int): LZMA2Options = LZMA2Options(preset).apply {
        var dict = 8 shl 20
        while (dict > (1 shl 20) && dict * 12L > Runtime.getRuntime().maxMemory() / 5 * 2) dict /= 2
        if (dictSize > dict) dictSize = dict
    }

    private fun tarEntries(entries: List<Pair<File, String>>): List<Pair<File, TarArchiveEntry>> =
        entries.map { (file, rel) ->
            val name = if (file.isDirectory) "$rel/" else rel
            file to TarArchiveEntry(file, name)
        }

    private fun writeTar(
        out: OutputStream, entries: List<Pair<File, String>>,
        check: () -> Unit, onProgress: (Int, Int) -> Unit,
    ) {
        val tar = TarArchiveOutputStream(out)
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
        val list = tarEntries(entries)
        list.forEachIndexed { i, (file, entry) ->
            check()
            tar.putArchiveEntry(entry)
            if (!file.isDirectory) file.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    check()
                    val n = input.read(buf)
                    if (n < 0) break
                    tar.write(buf, 0, n)
                }
            }
            tar.closeArchiveEntry()
            onProgress(i + 1, list.size)
        }
        tar.finish()
        tar.flush()
    }

    private fun createTar(
        out: File, entries: List<Pair<File, String>>, sink: ((OutputStream) -> OutputStream)?,
        gzipLevel: Int, check: () -> Unit, onProgress: (Int, Int) -> Unit,
    ) {
        FileOutputStream(out).buffered().use { raw ->
            val wrapped = sink?.invoke(raw) ?: raw
            writeTar(wrapped, entries, check, onProgress)
        }
    }

    private fun createTarGz(
        out: File, entries: List<Pair<File, String>>, level: Level,
        check: () -> Unit, onProgress: (Int, Int) -> Unit,
    ) {
        val gzLevel = when (level) {
            Level.HIGH -> 1
            Level.MEDIUM -> 6
            Level.LOW -> 9
        }
        FileOutputStream(out).buffered().use { raw ->
            val params = GzipParameters().apply {
                compressionLevel = gzLevel
                modificationTime = System.currentTimeMillis() / 1000
            }
            val gz = GzipCompressorOutputStream(raw, params)
            writeTar(gz, entries, check, onProgress)
            gz.finish()
        }
    }

    private fun createTarXz(
        out: File, entries: List<Pair<File, String>>, level: Level,
        check: () -> Unit, onProgress: (Int, Int) -> Unit,
    ) {
        val preset = when (level) {
            Level.HIGH -> 1
            Level.MEDIUM -> 5
            Level.LOW -> 9
        }
        FileOutputStream(out).buffered().use { raw ->
            val xz = XZOutputStream(raw, lzma(preset))
            writeTar(xz, entries, check, onProgress)
            xz.finish()
        }
    }

    // --- Extract --------------------------------------------------------------

    private const val MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024
    private const val MAX_ENTRIES = 200_000
    private const val RATIO_LIMIT = 100L
    private const val RATIO_MIN_BYTES = 32L * 1024 * 1024

    /** What unpacking may use: 7Z and XZ files choose their own dictionary size, up to 1.5 GB. */
    private fun memoryLimitKb(): Int = (Runtime.getRuntime().maxMemory() / 1024 * 3 / 5).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    private class Guard(private val archiveSize: Long) {
        private var total = 0L
        private var entries = 0

        /** Millions of empty files fill a disk too, without adding a byte. */
        fun entry() {
            if (++entries > MAX_ENTRIES) throw ArchiveBomb()
        }

        fun add(n: Int) {
            total += n
            if (total > MAX_TOTAL_BYTES) throw ArchiveBomb()
            if (total > RATIO_MIN_BYTES && total > archiveSize.coerceAtLeast(1) * RATIO_LIMIT) throw ArchiveBomb()
        }
    }

    private fun copy(input: InputStream, out: OutputStream, guard: Guard, check: () -> Unit) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            check()
            val n = input.read(buf)
            if (n < 0) break
            guard.add(n)
            out.write(buf, 0, n)
        }
    }

    /** "./": the folder that was packed itself, as in "tar -C folder .". There is nothing to create for it. */
    private fun isRoot(raw: String): Boolean = raw.replace('\\', '/').let { name ->
        name.startsWith(".") && name.split('/').all { it.isEmpty() || it == "." }
    }

    /** Safe relative path for an archive entry; throws [ArchiveUnsafe] otherwise. */
    fun safeName(raw: String): String {
        if (raw.isEmpty()) throw ArchiveUnsafe("empty name")
        val name = raw.replace('\\', '/')
        if (name.startsWith("/")) throw ArchiveUnsafe("absolute path")
        if (name.length >= 2 && name[1] == ':') throw ArchiveUnsafe("drive letter")
        val parts = name.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty()) throw ArchiveUnsafe("empty name")
        if (parts.any { it == ".." }) throw ArchiveUnsafe(".. in path")
        if ('\u0000' in name) throw ArchiveUnsafe("zero byte in a name")
        if (parts.any { it.toByteArray().size > 255 }) throw ArchiveUnreadable("name too long")
        return parts.joinToString("/")
    }

    private fun targetFile(destDir: File, rel: String): File {
        val root = destDir.canonicalFile
        val target = File(root, rel).canonicalFile
        val prefix = root.path + File.separator
        if (target.path != root.path && !target.path.startsWith(prefix)) throw ArchiveUnsafe("outside folder")
        return target
    }

    /**
     * Extracts a folder-style archive (ZIP, 7Z, TAR, TAR.GZ, TAR.XZ) into [destDir].
     * For GZ/BZ2 use [extractSingle].
     */
    fun extract(
        archive: File,
        format: Format,
        destDir: File,
        password: String?,
        check: () -> Unit = {},
        onEntry: (name: String, bytes: Long) -> Unit = { _, _ -> },
    ) {
        if (!canUse(format)) throw ArchiveNeedsAndroid()
        if (archive.length() == 0L) throw ArchiveUnreadable("empty file")
        destDir.mkdirs()
        when (format) {
            Format.ZIP -> extractZip(archive, destDir, password, check, onEntry)
            Format.SEVEN_Z -> extract7z(archive, destDir, password, check, onEntry)
            Format.TAR -> extractTar(archive, Format.TAR, destDir, check, onEntry)
            Format.TAR_GZ -> extractTar(archive, Format.TAR_GZ, destDir, check, onEntry)
            Format.TAR_XZ -> extractTar(archive, Format.TAR_XZ, destDir, check, onEntry)
            Format.GZ, Format.BZ2 -> throw ArchiveUnreadable("single-stream archive")
        }
    }

    private fun extractZip(
        archive: File, destDir: File, password: String?,
        check: () -> Unit, onEntry: (String, Long) -> Unit,
    ) {
        val pw = password?.takeIf { it.isNotEmpty() }?.toCharArray()
        val zip = ZipFile(archive, pw)
        try {
            val headers: List<FileHeader> = try {
                zip.fileHeaders
            } catch (e: ZipException) {
                throw ArchiveUnreadable(e.message ?: "cannot read zip")
            }
            val guard = Guard(archive.length())
            for (header in headers) {
                check()
                guard.entry()
                if (isRoot(header.fileName)) continue
                val rel = safeName(header.fileName)
                if (header.isDirectory) {
                    targetFile(destDir, rel).mkdirs()
                    continue
                }
                if (header.isEncrypted && pw == null) throw ArchivePassword()
                val target = targetFile(destDir, rel)
                target.parentFile?.mkdirs()
                try {
                    zip.getInputStream(header).use { input ->
                        target.outputStream().buffered().use { out -> copy(input, out, guard, check) }
                    }
                } catch (e: ArchiveUnsafe) {
                    throw e
                } catch (e: ArchiveBomb) {
                    throw e
                } catch (e: ZipException) {
                    val msg = (e.message ?: "").lowercase()
                    if (pw != null && (msg.contains("password") || msg.contains("decrypt") || msg.contains("mac"))) throw ArchivePassword()
                    throw ArchiveUnreadable(e.message ?: "cannot read entry")
                } catch (e: IOException) {
                    val msg = (e.message ?: "").lowercase()
                    if (pw != null && msg.contains("password")) throw ArchivePassword()
                    throw ArchiveUnreadable(e.message ?: "cannot read entry")
                }
                onEntry(rel, target.length())
            }
        } finally {
            zip.close()
        }
    }

    private fun extract7z(
        archive: File, destDir: File, password: String?,
        check: () -> Unit, onEntry: (String, Long) -> Unit,
    ) {
        val pw = password?.takeIf { it.isNotEmpty() }?.toCharArray()
        val seven: SevenZFile = try {
            SevenZFile.builder().setFile(archive).setPassword(pw).setMaxMemoryLimitKb(memoryLimitKb()).get()
        } catch (e: PasswordRequiredException) {
            throw ArchivePassword()
        } catch (e: MemoryLimitException) {
            throw ArchiveTooLarge()
        } catch (e: Exception) {
            if ((e.message ?: "").lowercase().contains("password")) throw ArchivePassword()
            throw ArchiveUnreadable(e.message ?: "cannot read 7z")
        }
        try {
            val guard = Guard(archive.length())
            while (true) {
                check()
                val next: SevenZArchiveEntry? = try {
                    seven.nextEntry
                } catch (e: MemoryLimitException) {
                    throw ArchiveTooLarge()
                } catch (e: Exception) {
                    if ((e.message ?: "").lowercase().contains("password")) throw ArchivePassword()
                    throw ArchiveUnreadable(e.message ?: "cannot read 7z")
                }
                val entry: SevenZArchiveEntry = next ?: break
                guard.entry()
                if (entry.isAntiItem || isRoot(entry.name)) continue
                val rel = safeName(entry.name)
                if (entry.isDirectory) {
                    targetFile(destDir, rel).mkdirs()
                    continue
                }
                val target = targetFile(destDir, rel)
                target.parentFile?.mkdirs()
                try {
                    target.outputStream().buffered().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            check()
                            val n = seven.read(buf)
                            if (n < 0) break
                            guard.add(n)
                            out.write(buf, 0, n)
                        }
                    }
                } catch (e: ArchiveBomb) {
                    throw e
                } catch (e: MemoryLimitException) {
                    throw ArchiveTooLarge()
                } catch (e: IOException) {
                    if ((e.message ?: "").lowercase().contains("password")) throw ArchivePassword()
                    throw ArchiveUnreadable(e.message ?: "cannot read 7z entry")
                }
                onEntry(rel, target.length())
            }
        } finally {
            seven.close()
        }
    }

    private fun extractTar(
        archive: File, format: Format, destDir: File,
        check: () -> Unit, onEntry: (String, Long) -> Unit,
    ) {
        archive.inputStream().buffered().use { raw ->
            try {
                val stream: InputStream = when (format) {
                    Format.TAR -> raw
                    Format.TAR_GZ -> GzipParts(raw)
                    Format.TAR_XZ -> XZCompressorInputStream(raw, true, memoryLimitKb())
                    else -> throw ArchiveUnreadable("not a tar")
                }
                TarArchiveInputStream(stream).use { tar ->
                    val guard = Guard(archive.length())
                    while (true) {
                        check()
                        val entry: TarArchiveEntry = try {
                            tar.getNextEntry()
                        } catch (e: MemoryLimitException) {
                            throw e
                        } catch (e: IOException) {
                            throw ArchiveUnreadable(e.message ?: "cannot read tar")
                        } ?: break
                        guard.entry()
                        if (entry.isSymbolicLink || entry.isLink || isRoot(entry.name)) continue
                        val rel = safeName(entry.name)
                        if (entry.isDirectory) {
                            targetFile(destDir, rel).mkdirs()
                            continue
                        }
                        if (!entry.isFile) continue
                        val target = targetFile(destDir, rel)
                        target.parentFile?.mkdirs()
                        target.outputStream().buffered().use { out -> copy(tar, out, guard, check) }
                        onEntry(rel, target.length())
                    }
                }
            } catch (e: ArchiveUnsafe) {
                throw e
            } catch (e: ArchiveBomb) {
                throw e
            } catch (e: ArchiveUnreadable) {
                throw e
            } catch (e: MemoryLimitException) {
                throw ArchiveTooLarge()
            } catch (e: IOException) {
                throw ArchiveUnreadable(e.message ?: "cannot read archive")
            }
        }
    }

    /**
     * All parts of a GZ file, one after the other. The library can do that too, but it refuses
     * files that are filled up with zeros at the end, which gzip accepts.
     */
    private class GzipParts(private val raw: InputStream) : InputStream() {
        private var part: InputStream? = GzipCompressorInputStream(raw) // leaves raw right after the part

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (true) {
                val n = (part ?: return -1).read(b, off, len)
                if (n > 0) return n
                part = nextPart()
            }
        }

        private fun nextPart(): InputStream? {
            var next: Int
            do { raw.mark(1); next = raw.read() } while (next == 0)
            if (next < 0) return null
            raw.reset()
            return GzipCompressorInputStream(raw)
        }

        override fun close() = raw.close()
    }

    /** Decompresses a GZ or BZ2 file, with all its parts, to [outFile]. */
    fun extractSingle(archive: File, format: Format, outFile: File, check: () -> Unit = {}) {
        if (!canUse(format)) throw ArchiveNeedsAndroid()
        archive.inputStream().buffered().use { raw ->
            try {
                val stream: InputStream = when (format) {
                    Format.GZ -> GzipParts(raw)
                    Format.BZ2 -> BZip2CompressorInputStream(raw, true)
                    else -> throw ArchiveUnreadable("not a single-stream archive")
                }
                val guard = Guard(archive.length())
                outFile.parentFile?.mkdirs()
                stream.use { input ->
                    outFile.outputStream().buffered().use { out -> copy(input, out, guard, check) }
                }
            } catch (e: ArchiveBomb) {
                throw e
            } catch (e: IOException) {
                throw ArchiveUnreadable(e.message ?: "cannot decompress")
            }
        }
    }

    // --- Repack (Convert menu) ------------------------------------------------

    /** Converts an archive to another archive format by extracting it to [tmpDir] and packing again. */
    fun repack(
        source: File,
        from: Format,
        to: Format,
        out: File,
        tmpDir: File,
        level: Level = Level.MEDIUM,
        check: () -> Unit = {},
    ) {
        tmpDir.mkdirs()
        val entries: List<Pair<File, String>>
        if (from == Format.GZ || from == Format.BZ2) {
            val name = source.name.removeSuffix(".${from.ext}").ifEmpty { "data" }
            val extracted = File(tmpDir, name)
            extractSingle(source, from, extracted, check)
            entries = listOf(extracted to name)
        } else {
            val dir = File(tmpDir, "tree").apply { mkdirs() }
            extract(source, from, dir, null, check)
            entries = dir.listFiles()?.sortedBy { it.name.lowercase() }?.flatMap { child ->
                entriesFor(listOf(child))
            } ?: emptyList()
        }
        if (entries.isEmpty()) throw ArchiveUnreadable("archive is empty")
        createEntries(out, to, entries, level, null, check)
    }
}
