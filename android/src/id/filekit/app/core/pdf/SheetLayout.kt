package id.filekit.app.core.pdf

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Paper in whole points, short side first. */
enum class Paper(val short: Int, val long: Int) {
    A4(595, 842), F4(609, 935), LETTER(612, 792), LEGAL(612, 1008), A3(842, 1191), A5(420, 595),
    /** As large as the image, one on each page. */
    FIT(0, 0),
}

enum class PageOrientation {
    /** The one that shows the images largest: for each page if it has one image, or else for all. */
    AUTO,
    PORTRAIT, LANDSCAPE,
}

/** [dpi] is the limit on the paper, and [jpeg] the quality of images over it. */
enum class SheetQuality(val dpi: Int, val jpeg: Int) {
    /** The image as it is in its file. */
    ORIGINAL(0, 0),
    HIGH(300, 92), MEDIUM(200, 82), LOW(120, 70),
}

/** [columns] 0 picks the grid that shows the images largest. [margin] and [gap] are millimetres. */
data class Sheet(
    val paper: Paper = Paper.A4,
    val perSheet: Int = 1,
    val columns: Int = 0,
    val orientation: PageOrientation = PageOrientation.AUTO,
    /** Fills the cells and hides what does not fit, instead of showing the whole image. */
    val fill: Boolean = false,
    val margin: Double = 0.0,
    val gap: Double = 0.0,
    val quality: SheetQuality = SheetQuality.ORIGINAL,
)

data class Size(val width: Double, val height: Double) {
    /** After [turns] quarter turns. */
    fun turned(turns: Int) = if (turns % 2 == 1) Size(height, width) else this
}

/** The place of an image, in points; the y axis points down. */
class SheetCell(val image: Int, val x: Double, val y: Double, val width: Double, val height: Double) {
    /** The size of an image in this cell; with [fill] it is larger than the cell. */
    fun shown(image: Size, fill: Boolean): Size {
        val a = width / image.width
        val b = height / image.height
        val scale = if (fill) max(a, b) else min(a, b)
        return Size(image.width * scale, image.height * scale)
    }
}

class SheetPage(val width: Int, val height: Int, val columns: Int, val rows: Int, val cells: List<SheetCell>)

/**
 * Where images go on the pages of a PDF, for the preview as well as for the PDF.
 * The same rules as sheet.rs in the desktop app.
 */
object SheetLayout {

    class MarginsTooLarge : RuntimeException("no room for the images")

    const val MAX_PER_SHEET = 30
    const val MAX_COLUMNS = 10
    const val MAX_MARGIN = 50
    const val MAX_GAP = 40

    private const val POINTS_PER_MM = 72 / 25.4
    /** What PDF readers can show. */
    private const val MIN_SIDE = 72.0
    private const val MAX_SIDE = 14_400.0
    /** The long side of A4: a page as large as its image is not larger, if the image may shrink. */
    private const val LONG_SIDE = 842.0

    /** [images] in pixels, upright and turned. */
    fun plan(images: List<Size>, options: Sheet): List<SheetPage> {
        if (images.isEmpty()) return emptyList()
        val sheet = options.copy(
            perSheet = if (options.paper == Paper.FIT) 1 else options.perSheet.coerceIn(1, MAX_PER_SHEET),
            margin = options.margin.coerceIn(0.0, MAX_MARGIN.toDouble()) * POINTS_PER_MM,
            gap = options.gap.coerceIn(0.0, MAX_GAP.toDouble()) * POINTS_PER_MM,
        )
        val sizes = images.map { Size(max(it.width, 1.0), max(it.height, 1.0)) }
        val common = if (sheet.perSheet == 1) null else bestGrid(sizes, sheet)
        return sizes.chunked(sheet.perSheet).mapIndexed { page, group ->
            (common ?: bestGrid(group, sheet)).page(page * sheet.perSheet, group.size)
        }
    }

    private class Grid(val width: Double, val height: Double, val columns: Int, val sheet: Sheet) {
        val rows = (sheet.perSheet + columns - 1) / columns
        val cellWidth = (width - 2 * sheet.margin - (columns - 1) * sheet.gap) / columns
        val cellHeight = (height - 2 * sheet.margin - (rows - 1) * sheet.gap) / rows
        val usable get() = cellWidth >= 1 && cellHeight >= 1

        /** How much of the paper an image of this ratio covers. */
        fun area(ratio: Double) = min(cellWidth, cellHeight * ratio).let { it * it / ratio }

        fun page(first: Int, count: Int) = SheetPage(width.toInt(), height.toInt(), columns, rows, List(count) { i ->
            val x = sheet.margin + i % columns * (cellWidth + sheet.gap)
            val y = sheet.margin + i / columns * (cellHeight + sheet.gap)
            SheetCell(first + i, x, y, cellWidth, cellHeight)
        })
    }

    private fun bestGrid(sizes: List<Size>, sheet: Sheet): Grid {
        val ratios = sizes.map { it.width / it.height }
        val grid = if (sheet.paper == Paper.FIT) fitted(sizes[0], sheet) else {
            val short = sheet.paper.short.toDouble()
            val long = sheet.paper.long.toDouble()
            val portrait = columns(short, long, ratios, sheet)
            val landscape = columns(long, short, ratios, sheet)
            fun score(grid: Grid) = if (grid.usable) ratios.sumOf(grid::area) else -1.0
            when (sheet.orientation) {
                PageOrientation.PORTRAIT -> portrait
                PageOrientation.LANDSCAPE -> landscape
                PageOrientation.AUTO -> if (score(landscape) > score(portrait) * 1.001) landscape else portrait
            }
        }
        return if (grid.usable) grid else throw MarginsTooLarge()
    }

    /**
     * The grid that shows an image of the middle ratio largest; of equal ones the first with the
     * fewest empty cells.
     */
    private fun columns(width: Double, height: Double, ratios: List<Double>, sheet: Sheet): Grid {
        if (sheet.columns > 0) return Grid(width, height, min(sheet.columns, sheet.perSheet), sheet)
        val middle = ratios.sorted()[ratios.size / 2]
        var best = Grid(width, height, 1, sheet)
        var bestScore = -Double.MAX_VALUE
        for (count in 1..sheet.perSheet) {
            val grid = Grid(width, height, count, sheet)
            if (!grid.usable) continue
            val score = grid.area(middle) - (grid.columns * grid.rows - sheet.perSheet) * 0.01
            if (score > bestScore + 1e-6) {
                best = grid
                bestScore = score
            }
        }
        return best
    }

    /** 96 pixels are an inch. */
    private fun fitted(image: Size, sheet: Sheet): Grid {
        val scale = if (sheet.quality == SheetQuality.ORIGINAL) 0.75 else min(LONG_SIDE / max(image.width, image.height), 0.75)
        fun side(pixels: Double) = min((max(pixels * scale, MIN_SIDE) + 2 * sheet.margin).roundToInt().toDouble(), MAX_SIDE)
        return Grid(side(image.width), side(image.height), 1, sheet)
    }
}
