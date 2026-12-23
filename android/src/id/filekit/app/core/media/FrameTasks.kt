package id.filekit.app.core.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.os.Build
import id.filekit.app.core.FileOps
import id.filekit.app.core.compress.Level
import id.filekit.app.core.convert.Registry
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.jobs.CancelledException
import id.filekit.app.core.jobs.JobContext
import id.filekit.app.core.jobs.JobError
import id.filekit.app.core.jobs.JobResult
import id.filekit.app.core.jobs.JobTask
import id.filekit.app.core.jobs.Outputs
import id.filekit.app.core.jobs.Progress
import java.io.File
import kotlin.math.max

/** The file has sound, but no pictures. */
class MediaNoVideo : RuntimeException("no video track")

private fun baseName(file: File) = file.name.substringBeforeLast('.', file.name)

private fun frameError(source: File, e: Exception): JobError = when (e) {
    is MediaNoVideo -> JobError(source.name, "media_no_video")
    is MediaNoAudio -> JobError(source.name, "media_no_audio")
    is FramesTooMany -> JobError(source.name, "frames_too_many")
    is FramesNoLength -> JobError(source.name, "frames_length")
    is FramesBadRange -> JobError(source.name, "media_trim")
    is MediaUnsupported -> JobError(source.name, "media_unsupported", e.message.orEmpty())
    is MediaUnreadable -> JobError(source.name, "media_unreadable", e.message.orEmpty())
    else -> JobError(source.name, "failed", e.message ?: e.javaClass.simpleName)
}

/**
 * Export frames: pictures from each video into a new folder "name (frames)" next to it, with
 * the platform's MediaMetadataRetriever. Times are in microseconds; an [endUs] of 0 is the end.
 */
class FramesTask(
    private val registry: Registry,
    sources: List<File>,
    private val pick: FramePick,
    private val everyUs: Long,
    private val count: Int,
    private val startUs: Long,
    private val endUs: Long,
    private val format: FrameFormat,
) : JobTask {

    override val kind = KIND
    override val inputs = sources
    override val options = mapOf("pick" to pick.id, "to" to format.id)

    override fun run(ctx: JobContext): JobResult {
        val outputs = mutableListOf<File>()
        val errors = mutableListOf<JobError>()
        inputs.forEachIndexed { index, source ->
            ctx.checkCancelled()
            ctx.report(Progress(index, inputs.size, source.name, index.toFloat() / inputs.size))
            if (registry.formatOf(source)?.kind != "video") {
                errors += JobError(source.name, "not_video")
                return@forEachIndexed
            }
            var folder: File? = null
            try {
                val dir = source.parentFile ?: throw MediaUnreadable("no folder")
                folder = File(dir, FileOps.freeName(dir, "${baseName(source)} (frames)")).also {
                    if (!it.mkdir()) throw MediaUnreadable("cannot make the folder ${it.name}")
                }
                export(source, folder) { part ->
                    ctx.checkCancelled()
                    ctx.report(Progress(index, inputs.size, source.name, (index + part) / inputs.size))
                }
                outputs += folder
            } catch (e: CancelledException) {
                folder?.let(FileOps::deleteTree)
                outputs.forEach { FileOps.deleteTree(it) } // the folders of a cancelled job are not kept
                throw e
            } catch (e: OutOfMemoryError) {
                folder?.let(FileOps::deleteTree)
                errors += JobError(source.name, "too_large")
            } catch (e: Exception) {
                folder?.let(FileOps::deleteTree)
                errors += frameError(source, e)
            }
        }
        if (inputs.isNotEmpty()) ctx.report(Progress(inputs.size - 1, inputs.size, inputs.last().name, 1f))
        return JobResult(outputs, errors)
    }

    private fun export(source: File, folder: File, progress: (Float) -> Unit) {
        val retriever = MediaMetadataRetriever()
        try {
            try {
                retriever.setDataSource(source.absolutePath)
            } catch (e: Exception) {
                throw MediaUnreadable("cannot open video: ${e.message ?: e.javaClass.simpleName}")
            }
            if (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes") throw MediaNoVideo()
            val durationUs = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000
            val times = FramePlan.times(pick, everyUs, count, startUs, endUs, durationUs, frameRate(source, retriever, durationUs))
            val stem = baseName(source)
            var written = 0
            times.forEachIndexed { i, time ->
                progress(i.toFloat() / times.size)
                // Null past the last picture; the others still count.
                val picture = retriever.getFrameAtTime(time, MediaMetadataRetriever.OPTION_CLOSEST) ?: return@forEachIndexed
                try {
                    written++
                    val file = File(folder, FramePlan.frameName(stem, written, times.size, format))
                    file.outputStream().buffered().use { out ->
                        val kind = if (format == FrameFormat.PNG) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                        if (!picture.compress(kind, if (format == FrameFormat.PNG) 100 else 90, out)) {
                            throw MediaUnreadable("cannot write ${file.name}")
                        }
                    }
                } finally {
                    picture.recycle()
                }
            }
            if (written == 0) throw MediaUnreadable("no pictures could be read")
        } finally {
            try { retriever.release() } catch (_: Exception) { }
        }
    }

    /** Pictures per second, or 0 if the video does not say. */
    private fun frameRate(source: File, retriever: MediaMetadataRetriever, durationUs: Long): Double {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(source.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") != true || !f.containsKey(MediaFormat.KEY_FRAME_RATE)) continue
                val rate = runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
                    .recoverCatching { f.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrDefault(0.0)
                if (rate > 0) return rate
            }
        } catch (_: Exception) {
        } finally {
            try { extractor.release() } catch (_: Exception) { }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && durationUs > 0) {
            val frames = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toLongOrNull() ?: 0
            if (frames > 0) return frames * 1_000_000.0 / durationUs
        }
        return 0.0
    }

    companion object { const val KIND = "frames" }
}

/**
 * Slideshow: one video of the pictures in their order, next to the first one, as H.264 in MP4
 * or VP9 (VP8 where there is no VP9 encoder) in WebM, with the sound of [audio] cut to its length.
 */
class SlideshowTask(
    private val registry: Registry,
    private val pictures: List<File>,
    private val audio: File?,
    private val seconds: Double,
    private val width: Int,
    private val height: Int,
    private val cover: Boolean,
    private val webm: Boolean,
) : JobTask {

    override val kind = KIND
    override val inputs = pictures + listOfNotNull(audio)
    override val options = mapOf("to" to if (webm) "webm" else "mp4", "size" to "${width}x$height", "seconds" to seconds.toString())

    private class Slide(val file: File, val formatId: String)

    override fun run(ctx: JobContext): JobResult {
        val errors = mutableListOf<JobError>()
        val slides = mutableListOf<Slide>()
        for (file in pictures) {
            val format = registry.formatOf(file)
            if (format?.kind != "image") {
                errors += JobError(file.name, "not_an_image")
                continue
            }
            // A picture that cannot be read is found first, so the length is right.
            try {
                ImageCodec.size(file, format.id)
                slides += Slide(file, format.id)
            } catch (e: Exception) {
                errors += JobError(file.name, "unreadable")
            }
        }
        val first = slides.firstOrNull()?.file ?: return JobResult(emptyList(), errors)
        if (!MediaOps.CAN_MAKE_VIDEO) return JobResult(emptyList(), errors + JobError(first.name, "video_needs_android"))
        val ext = if (webm) "webm" else "mp4"
        val name = "${baseName(first)} (slideshow).$ext"
        val each = FramePlan.framesPerSlide(seconds)
        val totalUs = slides.size.toLong() * each * 1_000_000L / FramePlan.SLIDESHOW_FPS
        val report = { part: Float ->
            ctx.checkCancelled()
            ctx.report(Progress(0, 1, name, part))
        }
        report(0f)
        val video = File(ctx.workspace, "slideshow-${System.nanoTime()}.$ext")
        val sound = File(ctx.workspace, "sound-${System.nanoTime()}.$ext")
        val both = File(ctx.workspace, "both-${System.nanoTime()}.$ext")
        try {
            // The sound first: a song that cannot be used stops the job before the long part.
            if (audio != null) {
                try {
                    if (webm) {
                        MediaOps.transcodeAudio(
                            audio, sound, AudioTarget.AAC.id, Level.HIGH, endUs = totalUs, bitrate = 128_000,
                            mime = MediaFormat.MIMETYPE_AUDIO_OPUS, container = MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM, rate = 48_000,
                        ) { ctx.checkCancelled() }
                    } else {
                        MediaOps.transcodeAudio(audio, sound, AudioTarget.AAC.id, Level.HIGH, endUs = totalUs, bitrate = 160_000) { ctx.checkCancelled() }
                    }
                } catch (e: CancelledException) {
                    throw e
                } catch (e: Exception) {
                    errors += frameError(audio, e)
                    return JobResult(emptyList(), errors)
                }
            }
            val encoder = SlideEncoder(width, height, webm, video) { ctx.checkCancelled() }
            var shown = 0
            try {
                var frame = 0L
                val total = slides.size * each
                for (slide in slides) {
                    val picture = try {
                        compose(slide)
                    } catch (e: OutOfMemoryError) {
                        errors += JobError(slide.file.name, "too_large")
                        continue
                    } catch (e: Exception) {
                        errors += JobError(slide.file.name, "unreadable")
                        continue
                    }
                    try {
                        encoder.show(picture)
                    } finally {
                        picture.recycle()
                    }
                    repeat(each) {
                        encoder.frame(frame * 1_000_000L / FramePlan.SLIDESHOW_FPS)
                        frame++
                        if (frame % FramePlan.SLIDESHOW_FPS == 0L) report(frame.toFloat() / total * if (audio != null) 0.95f else 1f)
                    }
                    shown++
                }
                if (shown > 0) encoder.finish()
            } finally {
                encoder.release()
            }
            if (shown == 0) return JobResult(emptyList(), errors)
            val result = if (audio != null) {
                MediaOps.mergeVideoAudio(
                    video, sound, both, 0, encoder.format ?: throw MediaUnreadable("no video format"), { ctx.checkCancelled() },
                    if (webm) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
                )
                both
            } else video
            report(1f)
            val dir = first.parentFile ?: throw MediaUnreadable("no folder")
            return JobResult(listOf(Outputs.place(result, dir, name)), errors)
        } catch (e: CancelledException) {
            throw e
        } catch (e: OutOfMemoryError) {
            errors += JobError(name, "too_large")
        } catch (e: Exception) {
            errors += frameError(File(name), e)
        } finally {
            video.delete()
            sound.delete()
            both.delete()
        }
        return JobResult(emptyList(), errors)
    }

    /** The picture fitted into the video's size, on black. */
    private fun compose(slide: Slide): Bitmap {
        // Large enough to fill the video, and no more is held in memory.
        val image = ImageCodec.decode(slide.file, slide.formatId, 2 * max(width, height))
        try {
            val canvas = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            Canvas(canvas).apply {
                drawColor(Color.BLACK)
                val box = FramePlan.box(image.width, image.height, width, height, cover)
                drawBitmap(image, null, Rect(box.left, box.top, box.left + box.width, box.top + box.height), Paint(Paint.FILTER_BITMAP_FLAG))
            }
            return canvas
        } finally {
            image.recycle()
        }
    }

    companion object { const val KIND = "slideshow" }
}
