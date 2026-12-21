//! Where images go on the pages of a PDF. The same rules as SheetLayout.kt in the Android app;
//! the preview asks this module too, so it always shows what the PDF will look like.

use crate::outputs::Stop;
use serde::{Deserialize, Serialize};

const POINTS_PER_MM: f64 = 72.0 / 25.4;
/// What PDF readers can show.
const MIN_SIDE: f64 = 72.0;
const MAX_SIDE: f64 = 14_400.0;
/// The long side of A4: a page as large as its image is not larger, if the image may shrink.
const LONG_SIDE: f64 = 842.0;

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Paper {
    A4,
    F4,
    Letter,
    Legal,
    A3,
    A5,
    /// As large as the image, one on each page.
    Fit,
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Orientation {
    /// The one that shows the images largest: for each page if it has one image, or else for all.
    Auto,
    Portrait,
    Landscape,
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Quality {
    /// The image as it is in its file.
    Original,
    High,
    Medium,
    Low,
}

impl Quality {
    /// Dots per inch on the paper, and the JPEG quality.
    pub fn limits(self) -> Option<(f64, u8)> {
        match self {
            Self::Original => None,
            Self::High => Some((300.0, 92)),
            Self::Medium => Some((200.0, 82)),
            Self::Low => Some((120.0, 70)),
        }
    }
}

#[derive(Clone, Copy, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Sheet {
    pub paper: Paper,
    pub per_sheet: usize,
    /// 0 picks the grid that shows the images largest.
    pub columns: usize,
    pub orientation: Orientation,
    /// Fills the cells and hides what does not fit, instead of showing the whole image.
    pub fill: bool,
    /// Both in millimetres.
    pub margin: f64,
    pub gap: f64,
    pub quality: Quality,
}

/// Sizes in points; the y axis points down.
#[derive(Debug, PartialEq, Serialize)]
pub struct Page {
    pub width: i64,
    pub height: i64,
    pub columns: usize,
    pub rows: usize,
    pub cells: Vec<Cell>,
}

#[derive(Clone, Copy, Debug, PartialEq, Serialize)]
pub struct Cell {
    /// The index of its image.
    pub image: usize,
    pub x: f64,
    pub y: f64,
    pub width: f64,
    pub height: f64,
}

impl Cell {
    /// The size of an image of `w` × `h` in this cell; with `fill` it is larger than the cell.
    pub fn shown(&self, w: f64, h: f64, fill: bool) -> (f64, f64) {
        let (a, b) = (self.width / w, self.height / h);
        let scale = if fill { a.max(b) } else { a.min(b) };
        (w * scale, h * scale)
    }
}

/// `sizes` are the images in pixels, upright and turned.
pub fn plan(sizes: &[(f64, f64)], sheet: &Sheet) -> Result<Vec<Page>, Stop> {
    let per_sheet = if sheet.paper == Paper::Fit { 1 } else { sheet.per_sheet.clamp(1, 30) };
    let sheet = Sheet {
        per_sheet,
        margin: sheet.margin.clamp(0.0, 50.0) * POINTS_PER_MM,
        gap: sheet.gap.clamp(0.0, 40.0) * POINTS_PER_MM,
        ..*sheet
    };
    let sizes: Vec<_> = sizes.iter().map(|(w, h)| (w.max(1.0), h.max(1.0))).collect();
    if sizes.is_empty() {
        return Ok(Vec::new());
    }
    let common = if per_sheet == 1 { None } else { Some(best_grid(&sizes, &sheet)?) };
    sizes
        .chunks(per_sheet)
        .enumerate()
        .map(|(page, images)| {
            let grid = common.map_or_else(|| best_grid(images, &sheet), Ok)?;
            Ok(grid.page(page * per_sheet, images.len(), &sheet))
        })
        .collect()
}

#[derive(Clone, Copy)]
struct Grid {
    width: f64,
    height: f64,
    columns: usize,
    rows: usize,
    cell: (f64, f64),
}

impl Grid {
    fn new((width, height): (f64, f64), columns: usize, sheet: &Sheet) -> Self {
        let rows = sheet.per_sheet.div_ceil(columns);
        let share = |side: f64, count: usize| {
            (side - 2.0 * sheet.margin - (count - 1) as f64 * sheet.gap) / count as f64
        };
        Self { width, height, columns, rows, cell: (share(width, columns), share(height, rows)) }
    }

    fn page(&self, first: usize, count: usize, sheet: &Sheet) -> Page {
        let cells = (0..count).map(|i| {
            let (column, row) = (i % self.columns, i / self.columns);
            Cell {
                image: first + i,
                x: sheet.margin + column as f64 * (self.cell.0 + sheet.gap),
                y: sheet.margin + row as f64 * (self.cell.1 + sheet.gap),
                width: self.cell.0,
                height: self.cell.1,
            }
        });
        Page {
            width: self.width as i64,
            height: self.height as i64,
            columns: self.columns,
            rows: self.rows,
            cells: cells.collect(),
        }
    }

    fn usable(&self) -> bool {
        self.cell.0 >= 1.0 && self.cell.1 >= 1.0
    }

    /// How much of the paper an image of this ratio covers.
    fn area(&self, ratio: f64) -> f64 {
        let width = self.cell.0.min(self.cell.1 * ratio);
        width * width / ratio
    }
}

fn best_grid(sizes: &[(f64, f64)], sheet: &Sheet) -> Result<Grid, Stop> {
    let ratios: Vec<f64> = sizes.iter().map(|(w, h)| w / h).collect();
    let grid = match paper(sheet.paper) {
        None => Grid::new(fitted(sizes[0], sheet), 1, sheet),
        Some((short, long)) => {
            let portrait = columns((short, long), &ratios, sheet);
            let landscape = columns((long, short), &ratios, sheet);
            let score = |grid: &Grid| match grid.usable() {
                true => ratios.iter().map(|r| grid.area(*r)).sum(),
                false => -1.0,
            };
            match sheet.orientation {
                Orientation::Portrait => portrait,
                Orientation::Landscape => landscape,
                Orientation::Auto if score(&landscape) > score(&portrait) * 1.001 => landscape,
                Orientation::Auto => portrait,
            }
        }
    };
    if grid.usable() {
        Ok(grid)
    } else {
        Err(Stop::code("margins_too_large"))
    }
}

/// The grid that shows an image of the middle ratio largest; of equal ones the first with the
/// fewest empty cells.
fn columns(page: (f64, f64), ratios: &[f64], sheet: &Sheet) -> Grid {
    if sheet.columns > 0 {
        return Grid::new(page, sheet.columns.min(sheet.per_sheet), sheet);
    }
    let mut sorted = ratios.to_vec();
    sorted.sort_by(f64::total_cmp);
    let middle = sorted[sorted.len() / 2];
    let mut best = Grid::new(page, 1, sheet);
    let mut best_score = f64::MIN;
    for count in 1..=sheet.per_sheet {
        let grid = Grid::new(page, count, sheet);
        if !grid.usable() {
            continue;
        }
        let empty = grid.columns * grid.rows - sheet.per_sheet;
        let score = grid.area(middle) - empty as f64 * 0.01;
        if score > best_score + 1e-6 {
            (best, best_score) = (grid, score);
        }
    }
    best
}

/// Whole points, short side first.
fn paper(paper: Paper) -> Option<(f64, f64)> {
    Some(match paper {
        Paper::A4 => (595.0, 842.0),
        Paper::F4 => (609.0, 935.0),
        Paper::Letter => (612.0, 792.0),
        Paper::Legal => (612.0, 1008.0),
        Paper::A3 => (842.0, 1191.0),
        Paper::A5 => (420.0, 595.0),
        Paper::Fit => return None,
    })
}

/// 96 pixels are an inch.
fn fitted((w, h): (f64, f64), sheet: &Sheet) -> (f64, f64) {
    let scale = match sheet.quality {
        Quality::Original => 0.75,
        _ => (LONG_SIDE / w.max(h)).min(0.75),
    };
    let side = |pixels: f64| ((pixels * scale).max(MIN_SIDE) + 2.0 * sheet.margin).round().min(MAX_SIDE);
    (side(w), side(h))
}

#[cfg(test)]
pub mod tests {
    use super::*;

    pub const PLAIN: Sheet = Sheet {
        paper: Paper::A4,
        per_sheet: 1,
        columns: 0,
        orientation: Orientation::Auto,
        fill: false,
        margin: 0.0,
        gap: 0.0,
        quality: Quality::Original,
    };
    const WIDE: (f64, f64) = (300.0, 200.0);
    const TALL: (f64, f64) = (200.0, 300.0);

    /// (width, height, columns, rows, images) of every page.
    fn pages(sizes: &[(f64, f64)], sheet: Sheet) -> Vec<(i64, i64, usize, usize, usize)> {
        let pages = plan(sizes, &sheet).unwrap();
        pages.iter().map(|p| (p.width, p.height, p.columns, p.rows, p.cells.len())).collect()
    }

    #[test]
    fn turns_each_page_with_one_image() {
        assert_eq!(pages(&[WIDE, TALL], PLAIN), [(842, 595, 1, 1, 1), (595, 842, 1, 1, 1)]);
        let portrait = Sheet { orientation: Orientation::Portrait, ..PLAIN };
        assert_eq!(pages(&[WIDE], portrait), [(595, 842, 1, 1, 1)]);
    }

    // SheetLayout.kt is checked with the same numbers.
    #[test]
    fn picks_the_grid_that_shows_the_images_largest() {
        let sheet = |per_sheet| Sheet { per_sheet, margin: 10.0, gap: 5.0, ..PLAIN };
        assert_eq!(pages(&[WIDE; 5], sheet(4)), [(842, 595, 2, 2, 4), (842, 595, 2, 2, 1)]);
        assert_eq!(pages(&[TALL; 2], sheet(2)), [(842, 595, 2, 1, 2)]);
        assert_eq!(pages(&[WIDE; 2], sheet(2)), [(595, 842, 1, 2, 2)]);
        assert_eq!(pages(&[TALL; 9], sheet(9)), [(595, 842, 3, 3, 9)]);
        assert_eq!(pages(&[WIDE; 6], sheet(6)), [(595, 842, 2, 3, 6)]);
        assert_eq!(pages(&[WIDE; 5], Sheet { columns: 1, ..sheet(5) })[0].2, 1);
        assert_eq!(pages(&[WIDE; 3], Sheet { columns: 10, ..sheet(3) })[0].2, 3);
    }

    #[test]
    fn keeps_margins_and_gaps() {
        let millimetres = |mm: f64| mm * POINTS_PER_MM;
        let orientation = Orientation::Portrait;
        let sheet = Sheet { per_sheet: 4, columns: 2, margin: 10.0, gap: 5.0, orientation, ..PLAIN };
        let page = plan(&[WIDE; 4], &sheet).unwrap().remove(0);
        let (first, last) = (page.cells[0], page.cells[3]);
        assert_eq!((first.x, first.y, last.image), (millimetres(10.0), millimetres(10.0), 3));
        assert!((last.x - first.x - first.width - millimetres(5.0)).abs() < 1e-9);
        assert!((last.x + last.width + millimetres(10.0) - 595.0).abs() < 1e-9);
        assert!((last.y + last.height + millimetres(10.0) - 842.0).abs() < 1e-9);
    }

    #[test]
    fn a_page_can_be_as_large_as_its_image() {
        let fit = Sheet { paper: Paper::Fit, per_sheet: 9, ..PLAIN };
        let of = |size, sheet| (pages(&[size], sheet)[0].0, pages(&[size], sheet)[0].1);
        assert_eq!(of((1000.0, 400.0), fit), (750, 300));
        assert_eq!(of((10.0, 100_000.0), fit), (72, 14_400));
        assert_eq!(of((1000.0, 400.0), Sheet { margin: 25.4, ..fit }), (894, 444));
        assert_eq!(of((8000.0, 4000.0), Sheet { quality: Quality::Low, ..fit }), (842, 421));
    }

    #[test]
    fn refuses_margins_that_leave_no_room() {
        let sheet = Sheet { paper: Paper::A5, per_sheet: 30, margin: 50.0, gap: 40.0, ..PLAIN };
        assert!(matches!(plan(&[WIDE], &sheet), Err(Stop::Problem("margins_too_large", _))));
        assert!(plan(&[], &PLAIN).unwrap().is_empty());
    }

    #[test]
    fn images_fit_or_fill_their_cell() {
        let cell = Cell { image: 0, x: 0.0, y: 0.0, width: 100.0, height: 100.0 };
        assert_eq!(cell.shown(400.0, 200.0, false), (100.0, 50.0));
        assert_eq!(cell.shown(400.0, 200.0, true), (200.0, 100.0));
    }
}
