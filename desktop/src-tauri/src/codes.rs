//! QR codes and barcodes: made and read with rxing, the Rust port of ZXing. The same rules as
//! core/codes/Codes.kt on Android (spec/CODES.md); the tests check the same contents.

use crate::{
    formats::Registry,
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    outputs::{self, Stop},
    picture, store,
};
use rxing::{
    common::HybridBinarizer, multi::GenericMultipleBarcodeReader, multi::MultipleBarcodeReader,
    BarcodeFormat, BinaryBitmap, DecodeHints, EncodeHints, Luma8LuminanceSource, MultiFormatWriter,
    MultiUseMultiFormatReader, Writer,
};
use serde::{Deserialize, Serialize};
use std::{
    collections::{BTreeMap, HashSet},
    fmt::Write as _,
    fs,
    path::{Path, PathBuf},
};

pub const QUIET_QR: u32 = 4;
pub const QUIET_BARS: u32 = 10;
/// Bars are this much of the code's width high.
pub const BAR_HEIGHT: f64 = 0.4;
pub const MAX_TEXT: usize = 80;
pub const MIN_CONTRAST: f64 = 3.0;
pub const MAX_HISTORY: usize = 200;

#[derive(Clone, Copy, Debug, PartialEq, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Format {
    Qr,
    Ean13,
    Ean8,
    Upca,
    Code128,
    Code39,
}

impl Format {
    fn bars(self) -> bool {
        self != Self::Qr
    }

    fn rxing(self) -> BarcodeFormat {
        match self {
            Self::Qr => BarcodeFormat::QR_CODE,
            Self::Ean13 => BarcodeFormat::EAN_13,
            Self::Ean8 => BarcodeFormat::EAN_8,
            Self::Upca => BarcodeFormat::UPC_A,
            Self::Code128 => BarcodeFormat::CODE_128,
            Self::Code39 => BarcodeFormat::CODE_39,
        }
    }

    fn id(self) -> &'static str {
        match self {
            Self::Qr => "qr",
            Self::Ean13 => "ean13",
            Self::Ean8 => "ean8",
            Self::Upca => "upca",
            Self::Code128 => "code128",
            Self::Code39 => "code39",
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
pub enum Ecc {
    L,
    M,
    Q,
    H,
}

/// Why a text cannot be a code: `code` names the sentence, `detail` fills it in.
#[derive(Debug, PartialEq)]
pub struct Problem {
    pub code: &'static str,
    pub detail: String,
}

fn problem(code: &'static str, detail: impl Into<String>) -> Problem {
    Problem { code, detail: detail.into() }
}

/// A code as modules, with the quiet zone.
pub struct Modules {
    pub width: u32,
    pub height: u32,
    dark: Vec<bool>,
}

impl Modules {
    pub fn get(&self, x: u32, y: u32) -> bool {
        self.dark[(y * self.width + x) as usize]
    }
}

// --- Check digits -------------------------------------------------------------------

/// The check digit of EAN-13, EAN-8 and UPC-A for the digits before it.
pub fn check_digit(digits: &str) -> u32 {
    // From the right, the digit next to the check digit counts three times, then one, then three…
    let sum: u32 = digits
        .bytes()
        .rev()
        .enumerate()
        .map(|(i, b)| u32::from(b - b'0') * if i % 2 == 0 { 3 } else { 1 })
        .sum();
    (10 - sum % 10) % 10
}

const CODE39_CHARS: &str = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ -.$/+%";

/// The content that goes into the code: a check digit is added when it is missing and checked
/// when it is there.
pub fn prepare(text: &str, format: Format) -> Result<String, Problem> {
    if text.is_empty() {
        return Err(problem("empty", ""));
    }
    let length = match format {
        Format::Ean13 => 12,
        Format::Ean8 => 7,
        Format::Upca => 11,
        _ => 0,
    };
    if length > 0 {
        if !text.bytes().all(|b| b.is_ascii_digit()) {
            return Err(problem("digits", ""));
        }
        if text.len() != length && text.len() != length + 1 {
            return Err(problem("length", length.to_string()));
        }
        let check = check_digit(&text[..length]);
        if text.len() == length {
            return Ok(format!("{text}{check}"));
        }
        if u32::from(text.as_bytes()[length] - b'0') != check {
            return Err(problem("check", check.to_string()));
        }
        return Ok(text.to_string());
    }
    match format {
        Format::Code128 | Format::Code39 => {
            if text.chars().count() > MAX_TEXT {
                return Err(problem("too_long", MAX_TEXT.to_string()));
            }
            let bad = |c: char| {
                if format == Format::Code128 {
                    !(' '..='~').contains(&c)
                } else {
                    !CODE39_CHARS.contains(c)
                }
            };
            if let Some(c) = text.chars().find(|&c| bad(c)) {
                return Err(problem("chars", c.to_string()));
            }
        }
        _ if text.len() > 2000 => return Err(problem("too_long", "2000")),
        _ => {}
    }
    Ok(text.to_string())
}

// --- Making -------------------------------------------------------------------------

pub fn modules(content: &str, format: Format, ecc: Ecc) -> Result<Modules, Problem> {
    let text = prepare(content, format)?;
    let mut hints = EncodeHints {
        Margin: Some(if format.bars() { QUIET_BARS } else { QUIET_QR }.to_string()),
        ..EncodeHints::default()
    };
    if format == Format::Qr {
        hints.ErrorCorrection = Some(format!("{ecc:?}"));
        hints.CharacterSet = Some("UTF-8".into());
    }
    let matrix = MultiFormatWriter
        .encode_with_hints(&text, &format.rxing(), 0, i32::from(format.bars()), &hints)
        .map_err(|e| problem("too_long", e.to_string()))?;
    // rxing's barcode writers keep their own quiet zone whatever the hint says: the code is cut
    // to its dark modules, and the quiet zone is added here.
    let (mw, mh) = (matrix.width(), if format.bars() { 1 } else { matrix.height() });
    let (mut x0, mut y0, mut x1, mut y1) = (mw, mh, 0, 0);
    for y in 0..mh {
        for x in 0..mw {
            if matrix.get(x, y) {
                (x0, y0, x1, y1) = (x0.min(x), y0.min(y), x1.max(x + 1), y1.max(y + 1));
            }
        }
    }
    if x0 >= x1 {
        return Err(problem("too_long", "empty code"));
    }
    let quiet = if format.bars() { QUIET_BARS } else { QUIET_QR };
    let w = x1 - x0 + 2 * quiet;
    let h =
        if format.bars() { ((f64::from(w) * BAR_HEIGHT).round() as u32).max(1) } else { y1 - y0 + 2 * quiet };
    let dark = (0..w * h)
        .map(|p| {
            let (x, y) = (p % w, p / w);
            let row = if format.bars() { y0 } else { y + y0 };
            x >= quiet && x < w - quiet && (format.bars() || (y >= quiet && y < h - quiet)) && {
                let (mx, my) = (x - quiet + x0, if format.bars() { row } else { row - quiet });
                matrix.get(mx, my)
            }
        })
        .collect();
    Ok(Modules { width: w, height: h, dark })
}

/// Whole pixels for each module, so that the image is at most `size` wide.
pub fn scale(modules: &Modules, size: u32) -> u32 {
    (size / modules.width).max(1)
}

pub type Rgb = [u8; 3];

pub fn png(modules: &Modules, size: u32, dark: Rgb, light: Rgb) -> Result<Vec<u8>, Stop> {
    let s = scale(modules, size);
    let image = image::RgbImage::from_fn(modules.width * s, modules.height * s, |x, y| {
        image::Rgb(if modules.get(x / s, y / s) { dark } else { light })
    });
    let mut out = Vec::new();
    image::DynamicImage::ImageRgb8(image)
        .write_to(&mut std::io::Cursor::new(&mut out), image::ImageFormat::Png)
        .map_err(|e| Stop::Problem("failed", e.to_string()))?;
    Ok(out)
}

fn hex(c: Rgb) -> String {
    format!("#{:02X}{:02X}{:02X}", c[0], c[1], c[2])
}

/// Each row's dark modules side by side, as (x, y, width).
fn runs(modules: &Modules) -> Vec<(u32, u32, u32)> {
    let mut out = Vec::new();
    for y in 0..modules.height {
        let mut x = 0;
        while x < modules.width {
            if !modules.get(x, y) {
                x += 1;
                continue;
            }
            let start = x;
            while x < modules.width && modules.get(x, y) {
                x += 1;
            }
            out.push((start, y, x - start));
        }
    }
    out
}

/// The code as SVG, `size` pixels wide, as Codes.svg on Android.
pub fn svg(modules: &Modules, size: u32, dark: Rgb, light: Rgb) -> String {
    let height = (f64::from(modules.height) * f64::from(size) / f64::from(modules.width)).round() as u32;
    let (w, h) = (modules.width, modules.height);
    let mut out = String::from("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
    let _ = writeln!(out, "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"{size}\" height=\"{height}\" viewBox=\"0 0 {w} {h}\" shape-rendering=\"crispEdges\">");
    let _ = writeln!(out, "<rect width=\"{w}\" height=\"{h}\" fill=\"{}\"/>", hex(light));
    let _ = write!(out, "<path fill=\"{}\" d=\"", hex(dark));
    for (x, y, run) in runs(modules) {
        let _ = write!(out, "M{x} {y}h{run}v1h-{run}z");
    }
    out.push_str("\"/>\n</svg>\n");
    out
}

/// A number as Codes.pdf writes it: at most three decimals, without trailing zeros.
fn num(v: f64) -> String {
    let s = format!("{v:.3}");
    let s = s.trim_end_matches('0').trim_end_matches('.');
    if s == "-0" {
        "0".into()
    } else {
        s.into()
    }
}

/// The code as a one-page PDF, `size` pixels at 300 dpi wide, drawn with rectangles.
pub fn pdf(modules: &Modules, size: u32, dark: Rgb, light: Rgb) -> Vec<u8> {
    let unit = f64::from(size) * 72.0 / 300.0 / f64::from(modules.width);
    let (pw, ph) = (f64::from(modules.width) * unit, f64::from(modules.height) * unit);
    let rgb = |c: Rgb| c.iter().map(|&v| num(f64::from(v) / 255.0)).collect::<Vec<_>>().join(" ");
    let mut draw = format!("{} rg 0 0 {} {} re f\n{} rg\n", rgb(light), num(pw), num(ph), rgb(dark));
    for (x, y, run) in runs(modules) {
        let _ = writeln!(
            draw,
            "{} {} {} {} re",
            num(f64::from(x) * unit),
            num(ph - f64::from(y + 1) * unit),
            num(f64::from(run) * unit),
            num(unit)
        );
    }
    draw.push_str("f\n");
    let objects = [
        "<< /Type /Catalog /Pages 2 0 R >>".to_string(),
        "<< /Type /Pages /Kids [3 0 R] /Count 1 >>".to_string(),
        format!(
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 {} {}] /Contents 4 0 R /Resources << >> >>",
            num(pw),
            num(ph)
        ),
    ];
    let mut out = b"%PDF-1.4\n".to_vec();
    let mut offsets = Vec::new();
    for (i, body) in objects.iter().enumerate() {
        offsets.push(out.len());
        out.extend(format!("{} 0 obj\n{body}\nendobj\n", i + 1).bytes());
    }
    offsets.push(out.len());
    out.extend(format!("4 0 obj\n<< /Length {} >>\nstream\n", draw.len()).bytes());
    out.extend(draw.bytes());
    out.extend(b"\nendstream\nendobj\n");
    let xref = out.len();
    out.extend(b"xref\n0 5\n0000000000 65535 f \n");
    for offset in offsets {
        out.extend(format!("{offset:010} 00000 n \n").bytes());
    }
    out.extend(format!("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n").bytes());
    out
}

// --- Colours ------------------------------------------------------------------------

fn luminance(c: Rgb) -> f64 {
    let channel = |v: u8| {
        let s = f64::from(v) / 255.0;
        if s <= 0.03928 {
            s / 12.92
        } else {
            ((s + 0.055) / 1.055).powf(2.4)
        }
    };
    0.2126 * channel(c[0]) + 0.7152 * channel(c[1]) + 0.0722 * channel(c[2])
}

/// The contrast of two colours as WCAG counts it: 1 to 21.
pub fn contrast(a: Rgb, b: Rgb) -> f64 {
    let (la, lb) = (luminance(a), luminance(b));
    (la.max(lb) + 0.05) / (la.min(lb) + 0.05)
}

/// Readers expect dark modules on a light ground, with enough difference between them.
pub fn hard_to_scan(dark: Rgb, light: Rgb) -> bool {
    contrast(dark, light) < MIN_CONTRAST || luminance(dark) > luminance(light)
}

/// "#1b3a6b" → [0x1b, 0x3a, 0x6b].
pub fn parse_colour(text: &str) -> Option<Rgb> {
    let hex = text.strip_prefix('#')?;
    if hex.len() != 6 {
        return None;
    }
    let v = u32::from_str_radix(hex, 16).ok()?;
    Some([(v >> 16) as u8, (v >> 8) as u8, v as u8])
}

// --- Lists --------------------------------------------------------------------------

/// One CSV line: commas, and quotes around a field that has them ("" is a quote).
pub fn csv_fields(line: &str) -> Vec<String> {
    let (mut out, mut field, mut quoted) = (Vec::new(), String::new(), false);
    let mut chars = line.chars().peekable();
    while let Some(c) = chars.next() {
        if quoted {
            match c {
                '"' if chars.peek() == Some(&'"') => {
                    field.push('"');
                    chars.next();
                }
                '"' => quoted = false,
                _ => field.push(c),
            }
        } else {
            match c {
                '"' => quoted = true,
                ',' => out.push(std::mem::take(&mut field)),
                _ => field.push(c),
            }
        }
    }
    out.push(field);
    out
}

/// The codes of a list as (name, content), as Codes.list on Android.
pub fn list(text: &str, csv: bool) -> Vec<(String, String)> {
    let lines: Vec<&str> = text.lines().filter(|l| !l.trim().is_empty()).collect();
    if !csv {
        return lines.iter().map(|l| (String::new(), l.trim().to_string())).collect();
    }
    let rows: Vec<Vec<String>> = lines.iter().map(|l| csv_fields(l)).collect();
    let header = rows.first().is_some_and(|r| {
        r.iter().map(|f| f.trim().to_lowercase()).collect::<Vec<_>>() == ["name", "content"]
    });
    rows.into_iter()
        .skip(usize::from(header))
        .map(|r| {
            if r.len() >= 2 {
                (r[0].trim().to_string(), r[1..].join(",").trim().to_string())
            } else {
                (String::new(), r[0].trim().to_string())
            }
        })
        .collect()
}

/// A file name for a code: `name`, or else the start of `content`.
pub fn file_name(name: &str, content: &str) -> String {
    let base = if name.trim().is_empty() { content } else { name };
    let cleaned: String =
        base.chars().map(|c| if "\\/:*?\"<>|".contains(c) || c.is_control() { ' ' } else { c }).collect();
    let joined = cleaned.split_whitespace().collect::<Vec<_>>().join(" ");
    let joined =
        joined.strip_prefix("https ").or_else(|| joined.strip_prefix("http ")).unwrap_or(&joined).trim();
    let short: String = joined.chars().take(40).collect();
    let short = short.trim().trim_end_matches('.').to_string();
    if short.is_empty() {
        "code".into()
    } else {
        short
    }
}

// --- Reading ------------------------------------------------------------------------

#[derive(Clone, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
pub struct Found {
    pub format: String,
    pub text: String,
}

fn format_id(format: &BarcodeFormat) -> Option<&'static str> {
    Some(match format {
        BarcodeFormat::QR_CODE => "qr",
        BarcodeFormat::EAN_13 => "ean13",
        BarcodeFormat::EAN_8 => "ean8",
        BarcodeFormat::UPC_A => "upca",
        BarcodeFormat::UPC_E => "upce",
        BarcodeFormat::CODE_128 => "code128",
        BarcodeFormat::CODE_39 => "code39",
        BarcodeFormat::CODE_93 => "code93",
        BarcodeFormat::ITF => "itf",
        BarcodeFormat::CODABAR => "codabar",
        BarcodeFormat::DATA_MATRIX => "datamatrix",
        BarcodeFormat::PDF_417 => "pdf417",
        BarcodeFormat::AZTEC => "aztec",
        _ => return None,
    })
}

/// Every code in a picture of grey values, each once.
pub fn read(grey: Vec<u8>, width: u32, height: u32) -> Vec<Found> {
    if width == 0 || height == 0 {
        return Vec::new();
    }
    let formats: HashSet<BarcodeFormat> = [
        BarcodeFormat::QR_CODE,
        BarcodeFormat::EAN_13,
        BarcodeFormat::EAN_8,
        BarcodeFormat::UPC_A,
        BarcodeFormat::UPC_E,
        BarcodeFormat::CODE_128,
        BarcodeFormat::CODE_39,
        BarcodeFormat::CODE_93,
        BarcodeFormat::ITF,
        BarcodeFormat::CODABAR,
        BarcodeFormat::DATA_MATRIX,
        BarcodeFormat::PDF_417,
        BarcodeFormat::AZTEC,
    ]
    .into();
    let hints = DecodeHints {
        TryHarder: Some(true),
        PossibleFormats: Some(formats),
        CharacterSet: Some("UTF-8".into()),
        ..DecodeHints::default()
    };
    let Ok(source) = Luma8LuminanceSource::new(grey, width, height) else { return Vec::new() };
    let mut reader = GenericMultipleBarcodeReader::new(MultiUseMultiFormatReader::default());
    let results =
        reader.decode_multiple_with_hints(&mut BinaryBitmap::new(HybridBinarizer::new(source)), &hints);
    let mut found: Vec<Found> = Vec::new();
    for r in results.unwrap_or_default() {
        if let Some(format) = format_id(r.getBarcodeFormat()) {
            let item = Found { format: format.into(), text: r.getText().to_string() };
            if !found.contains(&item) {
                found.push(item);
            }
        }
    }
    found
}

/// The codes in a picture file.
pub fn read_file(path: &Path) -> Result<Vec<Found>, Stop> {
    let name = outputs::file_name(path);
    let format =
        Registry::get().format_of(&name).filter(|f| f.kind == "image").ok_or(Stop::code("not_an_image"))?;
    let image = outputs::guarded("unreadable", || Ok(picture::decode(path, &format.id)?.image))?;
    // Large photos are read faster, and as well, a little smaller.
    let image = if image.width().max(image.height()) > 2400 { image.thumbnail(2400, 2400) } else { image };
    let grey = image.to_luma8();
    let (w, h) = grey.dimensions();
    outputs::guarded("failed", || Ok(read(grey.into_raw(), w, h)))
}

// --- History ------------------------------------------------------------------------

#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
pub struct Scanned {
    pub format: String,
    pub text: String,
    pub time: u64,
}

pub fn history_file(data: &Path) -> PathBuf {
    data.join("codes.json")
}

pub fn history(data: &Path) -> Vec<Scanned> {
    store::read(&history_file(data))
}

/// Adds `found` at the top; a code read again moves up instead of showing twice.
pub fn remember(data: &Path, found: &[Found]) {
    if found.is_empty() {
        return;
    }
    let time = store::now_ms();
    let mut items: Vec<Scanned> =
        found.iter().map(|f| Scanned { format: f.format.clone(), text: f.text.clone(), time }).collect();
    items.extend(
        history(data)
            .into_iter()
            .filter(|old| !found.iter().any(|f| f.format == old.format && f.text == old.text)),
    );
    items.truncate(MAX_HISTORY);
    let _ = store::write(&history_file(data), &items);
}

// --- Making many --------------------------------------------------------------------

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum FileType {
    Png,
    Svg,
    Pdf,
}

impl FileType {
    fn extension(self) -> &'static str {
        match self {
            Self::Png => "png",
            Self::Svg => "svg",
            Self::Pdf => "pdf",
        }
    }
}

#[derive(Clone, Debug, Deserialize)]
pub struct Style {
    pub format: Format,
    pub ecc: Ecc,
    pub size: u32,
    pub dark: String,
    pub light: String,
    pub file: FileType,
}

impl Style {
    pub fn colours(&self) -> (Rgb, Rgb) {
        (parse_colour(&self.dark).unwrap_or([0, 0, 0]), parse_colour(&self.light).unwrap_or([255, 255, 255]))
    }
}

/// The file of one code.
pub fn encode(content: &str, style: &Style) -> Result<Vec<u8>, Stop> {
    let m =
        modules(content, style.format, style.ecc).map_err(|p| Stop::Problem(code_error(p.code), p.detail))?;
    let (dark, light) = style.colours();
    let size = style.size.clamp(64, 4096);
    Ok(match style.file {
        FileType::Png => png(&m, size, dark, light)?,
        FileType::Svg => svg(&m, size, dark, light).into_bytes(),
        FileType::Pdf => pdf(&m, size, dark, light),
    })
}

fn code_error(code: &str) -> &'static str {
    match code {
        "empty" => "code_empty",
        "digits" => "code_digits",
        "length" => "code_length",
        "check" => "code_check",
        "chars" => "code_chars",
        _ => "code_too_long",
    }
}

/// Codes as (name, content) → one file each in `folder`.
pub struct CodesTask {
    pub codes: Vec<(String, String)>,
    pub folder: PathBuf,
    pub style: Style,
}

impl Task for CodesTask {
    fn kind(&self) -> &'static str {
        "codes"
    }

    fn inputs(&self) -> Vec<PathBuf> {
        Vec::new()
    }

    fn options(&self) -> BTreeMap<String, String> {
        BTreeMap::from([
            ("count".into(), self.codes.len().to_string()),
            ("format".into(), self.style.format.id().into()),
            ("file".into(), self.style.file.extension().into()),
        ])
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let count = self.codes.len();
        // `outputs::create` puts a file next to the path it gets.
        let beside = self.folder.join("code");
        for (index, (name, content)) in self.codes.iter().enumerate() {
            ctx.check_cancelled()?;
            let file = format!("{}.{}", file_name(name, content), self.style.file.extension());
            ctx.report(Progress {
                file_index: index,
                file_count: count,
                file_name: file.clone(),
                overall: index as f64 / count as f64,
            });
            let label =
                if name.trim().is_empty() { content.chars().take(40).collect() } else { name.clone() };
            match encode(content, &self.style).and_then(|bytes| outputs::save(&beside, &file, &bytes)) {
                Ok(path) => result.outputs.push(path),
                Err(Stop::Problem(code, detail)) => result.errors.push(JobError::new(label, code, detail)),
                Err(Stop::Cancelled) => return Err(Cancelled),
            }
        }
        Ok(result)
    }
}

/// Removes the history of scanned codes ("Clear all FileKit data").
pub fn forget(data: &Path) {
    let _ = fs::remove_file(history_file(data));
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::process::Command;

    /// What zbarimg (ZBar, a reader that shares no code with ZXing) reads, or None without it.
    fn zbar(file: &Path) -> Option<Vec<String>> {
        let out = Command::new("zbarimg")
            .args(["--quiet", "--raw", "-Sdisable", "-Sqrcode.enable", "-Sean13.enable", "-Sean8.enable"])
            .args(["-Supca.enable", "-Scode128.enable", "-Scode39.enable"])
            .arg(file)
            .output();
        match out {
            Ok(out) => Some(
                String::from_utf8_lossy(&out.stdout)
                    .lines()
                    .filter(|l| !l.is_empty())
                    .map(String::from)
                    .collect(),
            ),
            Err(_) if std::env::var_os("FILEKIT_NEEDS_ZBAR").is_some() => panic!("zbarimg is needed"),
            Err(_) => None,
        }
    }

    const BLACK: Rgb = [0, 0, 0];
    const WHITE: Rgb = [255, 255, 255];

    /// As SAMPLES in Checks.kt: (format, what is typed, what the code holds).
    const SAMPLES: [(Format, &str, &str); 6] = [
        (Format::Qr, "FileKit — offline, Ünïcode ✓", "FileKit — offline, Ünïcode ✓"),
        (Format::Ean13, "590123412345", "5901234123457"),
        (Format::Ean8, "9638507", "96385074"),
        (Format::Upca, "03600029145", "036000291452"),
        (Format::Code128, "FileKit-128 x/y", "FileKit-128 x/y"),
        (Format::Code39, "FILEKIT-39", "FILEKIT-39"),
    ];

    fn grey(m: &Modules, s: u32) -> (Vec<u8>, u32, u32) {
        let (w, h) = (m.width * s, m.height * s);
        ((0..w * h).map(|p| if m.get(p % w / s, p / w / s) { 0 } else { 255 }).collect(), w, h)
    }

    #[test]
    fn check_digits() {
        assert_eq!(check_digit("590123412345"), 7);
        assert_eq!(check_digit("9638507"), 4);
        assert_eq!(check_digit("03600029145"), 2);
        assert_eq!(check_digit("400638133393"), 1);
    }

    #[test]
    fn wrong_input_is_explained() {
        let p = |text: &str, format| {
            prepare(text, format).err().map(|p| format!("{} {}", p.code, p.detail).trim().to_string())
        };
        assert_eq!(p("12345", Format::Ean13).as_deref(), Some("length 12"));
        assert_eq!(p("5901234123458", Format::Ean13).as_deref(), Some("check 7"));
        assert_eq!(p("59012341234a", Format::Ean13).as_deref(), Some("digits"));
        assert_eq!(p("filekit", Format::Code39).as_deref(), Some("chars f"));
        assert_eq!(p("café", Format::Code128).as_deref(), Some("chars é"));
        assert_eq!(p("", Format::Qr).as_deref(), Some("empty"));
        assert_eq!(p(&"x".repeat(81), Format::Code128).as_deref(), Some("too_long 80"));
        assert_eq!(p("5901234123457", Format::Ean13), None);
    }

    #[test]
    fn made_codes_are_read_back_by_rxing_and_by_zbar() {
        let dir = store::testing::TempDir::new();
        for (format, typed, held) in SAMPLES {
            let m = modules(typed, format, Ecc::Q).unwrap();
            let (g, w, h) = grey(&m, 4);
            assert_eq!(
                read(g, w, h),
                vec![Found { format: format.id().into(), text: held.into() }],
                "{format:?}"
            );
            let file = dir.path().join(format!("{}.png", format.id()));
            fs::write(&file, png(&m, m.width * 4, BLACK, WHITE).unwrap()).unwrap();
            if let Some(read) = zbar(&file) {
                // ZBar reports UPC-A as EAN-13 with a 0 in front.
                let read: Vec<String> = read
                    .into_iter()
                    .map(|t| if format == Format::Upca { t.trim_start_matches('0').into() } else { t })
                    .collect();
                let want = if format == Format::Upca { held.trim_start_matches('0') } else { held };
                assert_eq!(read, vec![want.to_string()], "{format:?}");
            }
        }
    }

    #[test]
    fn two_codes_in_one_picture_are_both_found() {
        let (a, b) = (
            modules("first", Format::Qr, Ecc::M).unwrap(),
            modules("590123412345", Format::Ean13, Ecc::M).unwrap(),
        );
        let s = 4;
        let (w, h) = ((a.width + b.width) * s, a.height.max(b.height) * s);
        let g: Vec<u8> = (0..w * h)
            .map(|p| {
                let (x, y) = (p % w / s, p / w / s);
                let dark = if x < a.width {
                    y < a.height && a.get(x, y)
                } else {
                    y < b.height && b.get(x - a.width, y)
                };
                if dark {
                    0
                } else {
                    255
                }
            })
            .collect();
        let found: HashSet<Found> = read(g, w, h).into_iter().collect();
        let want: HashSet<Found> = [
            Found { format: "qr".into(), text: "first".into() },
            Found { format: "ean13".into(), text: "5901234123457".into() },
        ]
        .into();
        assert_eq!(found, want);
    }

    #[test]
    fn svg_and_pdf_are_the_same_as_on_android() {
        let m = modules("590123412345", Format::Ean13, Ecc::M).unwrap();
        let svg = svg(&m, 600, [0x1b, 0x3a, 0x6b], [0xff, 0xf6, 0xc2]);
        assert!(svg.starts_with("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"600\""));
        assert!(
            svg.contains("fill=\"#FFF6C2\"") && svg.contains("<path fill=\"#1B3A6B\" d=\"M10 0h1v1h-1z"),
            "{svg}"
        );
        let pdf = pdf(&m, 600, BLACK, WHITE);
        let doc = lopdf::Document::load_mem(&pdf).unwrap();
        assert_eq!(doc.get_pages().len(), 1);
        assert_eq!(num(144.0), "144");
        assert_eq!(num(1.5), "1.5");
        assert_eq!(num(0.0004), "0");
    }

    #[test]
    fn lists_and_names() {
        assert_eq!(
            list("a\n\n b \r\nc", false),
            vec![(String::new(), "a".into()), (String::new(), "b".into()), (String::new(), "c".into())]
        );
        assert_eq!(
            list("name,content\nShop,\"https://x.id/?a=1,2\"\n\"Say \"\"hi\"\"\",hello, world\nlonely", true),
            vec![
                ("Shop".into(), "https://x.id/?a=1,2".into()),
                ("Say \"hi\"".into(), "hello, world".into()),
                (String::new(), "lonely".into())
            ]
        );
        assert_eq!(file_name("", "https://example.com/a?b"), "example.com a b");
        assert_eq!(file_name("Shop: 1/2", "x"), "Shop 1 2");
        assert_eq!(file_name("", "///"), "code");
    }

    #[test]
    fn colours_that_are_hard_to_scan() {
        assert_eq!(contrast(BLACK, WHITE).round(), 21.0);
        assert!(!hard_to_scan(BLACK, WHITE));
        assert!(hard_to_scan([0xfe, 0xd0, 0x01], WHITE));
        assert!(hard_to_scan(WHITE, BLACK));
        assert!(!hard_to_scan([0x1b, 0x3a, 0x6b], [0xff, 0xf6, 0xc2]));
        assert_eq!(parse_colour("#1b3a6b"), Some([0x1b, 0x3a, 0x6b]));
        assert_eq!(parse_colour("red"), None);
    }

    #[test]
    fn history_keeps_each_code_once_newest_first() {
        let dir = store::testing::TempDir::new();
        let a = Found { format: "qr".into(), text: "a".into() };
        let b = Found { format: "ean13".into(), text: "5901234123457".into() };
        remember(dir.path(), std::slice::from_ref(&a));
        remember(dir.path(), std::slice::from_ref(&b));
        remember(dir.path(), std::slice::from_ref(&a));
        let texts: Vec<String> = history(dir.path()).into_iter().map(|s| s.text).collect();
        assert_eq!(texts, ["a", "5901234123457"]);
        forget(dir.path());
        assert!(history(dir.path()).is_empty());
    }

    #[test]
    fn a_list_becomes_files_and_wrong_lines_are_named() {
        let dir = store::testing::TempDir::new();
        let work = dir.dir("work");
        let mut task = CodesTask {
            codes: list("590123412345\n5901234123458\nShop,96385074", true),
            folder: dir.path().to_path_buf(),
            style: Style {
                format: Format::Ean13,
                ecc: Ecc::M,
                size: 600,
                dark: "#000000".into(),
                light: "#ffffff".into(),
                file: FileType::Png,
            },
        };
        let cancelled = std::sync::atomic::AtomicBool::new(false);
        let report = |_: Progress| {};
        let result = task.run(&JobContext::for_test(&work, &cancelled, &report)).unwrap();
        assert_eq!(result.outputs, vec![dir.path().join("590123412345.png")]);
        assert_eq!(result.errors.len(), 2);
        assert_eq!((result.errors[0].code.as_str(), result.errors[0].detail.as_str()), ("code_check", "7"));
        assert_eq!(result.errors[1].code, "code_length"); // EAN-13 wants 12 or 13 digits
        assert_eq!(result.errors[1].file, "Shop");
        let found = read_file(&result.outputs[0]).unwrap();
        assert_eq!(found, vec![Found { format: "ean13".into(), text: "5901234123457".into() }]);
    }
}
