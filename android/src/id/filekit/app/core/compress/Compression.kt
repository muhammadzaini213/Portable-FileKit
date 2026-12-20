package id.filekit.app.core.compress

import android.graphics.Bitmap
import id.filekit.app.core.convert.image.ImageCodec
import id.filekit.app.core.convert.image.PngWriter
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Compression modes of spec/COMPRESSION.md. Levels are named after quality: High looks best. */
enum class Level { HIGH, MEDIUM, LOW }

/**
 * Knobs for one image. [longestSide] 0 keeps the size (never enlarges).
 * For PNG, [colors] 0 means lossless truecolour, otherwise a palette of that many colours.
 */
data class ImageSettings(val quality: Int, val longestSide: Int = 0, val colors: Int = 0)

/** What the user chose in the compress sheet. */
data class CompressOptions(
    val level: Level? = Level.MEDIUM,
    val targetBytes: Long = 0,
    val custom: ImageSettings? = null,
    val stripMetadata: Boolean = true,
    val keepOriginal: Boolean = true,
    /** PDF Low preset only: turn images to greyscale. */
    val greyscale: Boolean = false,
) {
    fun toMap(): Map<String, String> = buildMap {
        when {
            targetBytes > 0 -> put("target_bytes", targetBytes.toString())
            custom != null -> {
                put("quality", custom.quality.toString())
                if (custom.longestSide > 0) put("longest_side", custom.longestSide.toString())
                if (custom.colors > 0) put("colors", custom.colors.toString())
            }
            else -> put("level", (level ?: Level.MEDIUM).name.lowercase())
        }
        put("strip_metadata", stripMetadata.toString())
        put("keep_original", keepOriginal.toString())
        if (greyscale) put("greyscale", "true")
    }
}

/** Image presets and encoders for compression (JPEG, WebP, PNG). */
object ImageCompression {

    val SUPPORTED = setOf("jpg", "webp", "png")

    fun preset(level: Level, formatId: String): ImageSettings = if (formatId == "png") when (level) {
        Level.HIGH -> ImageSettings(100, 0, 0)
        Level.MEDIUM -> ImageSettings(100, 0, 256)
        Level.LOW -> ImageSettings(100, 1600, 256)
    } else when (level) {
        Level.HIGH -> ImageSettings(90)
        Level.MEDIUM -> ImageSettings(75)
        Level.LOW -> ImageSettings(55, 1600)
    }

    /** Encodes [bitmap] (not recycled) with [settings] into memory. */
    fun encode(bitmap: Bitmap, formatId: String, settings: ImageSettings): ByteArray {
        val scaled = scale(bitmap, settings.longestSide)
        val out = ByteArrayOutputStream(max(1024, scaled.width * scaled.height / 4))
        when (formatId) {
            "png" -> if (settings.colors in 2..256) PngWriter.writeIndexed(scaled, settings.colors, out)
            else PngWriter.writeTruecolor(scaled, out)
            else -> ImageCodec.encode(scaled, formatId, settings.quality, out)
        }
        if (scaled !== bitmap) scaled.recycle()
        return out.toByteArray()
    }

    /**
     * Highest quality that fits [target] bytes (spec: binary search in Low…High, at most
     * 6 tries; then Low's resolution step). Returns the bytes and whether they fit.
     */
    fun fitTarget(bitmap: Bitmap, formatId: String, target: Long): Pair<ByteArray, Boolean> {
        if (formatId == "png") {
            var smallest: ByteArray? = null
            for (level in Level.values()) {
                val bytes = encode(bitmap, formatId, preset(level, formatId))
                if (bytes.size <= target) return bytes to true
                if (smallest == null || bytes.size < smallest.size) smallest = bytes
            }
            return smallest!! to false
        }
        val high = preset(Level.HIGH, formatId).quality
        val low = preset(Level.LOW, formatId)
        var smallest: ByteArray? = null
        for (side in listOf(0, low.longestSide)) {
            if (side > 0 && max(bitmap.width, bitmap.height) <= side) break
            var tries = 0
            fun at(q: Int): ByteArray {
                tries++
                return encode(bitmap, formatId, ImageSettings(q, side)).also {
                    if (smallest == null || it.size < smallest!!.size) smallest = it
                }
            }
            val best = at(high)
            if (best.size <= target) return best to true
            var fit = at(low.quality).takeIf { it.size <= target } ?: continue
            var lo = low.quality
            var hi = high
            while (tries < 6 && hi - lo > 1) {
                val mid = (lo + hi) / 2
                val bytes = at(mid)
                if (bytes.size <= target) { fit = bytes; lo = mid } else hi = mid
            }
            return fit to true
        }
        return smallest!! to false
    }

    /** Downscale so the longest side is at most [side]; halves first to avoid aliasing. */
    fun scale(bitmap: Bitmap, side: Int): Bitmap {
        if (side <= 0 || max(bitmap.width, bitmap.height) <= side) return bitmap
        val f = side.toDouble() / max(bitmap.width, bitmap.height)
        val tw = max(1, (bitmap.width * f).roundToInt())
        val th = max(1, (bitmap.height * f).roundToInt())
        var cur = bitmap
        while (cur.width / 2 >= tw && cur.height / 2 >= th) {
            val half = Bitmap.createScaledBitmap(cur, cur.width / 2, cur.height / 2, true)
            if (cur !== bitmap) cur.recycle()
            cur = half
        }
        if (cur.width == tw && cur.height == th) return cur
        val done = Bitmap.createScaledBitmap(cur, tw, th, true)
        if (cur !== bitmap) cur.recycle()
        return done
    }
}
