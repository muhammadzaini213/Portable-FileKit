//! Reading, writing and changing images, with the same presets and rules as the Android app
//! (spec/COMPRESSION.md).

use flate2::read::GzDecoder;
use image::{
    codecs::{gif::GifEncoder, ico::IcoEncoder, png::PngEncoder},
    imageops::FilterType,
    metadata::Orientation,
    DynamicImage, ExtendedColorType, ImageDecoder, ImageEncoder, ImageReader, Limits, RgbaImage,
};
use img_parts::{Bytes, DynImage, ImageEXIF, ImageICC};
use serde::{Deserialize, Serialize};
use std::{
    borrow::Cow,
    fs::File,
    io::{Cursor, Read},
    path::Path,
    thread,
};

/// Decoded pixels may take this much memory; larger images are refused instead of crashing the app.
pub const MAX_MEMORY: u64 = 1 << 30;
/// Limits of the formats themselves.
const MAX_JPEG: u32 = 65_535;
const MAX_WEBP: u32 = 16_383;
const MAX_ICO: u32 = 256;

#[derive(Debug)]
pub enum ImageError {
    Unreadable(String),
    TooLarge,
    Failed(String),
}

impl From<image::ImageError> for ImageError {
    fn from(e: image::ImageError) -> Self {
        match e {
            image::ImageError::Limits(_) => Self::TooLarge,
            e => Self::Failed(e.to_string()),
        }
    }
}

pub fn failed(e: impl std::fmt::Display) -> ImageError {
    ImageError::Failed(e.to_string())
}

pub type Result<T> = std::result::Result<T, ImageError>;

/// Pixels, with what else is worth keeping from the file.
#[derive(Debug)]
pub struct Picture {
    pub image: DynamicImage,
    /// Without it, photos of phones with wide colours look dull.
    pub icc: Option<Vec<u8>>,
    /// Its orientation is already "upright".
    exif: Option<Vec<u8>>,
}

fn unreadable(e: image::ImageError) -> ImageError {
    match e {
        image::ImageError::Limits(_) => ImageError::TooLarge,
        e => ImageError::Unreadable(e.to_string()),
    }
}

/// HEIC and AVIF go through ffmpeg; it gives a PAM picture.
fn through_ffmpeg(format: &str) -> bool {
    matches!(format, "heic" | "avif")
}

/// Opens the file and hands its decoder to `then`.
fn with_decoder<T>(path: &Path, format: &str, then: impl DecoderUser<T>) -> Result<T> {
    let io = |e: std::io::Error| ImageError::Unreadable(e.to_string());
    if through_ffmpeg(format) {
        let pam = crate::media::still(path).map_err(ImageError::Unreadable)?;
        let reader = ImageReader::with_format(Cursor::new(pam), image::ImageFormat::Pnm);
        return then.use_it(limited(reader)?);
    }
    // The content decides, not the name: a PNG called .jpg still opens.
    let reader = ImageReader::open(path).map_err(io)?.with_guessed_format().map_err(io)?;
    then.use_it(limited(reader)?)
}

/// Something done with a decoder of any type.
trait DecoderUser<T> {
    fn use_it(self, decoder: impl ImageDecoder) -> Result<T>;
}

fn limited<R: std::io::BufRead + std::io::Seek + 'static>(
    mut reader: ImageReader<R>,
) -> Result<impl ImageDecoder> {
    let mut limits = Limits::no_limits();
    limits.max_alloc = Some(MAX_MEMORY);
    reader.limits(limits);
    reader.into_decoder().map_err(unreadable)
}

struct Size;
impl DecoderUser<(u32, u32)> for Size {
    fn use_it(self, mut decoder: impl ImageDecoder) -> Result<(u32, u32)> {
        let (width, height) = decoder.dimensions();
        let sideways = decoder.orientation().is_ok_and(|o| o.to_exif() >= 5);
        Ok(if sideways { (height, width) } else { (width, height) })
    }
}

struct Decode;
impl DecoderUser<Picture> for Decode {
    fn use_it(self, mut decoder: impl ImageDecoder) -> Result<Picture> {
        if decoder.total_bytes() > MAX_MEMORY {
            return Err(ImageError::TooLarge);
        }
        // A profile for CMYK or grey does not fit the RGB pixels that are written later.
        let icc = decoder.icc_profile().ok().flatten().filter(|p| p.get(16..20) == Some(b"RGB ".as_slice()));
        let mut exif = decoder.exif_metadata().ok().flatten();
        let orientation = decoder.orientation().ok();
        let mut image = DynamicImage::from_decoder(decoder).map_err(unreadable)?;
        if let Some(o) = orientation {
            image.apply_orientation(o);
        }
        if let Some(exif) = &mut exif {
            let _ = Orientation::remove_from_exif_chunk(exif); // applied above
        }
        if matches!(image, DynamicImage::ImageRgb32F(_) | DynamicImage::ImageRgba32F(_)) {
            image = image.to_rgba8().into();
        }
        Ok(Picture { image, icc, exif })
    }
}

/// The width and height as `decode` gives them, without reading the pixels.
pub fn size(path: &Path, format: &str) -> Result<(u32, u32)> {
    if format == "svg" {
        let image = decode_svg(path)?;
        return Ok((image.width(), image.height()));
    }
    with_decoder(path, format, Size)
}

/// Reads the first frame, upright: the EXIF orientation is applied to the pixels.
pub fn decode(path: &Path, format: &str) -> Result<Picture> {
    if format == "svg" {
        return Ok(Picture { image: decode_svg(path)?, icc: None, exif: None });
    }
    with_decoder(path, format, Decode)
}

/// The cover in a song: for ffmpeg it is a picture like that in a HEIC file.
pub fn cover(path: &Path) -> Result<DynamicImage> {
    Ok(with_decoder(path, "heic", Decode)?.image)
}

impl Picture {
    /// At most how many bytes `finish` adds.
    pub fn extra_bytes(&self, keep_metadata: bool) -> u64 {
        const HEADERS: usize = 128;
        let size = |part: &Option<Vec<u8>>| part.as_ref().map_or(0, |p| p.len() + HEADERS);
        (size(&self.icc) + if keep_metadata { size(&self.exif) } else { 0 }) as u64
    }

    /// Adds the colour profile, and the EXIF data if wanted, to an encoded file.
    pub fn finish(&self, encoded: Vec<u8>, keep_metadata: bool) -> Vec<u8> {
        let exif = self.exif.as_ref().filter(|_| keep_metadata);
        if exif.is_none() && self.icc.is_none() {
            return encoded;
        }
        let bytes = Bytes::from(encoded);
        // None for formats other than JPEG, PNG and WebP.
        let Ok(Some(mut file)) = DynImage::from_bytes(bytes.clone()) else {
            return bytes.into();
        };
        file.set_icc_profile(self.icc.clone().map(Bytes::from));
        file.set_exif(exif.cloned().map(Bytes::from));
        file.encoder().bytes().into()
    }
}

/// Small drawings are enlarged so that they stay sharp as pixels. Nothing outside the file is read.
fn decode_svg(path: &Path) -> Result<DynamicImage> {
    const MAX_BYTES: u64 = 128 << 20;
    let unreadable = |e: std::io::Error| ImageError::Unreadable(e.to_string());
    let mut data = Vec::new();
    File::open(path).and_then(|f| f.take(MAX_BYTES + 1).read_to_end(&mut data)).map_err(unreadable)?;
    if data.starts_with(GZIP) {
        let packed = std::mem::take(&mut data);
        GzDecoder::new(&packed[..]).take(MAX_BYTES + 1).read_to_end(&mut data).map_err(unreadable)?;
    }
    if data.len() as u64 > MAX_BYTES {
        return Err(ImageError::TooLarge);
    }
    let text = String::from_utf8(data).map_err(|e| ImageError::Unreadable(e.to_string()))?;

    // The XML parser calls itself for every element inside another, and a full stack ends the
    // app. So this thread has room for as many elements as `draw_svg` allows. The system only
    // hands out the part that is used.
    const STACK: usize = 1 << 30;
    let thread = thread::Builder::new().name("filekit-svg".into()).stack_size(STACK);
    thread::scope(|scope| {
        let drawing = thread.spawn_scoped(scope, || draw_svg(&text));
        let drawing = drawing.map_err(|e| ImageError::Failed(e.to_string()))?;
        drawing.join().unwrap_or_else(|panic| std::panic::resume_unwind(panic))
    })
}

const GZIP: &[u8] = &[0x1F, 0x8B];

fn draw_svg(text: &str) -> Result<DynamicImage> {
    use resvg::{
        tiny_skia,
        usvg::{self, roxmltree},
    };
    const SIDE: f32 = 2048.0;
    const MAX_NODES: u32 = 500_000;
    const MAX_INNER_ELEMENTS: usize = 50_000;
    let mut options = usvg::Options::default();
    options.image_href_resolver.resolve_string = Box::new(|_, _| None);
    // An SVG inside the SVG is read without the limit below.
    let inner = usvg::ImageHrefResolver::default_data_resolver();
    options.image_href_resolver.resolve_data = Box::new(move |mime, data, options| {
        let is_text = mime == "image/svg+xml" || mime == "text/plain";
        let elements = || data.iter().filter(|b| **b == b'<').count();
        if is_text && (data.starts_with(GZIP) || elements() > MAX_INNER_ELEMENTS) {
            return None;
        }
        inner(mime, data, options)
    });
    options.fontdb_mut().load_system_fonts();
    let limits = roxmltree::ParsingOptions { allow_dtd: true, nodes_limit: MAX_NODES };
    let xml = roxmltree::Document::parse_with_options(text, limits).map_err(|e| match e {
        roxmltree::Error::NodesLimitReached => ImageError::TooLarge,
        e => ImageError::Unreadable(e.to_string()),
    })?;
    let tree = usvg::Tree::from_xmltree(&xml, &options).map_err(|e| match e {
        // Also said for elements that are more than 1,024 deep.
        usvg::Error::ElementsLimitReached
        | usvg::Error::ParsingFailed(roxmltree::Error::NodesLimitReached) => ImageError::TooLarge,
        e => ImageError::Unreadable(e.to_string()),
    })?;
    let (w, h) = (tree.size().width(), tree.size().height());
    let scale = SIDE / w.max(h);
    let (pw, ph) = ((w * scale).round().max(1.0) as u32, (h * scale).round().max(1.0) as u32);
    let mut pixels = tiny_skia::Pixmap::new(pw, ph).ok_or(ImageError::TooLarge)?;
    resvg::render(&tree, tiny_skia::Transform::from_scale(scale, scale), &mut pixels.as_mut());
    let rgba = pixels.pixels().iter().flat_map(|p| {
        let c = p.demultiply();
        [c.red(), c.green(), c.blue(), c.alpha()]
    });
    let image = RgbaImage::from_raw(pw, ph, rgba.collect()).ok_or(ImageError::TooLarge)?;
    Ok(DynamicImage::ImageRgba8(image))
}

#[derive(Clone, Copy, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Level {
    High,
    Medium,
    Low,
}

/// `longest_side` 0 keeps the size. For PNG, `colors` 0 is lossless, otherwise the palette size.
#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Settings {
    pub quality: u8,
    #[serde(default)]
    pub longest_side: u32,
    #[serde(default)]
    pub colors: u16,
}

pub fn preset(level: Level, format: &str) -> Settings {
    let (quality, longest_side, colors) = match (format, level) {
        ("png", Level::High) => (100, 0, 0),
        ("png", Level::Medium) => (100, 0, 256),
        ("png", Level::Low) => (100, 1600, 256),
        (_, Level::High) => (90, 0, 0),
        (_, Level::Medium) => (75, 0, 0),
        (_, Level::Low) => (55, 1600, 0),
    };
    Settings { quality, longest_side, colors }
}

/// Never enlarges.
pub fn fit(image: &DynamicImage, longest_side: u32) -> Cow<'_, DynamicImage> {
    if longest_side == 0 || image.width().max(image.height()) <= longest_side {
        return Cow::Borrowed(image);
    }
    Cow::Owned(image.resize(longest_side, longest_side, FilterType::Lanczos3))
}

pub fn encode(image: &DynamicImage, format: &str, settings: Settings) -> Result<Vec<u8>> {
    let image = fit(image, settings.longest_side);
    let image = image.as_ref();
    let quality = settings.quality.clamp(1, 100);
    let (w, h) = (image.width(), image.height());
    let mut out = Vec::new();
    match format {
        "jpg" => {
            if w.max(h) > MAX_JPEG {
                return Err(ImageError::TooLarge);
            }
            use jpeg_encoder::{ColorType, Encoder, SamplingFactor};
            let mut encoder = Encoder::new(&mut out, quality);
            let full = quality >= 90;
            encoder.set_sampling_factor(if full { SamplingFactor::R_4_4_4 } else { SamplingFactor::R_4_2_0 });
            encoder.set_optimized_huffman_tables(true);
            encoder.encode(&on_white(image), w as u16, h as u16, ColorType::Rgb).map_err(failed)?;
        }
        "webp" => {
            if w.max(h) > MAX_WEBP {
                return Err(ImageError::TooLarge);
            }
            let rgba = image.to_rgba8();
            let encoded = webp::Encoder::from_rgba(&rgba, w, h)
                .encode_simple(false, f32::from(quality))
                .map_err(|e| ImageError::Failed(format!("{e:?}")))?;
            out.extend_from_slice(&encoded);
        }
        "png" if settings.colors > 0 => {
            png_palette(&image.to_rgba8(), settings.colors.clamp(2, 256), &mut out)?
        }
        "png" => {
            use image::codecs::png::{CompressionType, FilterType};
            let encoder = PngEncoder::new_with_quality(&mut out, CompressionType::Best, FilterType::Adaptive);
            image.write_with_encoder(encoder)?;
        }
        "gif" => GifEncoder::new(&mut out).encode(&image.to_rgba8(), w, h, ExtendedColorType::Rgba8)?,
        "ico" => {
            let icon = fit(image, MAX_ICO).to_rgba8();
            IcoEncoder::new(&mut out).write_image(
                &icon,
                icon.width(),
                icon.height(),
                ExtendedColorType::Rgba8,
            )?;
        }
        "bmp" | "tiff" => {
            let kind = if format == "bmp" { image::ImageFormat::Bmp } else { image::ImageFormat::Tiff };
            let plain = match image.color().has_alpha() {
                true => DynamicImage::ImageRgba8(image.to_rgba8()),
                false => DynamicImage::ImageRgb8(image.to_rgb8()),
            };
            let mut cursor = Cursor::new(Vec::new());
            plain.write_to(&mut cursor, kind)?;
            out = cursor.into_inner();
        }
        _ => return Err(ImageError::Failed(format!("cannot write {format}"))),
    }
    Ok(out)
}

/// JPEG has no transparency; it becomes white, as on Android.
pub fn on_white(image: &DynamicImage) -> Vec<u8> {
    if !image.color().has_alpha() {
        return image.to_rgb8().into_raw();
    }
    let blend = |c: u8, a: u8| ((u32::from(c) * u32::from(a) + 255 * (255 - u32::from(a)) + 127) / 255) as u8;
    image
        .to_rgba8()
        .pixels()
        .flat_map(|p| [blend(p[0], p[3]), blend(p[1], p[3]), blend(p[2], p[3])])
        .collect()
}

fn png_palette(image: &RgbaImage, colors: u16, out: &mut Vec<u8>) -> Result<()> {
    let (w, h) = image.dimensions();
    let mut quantizer = imagequant::new();
    quantizer.set_max_colors(colors.into()).map_err(failed)?;
    let pixels: Vec<_> = image.pixels().map(|p| imagequant::RGBA::new(p[0], p[1], p[2], p[3])).collect();
    let mut input = quantizer.new_image(pixels, w as usize, h as usize, 0.0).map_err(failed)?;
    let mut result = quantizer.quantize(&mut input).map_err(failed)?;
    let (palette, indexes) = result.remapped(&mut input).map_err(failed)?;

    let mut encoder = png::Encoder::new(out, w, h);
    encoder.set_color(png::ColorType::Indexed);
    encoder.set_depth(png::BitDepth::Eight);
    encoder.set_compression(png::Compression::High);
    encoder.set_palette(palette.iter().flat_map(|c| [c.r, c.g, c.b]).collect::<Vec<_>>());
    if palette.iter().any(|c| c.a < 255) {
        encoder.set_trns(palette.iter().map(|c| c.a).collect::<Vec<_>>());
    }
    let mut writer = encoder.write_header().map_err(failed)?;
    writer.write_image_data(&indexes).map_err(failed)?;
    writer.finish().map_err(failed)
}

/// About how many bytes `image` takes with `settings`: a piece from the middle is encoded, and its
/// bytes per pixel are scaled up.
pub fn estimate(image: &DynamicImage, format: &str, settings: Settings) -> Result<u64> {
    const SAMPLE: f64 = 512.0;
    let (w, h) = (image.width(), image.height());
    let longest = f64::from(w.max(h));
    let scale = match settings.longest_side {
        0 => 1.0,
        side => (f64::from(side) / longest).min(1.0),
    };
    let side = ((SAMPLE / scale) as u32).clamp(1, w.min(h).max(1));
    let piece = image.crop_imm((w - side) / 2, (h - side) / 2, side, side);
    let piece = fit(&piece, ((f64::from(side) * scale) as u32).max(1));
    let bytes = encode(&piece, format, Settings { longest_side: 0, ..settings })?.len() as f64;
    let pixels = f64::from(piece.width()) * f64::from(piece.height());
    Ok((bytes / pixels * f64::from(w) * f64::from(h) * scale * scale) as u64)
}

/// The best quality that fits in `target` bytes: a binary search between Low and High with at most
/// 6 tries, then the same at Low's size. Returns the smallest result and false if nothing fits.
pub fn fit_target(image: &DynamicImage, format: &str, target: u64) -> Result<(Vec<u8>, bool)> {
    let fits = |bytes: &Vec<u8>| bytes.len() as u64 <= target;
    let mut smallest: Option<Vec<u8>> = None;
    let mut keep = |bytes: &Vec<u8>| {
        if smallest.as_ref().is_none_or(|s| bytes.len() < s.len()) {
            smallest = Some(bytes.clone());
        }
    };
    if format == "png" {
        for level in [Level::High, Level::Medium, Level::Low] {
            let bytes = encode(image, format, preset(level, format))?;
            if fits(&bytes) {
                return Ok((bytes, true));
            }
            keep(&bytes);
        }
        return Ok((smallest.unwrap_or_default(), false));
    }
    let (high, low) = (preset(Level::High, format), preset(Level::Low, format));
    for longest_side in [0, low.longest_side] {
        if longest_side > 0 && image.width().max(image.height()) <= longest_side {
            break;
        }
        let scaled = fit(image, longest_side);
        let at = |quality| encode(&scaled, format, Settings { quality, longest_side: 0, colors: 0 });
        let best = at(high.quality)?;
        if fits(&best) {
            return Ok((best, true));
        }
        let mut found = at(low.quality)?;
        if !fits(&found) {
            keep(&found);
            continue;
        }
        let (mut lo, mut hi) = (low.quality, high.quality);
        for _ in 0..4 {
            if hi - lo <= 1 {
                break;
            }
            let middle = lo + (hi - lo) / 2;
            let bytes = at(middle)?;
            if fits(&bytes) {
                (found, lo) = (bytes, middle);
            } else {
                hi = middle;
            }
        }
        return Ok((found, true));
    }
    Ok((smallest.unwrap_or_default(), false))
}

/// Applied in this order: rotate, flip, crop around the centre, resize.
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Edit {
    /// Clockwise: 0, 90, 180 or 270.
    pub rotate: u32,
    pub flip_h: bool,
    pub flip_v: bool,
    pub aspect: Option<(u32, u32)>,
    pub longest_side: u32,
    pub percent: u32,
}

impl Edit {
    pub fn apply(&self, mut image: DynamicImage) -> DynamicImage {
        image = match self.rotate % 360 {
            90 => image.rotate90(),
            180 => image.rotate180(),
            270 => image.rotate270(),
            _ => image,
        };
        if self.flip_h {
            image = image.fliph();
        }
        if self.flip_v {
            image = image.flipv();
        }
        if let Some((aw, ah)) = self.aspect.filter(|(w, h)| *w > 0 && *h > 0) {
            let (w, h) = (image.width(), image.height());
            let ratio = f64::from(aw) / f64::from(ah);
            let nw = ((f64::from(h) * ratio).round() as u32).clamp(1, w);
            let nh = ((f64::from(w) / ratio).round() as u32).clamp(1, h);
            image = image.crop_imm((w - nw) / 2, (h - nh) / 2, nw, nh);
        }
        if self.longest_side > 0 {
            image = fit(&image, self.longest_side).into_owned();
        } else if !matches!(self.percent, 0 | 100) {
            let side = |n: u32| ((u64::from(n) * u64::from(self.percent) + 50) / 100).max(1) as u32;
            image = image.resize_exact(side(image.width()), side(image.height()), FilterType::Lanczos3);
        }
        image
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;

    /// A gradient with some detail, half of it see-through.
    fn sample(w: u32, h: u32) -> DynamicImage {
        DynamicImage::ImageRgba8(RgbaImage::from_fn(w, h, |x, y| {
            image::Rgba([
                (x * 255 / w) as u8,
                (y * 255 / h) as u8,
                ((x * y) % 97) as u8,
                if x < w / 2 { 255 } else { 90 },
            ])
        }))
    }

    /// Like a photo: soft shapes with noise.
    fn photo(w: u32, h: u32) -> DynamicImage {
        let mut seed = 1u32;
        DynamicImage::ImageRgb8(image::RgbImage::from_fn(w, h, |x, y| {
            let mut channel = |step: f32| {
                seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                let shape = (x as f32 / step).sin() * (y as f32 / step).cos() * 90.0 + 128.0;
                (shape + (seed >> 24) as f32 / 10.0 - 12.0) as u8
            };
            image::Rgb([channel(90.0), channel(140.0), channel(230.0)])
        }))
    }

    #[test]
    fn every_format_reads_back() {
        let t = TempDir::new();
        for format in ["jpg", "png", "webp", "gif", "bmp", "tiff", "ico"] {
            let bytes = encode(&sample(200, 120), format, preset(Level::High, format)).unwrap();
            let path = t.path().join(format!("a.{format}"));
            std::fs::write(&path, bytes).unwrap();
            let back = decode(&path, format).unwrap();
            assert_eq!((back.image.width(), back.image.height()), (200, 120), "{format}");
        }
    }

    #[test]
    fn transparency_becomes_white_in_jpeg() {
        let clear = DynamicImage::ImageRgba8(RgbaImage::from_pixel(4, 4, image::Rgba([0, 0, 0, 0])));
        assert!(on_white(&clear).iter().all(|&c| c == 255));
    }

    #[test]
    fn lower_levels_are_smaller() {
        let image = photo(1800, 500);
        for format in ["jpg", "webp", "png"] {
            let size = |level| encode(&image, format, preset(level, format)).unwrap().len();
            assert!(
                size(Level::Low) < size(Level::Medium) && size(Level::Medium) < size(Level::High),
                "{format}"
            );
        }
    }

    #[test]
    fn target_size_is_kept_or_reported() {
        let image = sample(1200, 800);
        let high = encode(&image, "jpg", preset(Level::High, "jpg")).unwrap().len() as u64;
        let low = encode(&image, "jpg", preset(Level::Low, "jpg")).unwrap().len() as u64;
        let target = (high + low) / 2;
        let (bytes, fits) = fit_target(&image, "jpg", target).unwrap();
        assert!(fits && bytes.len() as u64 <= target && bytes.len() as u64 >= low);
        assert!(!fit_target(&image, "jpg", 10).unwrap().1);
    }

    #[test]
    fn edits_run_in_order() {
        let edit = Edit { rotate: 90, aspect: Some((1, 1)), longest_side: 50, ..Edit::default() };
        let out = edit.apply(sample(400, 200));
        assert_eq!((out.width(), out.height()), (50, 50));
        let half = Edit { percent: 50, ..Edit::default() }.apply(sample(400, 200));
        assert_eq!((half.width(), half.height()), (200, 100));
    }

    #[test]
    fn keeps_the_profile_and_only_wanted_metadata() {
        let t = TempDir::new();
        let mut icc = vec![0; 128];
        icc[16..20].copy_from_slice(b"RGB ");
        // One EXIF entry: orientation 6, turn right.
        let exif = b"II*\0\x08\0\0\0\x01\0\x12\x01\x03\0\x01\0\0\0\x06\0\0\0\0\0\0\0".to_vec();
        for format in ["jpg", "png", "webp"] {
            let image = sample(60, 40);
            let encoded = encode(&image, format, preset(Level::High, format)).unwrap();
            let source = Picture { image, icc: Some(icc.clone()), exif: Some(exif.clone()) };
            let path = t.path().join(format!("a.{format}"));
            let finished = source.finish(encoded.clone(), true);
            assert!((finished.len() - encoded.len()) as u64 <= source.extra_bytes(true), "{format}");
            std::fs::write(&path, finished).unwrap();
            let back = decode(&path, format).unwrap();
            assert_eq!((back.image.width(), back.image.height()), (40, 60), "{format} is turned");
            assert_eq!(back.icc.as_ref(), Some(&icc), "{format}");

            // Written again it must not be turned twice.
            std::fs::write(&path, back.finish(encoded.clone(), true)).unwrap();
            let again = decode(&path, format).unwrap();
            assert_eq!((again.image.width(), again.exif.is_some()), (60, true), "{format}");
            std::fs::write(&path, back.finish(encoded, false)).unwrap();
            assert!(decode(&path, format).unwrap().exif.is_none(), "{format}");
        }
    }

    #[test]
    fn draws_svg_without_reading_other_files() {
        let t = TempDir::new();
        let path = t.file(
            "a.svg",
            r##"<svg xmlns="http://www.w3.org/2000/svg" width="20" height="10">
                <rect width="10" height="10" fill="#f00"/><image href="/etc/hostname" width="5" height="5"/></svg>"##,
        );
        let image = decode(&path, "svg").unwrap().image.to_rgba8();
        assert_eq!(image.dimensions(), (2048, 1024));
        assert_eq!(image.get_pixel(500, 700).0, [255, 0, 0, 255]);
        assert_eq!(image.get_pixel(1500, 700).0[3], 0);
    }

    #[test]
    fn estimates_are_close() {
        let image = sample(1600, 1200);
        for level in [Level::High, Level::Medium, Level::Low] {
            let real = encode(&image, "jpg", preset(level, "jpg")).unwrap().len() as f64;
            let guess = estimate(&image, "jpg", preset(level, "jpg")).unwrap() as f64;
            assert!((0.4..2.5).contains(&(guess / real)), "{level:?}: {guess} for {real}");
        }
    }

    #[test]
    fn a_broken_file_is_unreadable() {
        let t = TempDir::new();
        let path = t.file("a.jpg", "not an image");
        assert!(matches!(decode(&path, "jpg"), Err(ImageError::Unreadable(_))));
    }

    #[test]
    fn reads_heic_and_avif_with_ffmpeg() {
        // tests/pictures/make.py: red, green / blue, white quarters; grid.heic is 2 x 2 tiles.
        let dir = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/pictures");
        for (name, format) in [("plain.heic", "heic"), ("grid.heic", "heic"), ("picture.avif", "avif")] {
            let path = dir.join(name);
            assert_eq!(size(&path, format).unwrap(), (128, 96), "{name}");
            let image = decode(&path, format).unwrap().image.to_rgb8();
            assert_eq!(image.dimensions(), (128, 96), "{name}");
            let corners = [(16, 12), (110, 12), (16, 84), (110, 84)];
            let want = [[220, 30, 30], [30, 200, 60], [30, 60, 220], [250, 250, 250]];
            for ((x, y), want) in corners.into_iter().zip(want) {
                let got = image.get_pixel(x, y).0;
                let close = got.iter().zip(want).all(|(&g, w)| (i32::from(g) - w).abs() < 24);
                assert!(close, "{name} at {x},{y}: {got:?}, not {want:?}");
            }
        }
        let t = TempDir::new();
        let broken = t.file("a.heic", "not a picture");
        assert!(matches!(decode(&broken, "heic"), Err(ImageError::Unreadable(_))));
    }
}
