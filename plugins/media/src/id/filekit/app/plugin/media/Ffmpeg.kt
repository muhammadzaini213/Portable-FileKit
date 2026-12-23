package id.filekit.app.plugin.media

import android.content.Context
import android.net.Uri
import id.filekit.plugin.eachLineUntilClosed
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs the bundled ffmpeg (lib/<abi>/libffmpeg.so, built by native/build-ffmpeg.sh) as a
 * child process. The source is copied into this plugin's cache first, because a child process
 * cannot inherit the content:// file descriptor and MP4/MOV inputs need seeking; the result is
 * written to the cache and then copied to FileKit's output URI.
 */
class Ffmpeg(private val context: Context) {

    private val binary = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")

    val available get() = binary.canExecute()

    /** Source → [target] (a formats.json id). [quality]: 0 = smallest … 2 = best. */
    fun convert(input: Uri, output: Uri, target: String, quality: Int, isCancelled: () -> Boolean, onProgress: (Float) -> Unit) {
        if (!available) throw Unsupported("ffmpeg is missing from this plugin build")
        val work = File(context.cacheDir, "job-${System.nanoTime()}").apply { mkdirs() }
        try {
            val src = File(work, "in")
            context.contentResolver.openInputStream(input)?.use { i -> src.outputStream().use { i.copyTo(it) } }
                ?: throw Unreadable("cannot open input")
            if (isCancelled()) throw Cancelled()
            val info = probe(src)
            val out = File(work, "out")
            val attempts = Commands.plan(info, target, quality)
            if (attempts.isEmpty()) throw Unsupported(target)
            var lastError: RuntimeException? = null
            for (attempt in attempts) {
                out.delete()
                try {
                    val frames = run(listOf("-i", src.path) + attempt.args + listOf(out.path), info.durationUs, isCancelled, onProgress)
                    // A hardware encoder that accepts input but returns nothing: try the next way.
                    if (attempt.encodesVideo && frames == 0L) { lastError = Unsupported("video encoder gave no frames"); continue }
                    if (!out.isFile || out.length() == 0L) { lastError = RuntimeException("no output"); continue }
                    lastError = null
                    break
                } catch (e: Cancelled) {
                    throw e
                } catch (e: RuntimeException) {
                    lastError = e
                }
            }
            lastError?.let { throw it }
            context.contentResolver.openOutputStream(output, "wt")?.use { o -> out.inputStream().use { it.copyTo(o) } }
                ?: throw RuntimeException("cannot open output")
            onProgress(1f)
        } finally {
            work.deleteRecursively()
        }
    }

    /** Stream info from "ffmpeg -i" (it exits with an error after printing it, which is fine). */
    private fun probe(file: File): MediaInfo {
        val p = ProcessBuilder(binary.path, "-hide_banner", "-nostdin", "-i", file.path).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor(30, TimeUnit.SECONDS)
        if ("Invalid data found" in text || "Stream #" !in text) throw Unreadable("not a media file ffmpeg can read")
        return MediaInfo.parse(text)
    }

    /** Runs ffmpeg; returns the number of video frames written (from -progress). */
    private fun run(args: List<String>, durationUs: Long, isCancelled: () -> Boolean, onProgress: (Float) -> Unit): Long {
        val cmd = listOf(binary.path, "-hide_banner", "-nostdin", "-nostats", "-y", "-v", "error", "-progress", "pipe:1") + args
        val p = ProcessBuilder(cmd).start()
        val err = StringBuilder()
        val errThread = Thread {
            p.errorStream.eachLineUntilClosed { if (err.length < 4000) err.appendLine(it) }
        }.apply { start() }
        var frames = 0L
        val outThread = Thread {
            p.inputStream.eachLineUntilClosed { line ->
                when {
                    line.startsWith("frame=") -> frames = line.substringAfter('=').trim().toLongOrNull() ?: frames
                    line.startsWith("out_time_us=") && durationUs > 0 ->
                        line.substringAfter('=').toLongOrNull()?.let { onProgress((it.toFloat() / durationUs).coerceIn(0f, 0.99f)) }
                }
            }
        }.apply { start() }
        while (!p.waitFor(200, TimeUnit.MILLISECONDS)) {
            if (isCancelled()) {
                p.destroy()
                if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
                throw Cancelled()
            }
        }
        outThread.join(2000); errThread.join(2000)
        if (p.exitValue() != 0) {
            val message = err.lines().lastOrNull { it.isNotBlank() }.orEmpty()
            if ("Invalid data" in message) throw Unreadable(message)
            throw RuntimeException(message.ifEmpty { "ffmpeg exit ${p.exitValue()}" })
        }
        return frames
    }
}

/** What "ffmpeg -i" says about a file. */
data class MediaInfo(val durationUs: Long, val video: String?, val audio: String?) {
    companion object {
        private val DURATION = Regex("""Duration: (\d+):(\d+):(\d+)\.(\d+)""")
        private val STREAM = Regex("""Stream #\d+:\d+.*?: (Video|Audio): (\w+)""")

        fun parse(text: String): MediaInfo {
            val d = DURATION.find(text)?.destructured?.let { (h, m, s, cs) ->
                ((h.toLong() * 3600 + m.toLong() * 60 + s.toLong()) * 1_000_000) + cs.padEnd(6, '0').take(6).toLong()
            } ?: 0L
            var video: String? = null
            var audio: String? = null
            for (m in STREAM.findAll(text)) {
                val (type, codec) = m.destructured
                // Cover art in MP3/M4A shows up as a one-frame mjpeg/png "video".
                if (type == "Video" && video == null && codec !in setOf("mjpeg", "png")) video = codec
                if (type == "Audio" && audio == null) audio = codec
            }
            return MediaInfo(d, video, audio)
        }
    }
}

/** ffmpeg arguments per target, best way first. */
object Commands {

    class Attempt(val args: List<String>, val encodesVideo: Boolean)

    private val EVEN = listOf("-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2", "-pix_fmt", "yuv420p")

    fun plan(info: MediaInfo, target: String, quality: Int): List<Attempt> {
        val q = quality.coerceIn(0, 2)
        return when (target) {
            "mp3" -> audio(info, "mp3", listOf("-c:a", "libmp3lame", "-q:a", listOf("6", "4", "2")[q]))
            "ogg" -> audio(info, "ogg", listOf("-c:a", "vorbis", "-strict", "-2", "-b:a", listOf("96k", "128k", "192k")[q]))
            "opus" -> audio(info, "ogg", listOf("-c:a", "opus", "-strict", "-2", "-ar", "48000", "-b:a", listOf("64k", "96k", "128k")[q]))
            "flac" -> audio(info, "flac", listOf("-c:a", "flac"))
            "wav" -> audio(info, "wav", listOf("-c:a", "pcm_s16le"))
            "aac" -> audio(info, "ipod", listOf("-c:a", "aac", "-b:a", listOf("96k", "128k", "192k")[q]))
            "mp4", "mov", "mkv" -> video(info, target, q)
            "webm" -> webm(info, q)
            "gif-anim" -> gif(info, q)
            else -> emptyList()
        }
    }

    private fun audio(info: MediaInfo, muxer: String, codec: List<String>): List<Attempt> {
        if (info.audio == null) throw Unsupported("no audio track")
        return listOf(Attempt(listOf("-vn", "-map", "0:a:0") + codec + listOf("-f", muxer), encodesVideo = false))
    }

    private fun videoBitrate(q: Int) = listOf("1500k", "3000k", "6000k")[q]

    private fun video(info: MediaInfo, target: String, q: Int): List<Attempt> {
        val v = info.video ?: throw Unsupported("no video track")
        val muxer = mapOf("mp4" to "mp4", "mov" to "mov", "mkv" to "matroska").getValue(target)
        val copyable = if (target == "mkv") setOf("h264", "hevc", "mpeg4", "vp8", "vp9", "av1") else setOf("h264", "hevc", "mpeg4")
        val audioOk = if (target == "mkv") setOf("aac", "mp3", "opus", "vorbis", "flac", "ac3") else setOf("aac", "mp3")
        val a = when (info.audio) {
            null -> listOf("-an")
            in audioOk -> listOf("-map", "0:a:0?", "-c:a", "copy")
            else -> listOf("-map", "0:a:0?", "-c:a", "aac", "-b:a", "160k")
        }
        val head = listOf("-map", "0:v:0")
        val tail = a + listOf("-f", muxer) + if (muxer != "matroska") listOf("-movflags", "+faststart") else emptyList()
        return buildList {
            if (v in copyable) add(Attempt(head + listOf("-c:v", "copy") + tail, encodesVideo = false))
            add(Attempt(head + EVEN + listOf("-c:v", "h264_mediacodec", "-b:v", videoBitrate(q), "-g", "60") + tail, encodesVideo = true))
            add(Attempt(head + EVEN + listOf("-c:v", "mpeg4", "-q:v", listOf("6", "4", "2")[q]) + tail, encodesVideo = true))
        }
    }

    private fun webm(info: MediaInfo, q: Int): List<Attempt> {
        val v = info.video ?: throw Unsupported("no video track")
        val a = when (info.audio) {
            null -> listOf("-an")
            "opus", "vorbis" -> listOf("-map", "0:a:0?", "-c:a", "copy")
            else -> listOf("-map", "0:a:0?", "-c:a", "opus", "-strict", "-2", "-ar", "48000", "-b:a", "128k")
        }
        val head = listOf("-map", "0:v:0")
        val tail = a + listOf("-f", "webm")
        return buildList {
            if (v == "vp8" || v == "vp9") add(Attempt(head + listOf("-c:v", "copy") + tail, encodesVideo = false))
            add(Attempt(head + EVEN + listOf("-c:v", "vp9_mediacodec", "-b:v", videoBitrate(q), "-g", "60") + tail, encodesVideo = true))
            add(Attempt(head + EVEN + listOf("-c:v", "vp8_mediacodec", "-b:v", videoBitrate(q), "-g", "60") + tail, encodesVideo = true))
        }
    }

    private fun gif(info: MediaInfo, q: Int): List<Attempt> {
        if (info.video == null) throw Unsupported("no video track")
        val fps = listOf(8, 12, 15)[q]
        val width = listOf(320, 480, 640)[q]
        val filter = "fps=$fps,scale='min($width,iw)':-2:flags=lanczos,split[a][b];[a]palettegen=stats_mode=diff[p];[b][p]paletteuse=dither=bayer:bayer_scale=4"
        return listOf(Attempt(listOf("-map", "0:v:0", "-an", "-vf", filter, "-loop", "0", "-f", "gif"), encodesVideo = true))
    }
}
