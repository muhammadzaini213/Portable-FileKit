package id.filekit.app.core.compress

import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Output size estimate per level from a quick sample (spec/COMPRESSION.md): a centre
 * region at full resolution is encoded, and its bytes per pixel scaled to the whole image.
 * For a batch, up to [MAX_SAMPLES] files are sampled and their ratio applied to the total.
 */
object Estimate {

    private const val SAMPLE_SIDE = 512
    private const val MAX_SAMPLES = 3

    /** Estimated total output bytes for [settingsFor] over [files] of the given formats, or null. */
    fun total(files: List<Pair<File, String>>, settingsFor: (formatId: String) -> ImageSettings): Long? {
        if (files.isEmpty()) return null
        val picks = if (files.size <= MAX_SAMPLES) files
        else listOf(files.first(), files[files.size / 2], files.last())
        val ratios = picks.mapNotNull { (file, formatId) ->
            val est = one(file, formatId, settingsFor(formatId)) ?: return@mapNotNull null
            est.toDouble() / max(1L, file.length())
        }
        if (ratios.isEmpty()) return null
        val ratio = ratios.average()
        return files.sumOf { (file, _) -> (file.length() * min(ratio, 1.0)).roundToLong() }
    }

    private fun one(file: File, formatId: String, s: ImageSettings): Long? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        val f = if (s.longestSide > 0) min(1.0, s.longestSide.toDouble() / max(w, h)) else 1.0
        // Region of the source that becomes about SAMPLE_SIDE pixels after scaling.
        val side = min(min(w, h), (SAMPLE_SIDE / f).roundToInt())
        val rect = Rect((w - side) / 2, (h - side) / 2, (w - side) / 2 + side, (h - side) / 2 + side)
        @Suppress("DEPRECATION")
        val decoder = BitmapRegionDecoder.newInstance(file.path, false) ?: return null
        val region = try { decoder.decodeRegion(rect, null) } finally { decoder.recycle() } ?: return null
        val sample = ImageCompression.scale(region, (side * f).roundToInt().coerceAtLeast(1))
        val bytes = ImageCompression.encode(sample, formatId, s.copy(longestSide = 0)).size
        val samplePixels = sample.width.toLong() * sample.height
        if (sample !== region) sample.recycle()
        region.recycle()
        val outPixels = (w * f).roundToLong() * (h * f).roundToLong()
        (bytes.toDouble() / samplePixels * outPixels).roundToLong()
    }.getOrNull()
}
