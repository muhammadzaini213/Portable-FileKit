//! The document scanner: pictures of pages, each with four corners, become one straightened PDF.
//! The same rules as core/scan/DocScan.kt on Android (spec/SCANNER.md); the tests check the same
//! pictures and numbers.

use crate::{
    formats::Registry,
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    outputs::{self, Stop},
    pdf::{self, Source},
    picture,
    sheet::{Orientation, Paper, Quality, Sheet},
};
use base64::{prelude::BASE64_STANDARD, Engine};
use image::{DynamicImage, RgbImage};
use serde::{Deserialize, Serialize};
use std::{
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
};

/// The longest side of the picture that the page is looked for in.
pub const SMALL: u32 = 256;
pub const MAX_SIDE: f64 = 4000.0;
pub const JPEG_QUALITY: u8 = 90;
/// The longest side of the picture that the dialog shows.
const PREVIEW_SIDE: u32 = 900;

/// A corner as fractions of the picture's width and height.
pub type Pt = [f64; 2];
/// Top left, top right, bottom right, bottom left.
pub type Quad = [Pt; 4];

pub const WHOLE: Quad = [[0.0, 0.0], [1.0, 0.0], [1.0, 1.0], [0.0, 1.0]];

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Colour {
    Colour,
    Grey,
    Bw,
}

impl Colour {
    fn code(self) -> &'static str {
        match self {
            Self::Colour => "colour",
            Self::Grey => "grey",
            Self::Bw => "bw",
        }
    }
}

// --- Finding the page -----------------------------------------------------------------

pub fn small_size(width: u32, height: u32) -> (u32, u32) {
    let longest = width.max(height);
    if longest <= SMALL {
        return (width, height);
    }
    let side = |n: u32| ((u64::from(n) * u64::from(SMALL) / u64::from(longest)) as u32).max(1);
    (side(width), side(height))
}

pub fn grey(r: u8, g: u8, b: u8) -> u8 {
    ((299 * u32::from(r) + 587 * u32::from(g) + 114 * u32::from(b)) / 1000) as u8
}

/// The grey values of the small picture: the colour at the centre of each block.
pub fn shrink(image: &RgbImage) -> (Vec<u8>, u32, u32) {
    let (width, height) = image.dimensions();
    let (w, h) = small_size(width, height);
    let mut out = Vec::with_capacity((w * h) as usize);
    for y in 0..h {
        let sy = ((2 * u64::from(y) + 1) * u64::from(height) / (2 * u64::from(h))).min(u64::from(height) - 1)
            as u32;
        for x in 0..w {
            let sx = ((2 * u64::from(x) + 1) * u64::from(width) / (2 * u64::from(w)))
                .min(u64::from(width) - 1) as u32;
            let [r, g, b] = image.get_pixel(sx, sy).0;
            out.push(grey(r, g, b));
        }
    }
    (out, w, h)
}

/// Otsu's threshold: values above it are one class, the others the second.
pub fn otsu(grey: &[u8]) -> u8 {
    let mut hist = [0u64; 256];
    for &g in grey {
        hist[g as usize] += 1;
    }
    let total = grey.len() as f64;
    let sum: f64 = (0..256).map(|i| i as f64 * hist[i] as f64).sum();
    let (mut sum_back, mut weight_back, mut best, mut threshold) = (0.0, 0.0, 0.0, 0u8);
    for (t, &count) in hist.iter().enumerate() {
        weight_back += count as f64;
        if weight_back == 0.0 {
            continue;
        }
        let weight_fore = total - weight_back;
        if weight_fore == 0.0 {
            break;
        }
        sum_back += t as f64 * count as f64;
        let (mean_back, mean_fore) = (sum_back / weight_back, (sum - sum_back) / weight_fore);
        let between = weight_back * weight_fore * (mean_back - mean_fore) * (mean_back - mean_fore);
        if between > best {
            best = between;
            threshold = t as u8;
        }
    }
    threshold
}

/// The corners of the page in a small picture of grey values, or `WHOLE`.
#[allow(clippy::needless_range_loop)] // the pixels, their groups and the queue go together
pub fn corners_in(grey: &[u8], width: u32, height: u32) -> Quad {
    let (w, n) = (width as usize, (width * height) as usize);
    if n == 0 {
        return WHOLE;
    }
    let threshold = otsu(grey);
    let paper: Vec<bool> = grey.iter().map(|&g| g > threshold).collect();
    // The largest group of paper pixels that touch side by side.
    let mut group = vec![usize::MAX; n];
    let mut queue = vec![0usize; n];
    let (mut best_group, mut best_size, mut groups) = (usize::MAX, 0usize, 0usize);
    for start in 0..n {
        if !paper[start] || group[start] != usize::MAX {
            continue;
        }
        let id = groups;
        groups += 1;
        let (mut head, mut tail) = (0, 1);
        queue[0] = start;
        group[start] = id;
        while head < tail {
            let p = queue[head];
            head += 1;
            let (x, y) = (p % w, p / w);
            let mut visit = |q: usize| {
                if paper[q] && group[q] == usize::MAX {
                    group[q] = id;
                    queue[tail] = q;
                    tail += 1;
                }
            };
            if x > 0 {
                visit(p - 1);
            }
            if x + 1 < w {
                visit(p + 1);
            }
            if y > 0 {
                visit(p - w);
            }
            if y + 1 < height as usize {
                visit(p + w);
            }
        }
        if tail > best_size {
            best_size = tail;
            best_group = id;
        }
    }
    if best_group == usize::MAX || (best_size as f64) < 0.15 * n as f64 || best_size as f64 > 0.98 * n as f64
    {
        return WHOLE;
    }
    let (mut tl, mut tr, mut br, mut bl) = (0, 0, 0, 0);
    let (mut tl_v, mut tr_v, mut br_v, mut bl_v) = (i64::MAX, i64::MIN, i64::MIN, i64::MAX);
    for p in (0..n).filter(|&p| group[p] == best_group) {
        let (x, y) = ((p % w) as i64, (p / w) as i64);
        if x + y < tl_v {
            (tl_v, tl) = (x + y, p);
        }
        if x - y > tr_v {
            (tr_v, tr) = (x - y, p);
        }
        if x + y > br_v {
            (br_v, br) = (x + y, p);
        }
        if x - y < bl_v {
            (bl_v, bl) = (x - y, p);
        }
    }
    let at =
        |p: usize| [((p % w) as f64 + 0.5) / f64::from(width), ((p / w) as f64 + 0.5) / f64::from(height)];
    let quad = [at(tl), at(tr), at(br), at(bl)];
    if !convex(&quad) || area(&quad) < 0.15 {
        return WHOLE;
    }
    quad
}

/// The corners of the page in a picture.
pub fn corners(image: &RgbImage) -> Quad {
    let (grey, w, h) = shrink(image);
    corners_in(&grey, w, h)
}

pub fn area(quad: &Quad) -> f64 {
    let twice: f64 = (0..4)
        .map(|i| {
            let (a, b) = (quad[i], quad[(i + 1) % 4]);
            a[0] * b[1] - b[0] * a[1]
        })
        .sum();
    twice.abs() / 2.0
}

/// Whether the corners, in order, turn the same way at every corner.
pub fn convex(quad: &Quad) -> bool {
    let mut sign = 0;
    for (i, &a) in quad.iter().enumerate() {
        let (b, c) = (quad[(i + 1) % 4], quad[(i + 2) % 4]);
        let cross = (b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0]);
        if cross == 0.0 {
            return false;
        }
        let s = if cross > 0.0 { 1 } else { -1 };
        if sign == 0 {
            sign = s;
        } else if s != sign {
            return false;
        }
    }
    true
}

// --- Straightening --------------------------------------------------------------------

fn pixels(quad: &Quad, width: u32, height: u32) -> Quad {
    quad.map(|[x, y]| [x * f64::from(width), y * f64::from(height)])
}

/// The straightened page's width and height for `quad` (fractions) of a `width` × `height` picture.
pub fn page_size(quad: &Quad, width: u32, height: u32) -> (u32, u32) {
    let p = pixels(quad, width, height);
    let dist = |a: Pt, b: Pt| (a[0] - b[0]).hypot(a[1] - b[1]);
    let (mut w, mut h) = (dist(p[0], p[1]).max(dist(p[3], p[2])), dist(p[0], p[3]).max(dist(p[1], p[2])));
    let longest = w.max(h);
    if longest > MAX_SIDE {
        w = w * MAX_SIDE / longest;
        h = h * MAX_SIDE / longest;
    }
    ((w.round() as u32).max(1), (h.round() as u32).max(1))
}

/// The projective transform from the unit square to `quad` (in pixels): (0, 0) goes to the first
/// corner, (1, 0) to the second, (1, 1) to the third. As [a, b, c, d, e, f, g, h] for
/// x = (a u + b v + c) / (g u + h v + 1) and y = (d u + e v + f) / (g u + h v + 1).
pub fn square_to(quad: &Quad) -> [f64; 8] {
    let [[x0, y0], [x1, y1], [x2, y2], [x3, y3]] = *quad;
    let (dx3, dy3) = (x0 - x1 + x2 - x3, y0 - y1 + y2 - y3);
    if dx3.abs() < 1e-12 && dy3.abs() < 1e-12 {
        return [x1 - x0, x3 - x0, x0, y1 - y0, y3 - y0, y0, 0.0, 0.0];
    }
    let (dx1, dx2, dy1, dy2) = (x1 - x2, x3 - x2, y1 - y2, y3 - y2);
    let det = dx1 * dy2 - dx2 * dy1;
    let g = (dx3 * dy2 - dx2 * dy3) / det;
    let h = (dx1 * dy3 - dx3 * dy1) / det;
    [x1 - x0 + g * x1, x3 - x0 + h * x3, x0, y1 - y0 + g * y1, y3 - y0 + h * y3, y0, g, h]
}

pub fn apply(m: &[f64; 8], u: f64, v: f64) -> Pt {
    let z = m[6] * u + m[7] * v + 1.0;
    [(m[0] * u + m[1] * v + m[2]) / z, (m[3] * u + m[4] * v + m[5]) / z]
}

/// The page inside `quad` as an upright rectangle, with bilinear smoothing.
pub fn straighten(image: &RgbImage, quad: &Quad) -> RgbImage {
    let (width, height) = image.dimensions();
    let (w, h) = page_size(quad, width, height);
    let m = square_to(&pixels(quad, width, height));
    let (max_x, max_y) = (f64::from(width) - 1.0, f64::from(height) - 1.0);
    RgbImage::from_fn(w, h, |i, j| {
        let [x, y] = apply(&m, (f64::from(i) + 0.5) / f64::from(w), (f64::from(j) + 0.5) / f64::from(h));
        // Pixel centres are at .5.
        let (x, y) = ((x - 0.5).clamp(0.0, max_x), (y - 0.5).clamp(0.0, max_y));
        let (x0, y0) = (x.floor(), y.floor());
        let (fx, fy) = (x - x0, y - y0);
        let (x0, y0) = (x0 as u32, y0 as u32);
        let (x1, y1) = ((x0 + 1).min(width - 1), (y0 + 1).min(height - 1));
        let [a, b, c, d] = [(x0, y0), (x1, y0), (x0, y1), (x1, y1)].map(|(x, y)| image.get_pixel(x, y).0);
        image::Rgb(std::array::from_fn(|k| {
            let top = f64::from(a[k]) * (1.0 - fx) + f64::from(b[k]) * fx;
            let bottom = f64::from(c[k]) * (1.0 - fx) + f64::from(d[k]) * fx;
            (top * (1.0 - fy) + bottom * fy).round() as u8
        }))
    })
}

// --- Colour ---------------------------------------------------------------------------

pub fn radius(width: u32, height: u32) -> u32 {
    (width.max(height) / 32).max(8)
}

/// Black and white from grey values: each pixel is black below 90 % of the mean around it.
pub fn black_white(grey: &mut [u8], width: u32, height: u32) {
    let (w, h, r) = (width as usize, height as usize, radius(width, height) as usize);
    // The sums of each row's part of the square, then a sum that slides down each column.
    let mut rows = vec![0u32; grey.len()];
    for y in 0..h {
        let base = y * w;
        let mut sum: u32 = (0..w.min(r + 1)).map(|x| u32::from(grey[base + x])).sum();
        for x in 0..w {
            rows[base + x] = sum;
            if x + r + 1 < w {
                sum += u32::from(grey[base + x + r + 1]);
            }
            if x >= r {
                sum -= u32::from(grey[base + x - r]);
            }
        }
    }
    for x in 0..w {
        let wide = (w.min(x + r + 1) - x.saturating_sub(r)) as u64;
        let mut sum: u64 = (0..h.min(r + 1)).map(|y| u64::from(rows[y * w + x])).sum();
        for y in 0..h {
            let count = wide * (h.min(y + r + 1) - y.saturating_sub(r)) as u64;
            let p = y * w + x;
            grey[p] = if u64::from(grey[p]) * count * 10 < sum * 9 { 0 } else { 255 };
            if y + r + 1 < h {
                sum += u64::from(rows[(y + r + 1) * w + x]);
            }
            if y >= r {
                sum -= u64::from(rows[(y - r) * w + x]);
            }
        }
    }
}

/// The page as a JPEG, coloured as asked.
pub fn jpeg(page: RgbImage, colour: Colour) -> Result<Vec<u8>, Stop> {
    use jpeg_encoder::{ColorType, Encoder, SamplingFactor};
    let (w, h) = page.dimensions();
    let (data, kind) = match colour {
        Colour::Colour => (page.into_raw(), ColorType::Rgb),
        Colour::Grey | Colour::Bw => {
            let mut grey: Vec<u8> = page.pixels().map(|p| grey(p[0], p[1], p[2])).collect();
            if colour == Colour::Bw {
                black_white(&mut grey, w, h);
            }
            (grey, ColorType::Luma)
        }
    };
    let mut out = Vec::new();
    let mut encoder = Encoder::new(&mut out, JPEG_QUALITY);
    encoder.set_sampling_factor(SamplingFactor::R_4_4_4);
    encoder.set_optimized_huffman_tables(true);
    encoder.encode(&data, w as u16, h as u16, kind).map_err(|e| Stop::Problem("failed", e.to_string()))?;
    Ok(out)
}

// --- What the window asks for ---------------------------------------------------------

#[derive(Serialize)]
pub struct Found {
    /// A small picture as a data URL.
    pub image: String,
    pub width: u32,
    pub height: u32,
    pub corners: Quad,
}

fn read(path: &Path) -> Result<RgbImage, Stop> {
    let name = outputs::file_name(path);
    let format =
        Registry::get().format_of(&name).filter(|f| f.kind == "image").ok_or(Stop::code("not_an_image"))?;
    outputs::guarded("unreadable", || Ok(picture::decode(path, &format.id)?.image.to_rgb8()))
}

/// A picture for the dialog, with the corners of the page in it.
pub fn find(path: &Path) -> Result<Found, Stop> {
    let image = read(path)?;
    let corners = corners(&image);
    let (width, height) = image.dimensions();
    let small = DynamicImage::ImageRgb8(image).thumbnail(PREVIEW_SIDE, PREVIEW_SIDE).to_rgb8();
    let jpeg = jpeg(small, Colour::Colour)?;
    Ok(Found {
        image: format!("data:image/jpeg;base64,{}", BASE64_STANDARD.encode(jpeg)),
        width,
        height,
        corners,
    })
}

/// Pictures, each with its corners, to one PDF next to the first: "<first> (scan).pdf". A picture
/// without corners gets the ones that `corners` finds.
pub struct ScanTask {
    pub sources: Vec<PathBuf>,
    pub corners: Vec<Option<Quad>>,
    pub colour: Colour,
    pub paper: Paper,
}

pub fn sheet(paper: Paper) -> Sheet {
    Sheet {
        paper,
        per_sheet: 1,
        columns: 0,
        orientation: Orientation::Auto,
        fill: false,
        margin: 0.0,
        gap: 0.0,
        quality: Quality::Original,
    }
}

impl Task for ScanTask {
    fn kind(&self) -> &'static str {
        "scan"
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    fn options(&self) -> BTreeMap<String, String> {
        let paper = format!("{:?}", self.paper).to_lowercase();
        BTreeMap::from([("colour".into(), self.colour.code().into()), ("page_size".into(), paper)])
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let count = self.sources.len();
        let report = |index: usize, part: f64| {
            ctx.report(Progress {
                file_index: index,
                file_count: count,
                file_name: outputs::file_name(&self.sources[index]),
                overall: (index as f64 + part) / count as f64,
            })
        };
        let mut pages = Vec::new();
        for (index, source) in self.sources.iter().enumerate() {
            ctx.check_cancelled()?;
            report(index, 0.0);
            let chosen = self.corners.get(index).copied().flatten();
            let page = ctx.workspace.join(format!("page-{index}.jpg"));
            let made = read(source).and_then(|image| {
                let quad = chosen.unwrap_or_else(|| corners(&image));
                if !convex(&quad) {
                    return Err(Stop::code("scan_bad_corners"));
                }
                let straight = outputs::guarded("failed", || Ok(straighten(&image, &quad)))?;
                Ok(fs::write(&page, jpeg(straight, self.colour)?)?)
            });
            match made {
                Ok(()) => pages.push(page),
                Err(Stop::Problem(code, detail)) => {
                    result.errors.push(JobError::new(outputs::file_name(source), code, detail))
                }
                Err(Stop::Cancelled) => return Err(Cancelled),
            }
        }
        // A PDF with a page missing would go unnoticed.
        if !result.errors.is_empty() || pages.is_empty() {
            return Ok(result);
        }
        let sizes: Vec<(u32, u32)> =
            pages.iter().map(|p| image::image_dimensions(p).unwrap_or((1, 1))).collect();
        let images: Vec<Source> = pages
            .iter()
            .zip(&sizes)
            .map(|(path, &size)| Source { path, format: "jpg", turns: 0, size })
            .collect();
        let first = &self.sources[0];
        let name = format!("{} (scan).pdf", outputs::stem(first));
        let sheet = sheet(self.paper);
        let made = outputs::create(first, &name, |file| {
            pdf::from_images(file, &images, &sheet, |index| {
                ctx.check_cancelled()?;
                report(index, 0.5);
                Ok(())
            })
        });
        match made {
            Ok(output) => result.outputs.push(output),
            Err(Stop::Problem(code, detail)) => {
                result.errors.push(JobError::new(outputs::file_name(first), code, detail))
            }
            Err(Stop::Cancelled) => return Err(Cancelled),
        }
        Ok(result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::jobs::JobContext;
    use std::sync::atomic::AtomicBool;

    /// The page of the scanner checks: corners in pixels of a 400 × 300 picture (as in Checks.kt).
    const PAGE: Quad = [[80.0, 40.0], [330.0, 60.0], [310.0, 270.0], [60.0, 250.0]];

    fn inside(quad: &Quad, x: f64, y: f64) -> bool {
        (0..4).all(|i| {
            let (a, b) = (quad[i], quad[(i + 1) % 4]);
            (b[0] - a[0]) * (y - a[1]) - (b[1] - a[1]) * (x - a[0]) >= 0.0
        })
    }

    /// A grey (60) picture with a white page whose corners are `PAGE` × `scale`.
    fn page_picture(width: u32, height: u32, scale: f64) -> RgbImage {
        let quad = PAGE.map(|[x, y]| [x * scale, y * scale]);
        RgbImage::from_fn(width, height, |x, y| {
            let g = if inside(&quad, f64::from(x) + 0.5, f64::from(y) + 0.5) { 255 } else { 60 };
            image::Rgb([g, g, g])
        })
    }

    fn wanted() -> Quad {
        PAGE.map(|[x, y]| [x / 400.0, y / 300.0])
    }

    fn near(got: &Quad, want: &Quad, within: f64) {
        for (i, (g, w)) in got.iter().zip(want).enumerate() {
            assert!(
                (g[0] - w[0]).abs() <= within && (g[1] - w[1]).abs() <= within,
                "corner {i}: got {got:?}, want {want:?}"
            );
        }
    }

    #[test]
    fn finds_the_corners_of_a_page() {
        near(&corners(&page_picture(400, 300, 1.0)), &wanted(), 0.02);
    }

    #[test]
    fn finds_the_page_in_a_large_picture_after_making_it_small() {
        let big = page_picture(1600, 1200, 4.0);
        let (_, w, h) = shrink(&big);
        assert_eq!((w, h), (256, 192));
        near(&corners(&big), &wanted(), 0.02);
    }

    #[test]
    fn whole_picture_when_no_page_stands_out() {
        assert_eq!(corners(&RgbImage::from_pixel(200, 100, image::Rgb([255, 255, 255]))), WHOLE);
        assert_eq!(corners(&page_picture(400, 300, 0.3)), WHOLE);
    }

    #[test]
    fn size_of_the_straightened_page() {
        assert_eq!(page_size(&wanted(), 400, 300), (251, 211));
        assert_eq!(page_size(&WHOLE, 8000, 6000), (4000, 3000));
        assert_eq!(small_size(100, 50), (100, 50));
        assert_eq!(small_size(1000, 3000), (85, 256));
    }

    #[test]
    fn crossed_corners_are_not_a_page() {
        let q = wanted();
        assert!(convex(&q));
        assert!(!convex(&[q[0], q[2], q[1], q[3]]));
        assert!((area(&WHOLE) - 1.0).abs() < 1e-12);
    }

    #[test]
    fn otsu_splits_two_greys_between_them() {
        let grey: Vec<u8> = (0..100).map(|i| if i < 30 { 40 } else { 200 }).collect();
        let t = otsu(&grey);
        assert!((40..200).contains(&t), "threshold {t}");
    }

    #[test]
    fn the_transform_puts_the_corners_of_the_square_on_the_page() {
        let m = square_to(&PAGE);
        for (uv, want) in [[0.0, 0.0], [1.0, 0.0], [1.0, 1.0], [0.0, 1.0]].iter().zip(PAGE) {
            let got = apply(&m, uv[0], uv[1]);
            assert!((got[0] - want[0]).abs() < 1e-9 && (got[1] - want[1]).abs() < 1e-9, "{got:?} {want:?}");
        }
        // A rectangle stays a scale and a shift.
        let m = square_to(&[[10.0, 20.0], [110.0, 20.0], [110.0, 70.0], [10.0, 70.0]]);
        let want = [100.0, 0.0, 10.0, 0.0, 50.0, 20.0, 0.0, 0.0];
        assert!(m.iter().zip(want).all(|(a, b)| (a - b).abs() < 1e-12), "{m:?}");
    }

    #[test]
    fn straightening_gives_a_white_page_without_the_background() {
        let image = page_picture(400, 300, 1.0);
        let page = straighten(&image, &corners(&image));
        assert!(
            (248..=254).contains(&page.width()) && (208..=214).contains(&page.height()),
            "{:?}",
            page.dimensions()
        );
        let dark = page.pixels().filter(|p| p[0] < 128).count();
        assert!(dark * 100 < 3 * (page.width() * page.height()) as usize, "{dark} dark pixels");
        // A mark near the top left of the page lands near the top left of the result.
        let mut marked = image;
        for y in 60..70 {
            for x in 100..110 {
                marked.put_pixel(x, y, image::Rgb([0, 0, 0]));
            }
        }
        let page = straighten(&marked, &wanted());
        let at = |x: u32, y: u32| page.get_pixel(x, y)[0];
        assert!(at(25, 22) < 60, "the mark is at {}", at(25, 22));
        assert!(at(200, 150) > 200);
    }

    #[test]
    fn black_and_white_keeps_text_in_a_shadow() {
        // Light falls from the left: 230 on the left to 110 on the right; text is 50 darker.
        let (w, h) = (320u32, 120u32);
        let mut grey: Vec<u8> = (0..w * h)
            .map(|p| {
                let (x, y) = (p % w, p / w);
                let light = 230 - 120 * x / w;
                (if (50..=60).contains(&y) && (10..=25).contains(&(x % 40)) { light - 50 } else { light })
                    as u8
            })
            .collect();
        black_white(&mut grey, w, h);
        let at = |x: u32, y: u32| grey[(y * w + x) as usize];
        assert_eq!((at(15, 55), at(295, 55), at(5, 10), at(315, 10)), (0, 0, 255, 255));
        assert_eq!(grey.iter().filter(|&&g| g == 0).count(), 8 * 16 * 11);
    }

    #[test]
    fn black_and_white_gives_the_same_as_with_sums_of_rectangles() {
        let (w, h) = (97u32, 61u32);
        let mut seed = 39u32;
        let grey: Vec<u8> = (0..w * h)
            .map(|_| {
                seed = seed.wrapping_mul(1_103_515_245).wrapping_add(12345);
                (seed >> 16) as u8
            })
            .collect();
        let r = radius(w, h) as i64;
        let want: Vec<u8> = (0..(w * h) as i64)
            .map(|p| {
                let (x, y) = (p % i64::from(w), p / i64::from(w));
                let (mut sum, mut count) = (0u64, 0u64);
                for yy in (y - r).max(0)..(y + r + 1).min(i64::from(h)) {
                    for xx in (x - r).max(0)..(x + r + 1).min(i64::from(w)) {
                        sum += u64::from(grey[(yy * i64::from(w) + xx) as usize]);
                        count += 1;
                    }
                }
                if u64::from(grey[p as usize]) * count * 10 < sum * 9 {
                    0
                } else {
                    255
                }
            })
            .collect();
        let mut got = grey.clone();
        black_white(&mut got, w, h);
        assert_eq!(got, want);
    }

    #[test]
    fn pictures_become_one_pdf_with_a_page_each() {
        let dir = std::env::temp_dir().join(format!("filekit-scan-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        let work = dir.join("work");
        fs::create_dir_all(&work).unwrap();
        let first = dir.join("page one.png");
        page_picture(400, 300, 1.0).save(&first).unwrap();
        let second = dir.join("page two.png");
        page_picture(400, 300, 1.0).save(&second).unwrap();
        let mut task = ScanTask {
            sources: vec![first.clone(), second],
            corners: vec![Some(wanted()), None],
            colour: Colour::Bw,
            paper: Paper::A4,
        };
        let cancelled = AtomicBool::new(false);
        let report = |_: Progress| {};
        let result = task.run(&JobContext::for_test(&work, &cancelled, &report)).unwrap();
        assert!(result.errors.is_empty(), "{:?}", result.errors);
        assert_eq!(result.outputs, vec![dir.join("page one (scan).pdf")]);
        let doc = lopdf::Document::load(&result.outputs[0]).unwrap();
        assert_eq!(doc.get_pages().len(), 2);
        let bad = ScanTask {
            corners: vec![[wanted()[0], wanted()[2], wanted()[1], wanted()[3]]],
            sources: vec![first],
            ..task
        }
        .run(&JobContext::for_test(&work, &cancelled, &report))
        .unwrap();
        assert_eq!(bad.errors[0].code, "scan_bad_corners");
        assert!(bad.outputs.is_empty());
        fs::remove_dir_all(&dir).unwrap();
    }
}
