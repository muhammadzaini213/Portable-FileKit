package id.filekit.app.core.media

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** How Export frames picks its pictures (#41). */
enum class FramePick(val id: String) {
    /** One picture every few seconds. */
    EVERY("every"),
    /** A number of pictures, spread evenly. */
    COUNT("count"),
    /** Every picture of a part of the video. */
    RANGE("range"),
}

enum class FrameFormat(val id: String) {
    PNG("png"),
    JPG("jpg"),
}

/** More than [FramePlan.MAX_FRAMES] pictures. */
class FramesTooMany : RuntimeException("too many pictures")

/** The pictures depend on the length of the video, and it is not known. */
class FramesNoLength : RuntimeException("the length of the video is not known")

/** The time range is not inside the video. */
class FramesBadRange : RuntimeException("the range is outside the video")

/** Where a picture goes in a slideshow video: [left] and [top] may be below 0 when it is cut. */
data class Box(val left: Int, val top: Int, val width: Int, val height: Int)

/**
 * The rules of Export frames and Slideshow without Android, so they can be checked on a computer.
 * The same rules as desktop/src-tauri/src/frames.rs.
 */
object FramePlan {
    /** At most this many pictures from one video; more is a mistake, not a wish. */
    const val MAX_FRAMES = 10_000
    /** Pictures per second of a slideshow: enough for players and seeking, and still small. */
    const val SLIDESHOW_FPS = 25

    /**
     * The times of the pictures in microseconds. [durationUs] and [fps] are 0 when not known;
     * an [endUs] of 0 is the end of the video.
     */
    fun times(pick: FramePick, everyUs: Long, count: Int, startUs: Long, endUs: Long, durationUs: Long, fps: Double): List<Long> =
        when (pick) {
            FramePick.EVERY -> {
                require(everyUs > 0) { "no time between pictures" }
                if (durationUs <= 0) throw FramesNoLength()
                // In milliseconds, like the rate that ffmpeg gets on the desktop: 0, every, 2 × every … before the end.
                val ms = max(1L, (everyUs / 1000.0).roundToLong())
                val n = (durationUs / 1000 + ms - 1) / ms
                if (n > MAX_FRAMES) throw FramesTooMany()
                (0 until n).map { it * ms * 1000 }
            }
            FramePick.COUNT -> {
                require(count > 0) { "no pictures" }
                if (count > MAX_FRAMES) throw FramesTooMany()
                if (durationUs <= 0) throw FramesNoLength()
                // The middle of each part, so neither a black first nor a missing last picture.
                val step = durationUs.toDouble() / count
                (0 until count).map { (step * (it + 0.5)).roundToLong() }
            }
            FramePick.RANGE -> {
                if (startUs < 0 || endUs < 0 || endUs in 1..startUs || durationUs in 1..startUs) throw FramesBadRange()
                val last = when {
                    endUs > 0 && durationUs > 0 -> min(endUs, durationUs)
                    endUs > 0 -> endUs
                    durationUs > 0 -> durationUs
                    else -> throw FramesNoLength()
                }
                val rate = if (fps > 0) fps else 30.0
                val n = ceil((last - startUs) * rate / 1_000_000.0 - 1e-6).toLong()
                if (n > MAX_FRAMES) throw FramesTooMany()
                (0 until n).map { startUs + (it * 1_000_000.0 / rate).roundToLong() }
            }
        }

    /** "clip 0001.png" …; at least four digits, so the names sort in order. */
    fun frameName(stem: String, number: Int, expected: Int, format: FrameFormat): String {
        val digits = max(4, max(1, expected).toString().length)
        return "$stem ${number.toString().padStart(digits, '0')}.${format.id}"
    }

    /** A picture of [width] × [height] in a video of [videoWidth] × [videoHeight]: whole, or filling it ([cover]). */
    fun box(width: Int, height: Int, videoWidth: Int, videoHeight: Int, cover: Boolean): Box {
        val across = videoWidth.toDouble() / width
        val down = videoHeight.toDouble() / height
        val scale = if (cover) max(across, down) else min(across, down)
        val w = max(1, (width * scale).roundToInt())
        val h = max(1, (height * scale).roundToInt())
        return Box((videoWidth - w) / 2, (videoHeight - h) / 2, w, h)
    }

    /** How many pictures a slide of [seconds] takes in the video. */
    fun framesPerSlide(seconds: Double): Int = max(1, (seconds * SLIDESHOW_FPS).roundToInt())
}
