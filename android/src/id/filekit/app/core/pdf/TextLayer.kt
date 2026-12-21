package id.filekit.app.core.pdf

import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Helpers to lay a text layer over a page ([PagePick.overlay]). The OCR plugin returns a PDF
 * page with only invisible text, as large as the picture of the page it read; that picture was
 * the page as it shows (its visible box, turned by /Rotate), so the layer is stretched back
 * onto that box and turned the other way.
 */
object TextLayer {

    /** The part of the page that shows: CropBox within MediaBox, as [x0, y0, x1, y1]. */
    fun box(doc: PdfDoc, page: P.Dict): DoubleArray {
        fun read(key: String): DoubleArray? {
            val items = (doc.resolve(page[key]) as? P.Arr)?.items ?: return null
            if (items.size != 4) return null
            val n = items.map { doc.num(it) ?: return null }
            return doubleArrayOf(min(n[0], n[2]), min(n[1], n[3]), max(n[0], n[2]), max(n[1], n[3]))
        }
        val media = read("MediaBox") ?: doubleArrayOf(0.0, 0.0, 612.0, 792.0)
        val crop = read("CropBox") ?: return media
        val box = doubleArrayOf(max(crop[0], media[0]), max(crop[1], media[1]), min(crop[2], media[2]), min(crop[3], media[3]))
        return if (box[2] > box[0] && box[3] > box[1]) box else media
    }

    /** Width and height of [box] as the page shows, turned by [rotation] degrees. */
    fun shown(box: DoubleArray, rotation: Int): Pair<Double, Double> {
        val w = box[2] - box[0]
        val h = box[3] - box[1]
        return if (rotation % 180 == 0) w to h else h to w
    }

    /**
     * The cm matrix [a b c d e f] that maps a layer of [layerWidth] × [layerHeight] (origin at
     * its lower left) onto [box] of a page turned clockwise by [rotation] degrees.
     */
    fun matrix(box: DoubleArray, rotation: Int, layerWidth: Double, layerHeight: Double): DoubleArray {
        val (x0, y0, x1, y1) = box.toList()
        val w = x1 - x0
        val h = y1 - y0
        val (sw, sh) = shown(box, rotation)
        val su = sw / layerWidth
        val sv = sh / layerHeight
        return when ((rotation % 360 + 360) % 360) {
            90 -> doubleArrayOf(0.0, su, -sv, 0.0, x0 + w, y0)
            180 -> doubleArrayOf(-su, 0.0, 0.0, -sv, x0 + w, y0 + h)
            270 -> doubleArrayOf(0.0, -su, sv, 0.0, x0, y0 + h)
            else -> doubleArrayOf(su, 0.0, 0.0, sv, x0, y0)
        }
    }

    /** The page's drawing, decoded and joined when it is in several streams. */
    fun contents(doc: PdfDoc, page: P.Dict): ByteArray {
        val streams = when (val c = doc.resolve(page["Contents"])) {
            is P.Stream -> listOf(c)
            is P.Arr -> c.items.mapNotNull { doc.resolve(it) as? P.Stream }
            else -> emptyList()
        }
        val out = ByteArrayOutputStream()
        for (s in streams) {
            out.write(doc.decodeStream(s))
            out.write('\n'.code)
        }
        return out.toByteArray()
    }

    fun deflate(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out, Deflater(Deflater.BEST_COMPRESSION)).use { it.write(data) }
        return out.toByteArray()
    }

    /** A number as PDF writes it: no exponent, at most four decimals. */
    fun num(v: Double): String {
        val s = String.format(Locale.ROOT, "%.4f", v).trimEnd('0').trimEnd('.')
        return if (s == "-0") "0" else s
    }
}
