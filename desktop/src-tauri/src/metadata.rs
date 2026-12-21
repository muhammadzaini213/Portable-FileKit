//! What a file gives away about its maker: author, camera, place, tags and cover art. Shows it,
//! and writes a clean copy. Pictures, sound and video are copied as they are, not encoded again.

use crate::{
    formats::Registry,
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    media::{self, Made},
    outputs::{self, Stop},
    pdf,
};
use flate2::Crc;
use image::metadata::Orientation;
use serde::Serialize;
use std::{
    collections::BTreeMap,
    fs,
    io::{self, Read, Seek},
    path::{Path, PathBuf},
};

/// One piece of metadata; `key` picks the label that the user sees.
#[derive(Clone, Debug, PartialEq, Serialize)]
pub struct Found {
    pub key: &'static str,
    pub value: String,
}

/// How a format is cleaned.
#[derive(Clone, Copy, Debug, PartialEq)]
enum How {
    Pdf,
    Jpeg,
    Png,
    Webp,
    /// Sound with tags only before and after it: MP3, and AAC that is not in an MP4.
    Mp3,
    /// The name of ffmpeg for the format, and whether it is a video.
    Media(&'static str, bool),
}

impl How {
    fn of(name: &str) -> Option<Self> {
        let raw_aac = name.to_ascii_lowercase().ends_with(".aac");
        Some(match Registry::get().format_of(name)?.id.as_str() {
            "pdf" => Self::Pdf,
            "jpg" => Self::Jpeg,
            "png" => Self::Png,
            "webp" => Self::Webp,
            "mp3" => Self::Mp3,
            "aac" if raw_aac => Self::Mp3,
            "aac" => Self::Media("ipod", false),
            "ogg" => Self::Media("ogg", false),
            "opus" => Self::Media("opus", false),
            "flac" => Self::Media("flac", false),
            "wav" => Self::Media("wav", false),
            "mp4" => Self::Media("mp4", true),
            "mov" => Self::Media("mov", true),
            "3gp" => Self::Media("3gp", true),
            "mkv" => Self::Media("matroska", true),
            "webm" => Self::Media("webm", true),
            _ => return None,
        })
    }
}

pub fn supported(path: &Path) -> bool {
    path.is_file() && How::of(&outputs::file_name(path)).is_some()
}

// --- Show ---------------------------------------------------------------------------

/// Everything that `MetadataTask` would remove.
pub fn inspect(path: &Path) -> Result<Vec<Found>, Stop> {
    let how = How::of(&outputs::file_name(path)).ok_or(Stop::code("metadata_unsupported"))?;
    let mut found = outputs::guarded("unreadable", || match how {
        How::Pdf => in_pdf(path),
        How::Jpeg => in_jpeg(&fs::read(path)?).ok_or(Stop::code("unreadable")),
        How::Png => in_png(&fs::read(path)?).ok_or(Stop::code("unreadable")),
        How::Webp => in_webp(&fs::read(path)?).ok_or(Stop::code("unreadable")),
        How::Media("ipod" | "mp4" | "mov" | "3gp", _) => {
            let mut found = in_media(media::tags(path)?);
            found.extend(in_3gp(path)?);
            Ok(found)
        }
        How::Mp3 | How::Media(..) => Ok(in_media(media::tags(path)?)),
    })?;
    let mut seen = Vec::new();
    found.retain_mut(|f| {
        f.value = tidy(&f.value);
        let new = !seen.contains(f);
        seen.push(f.clone());
        new
    });
    Ok(found)
}

/// One line that fits a dialog.
fn tidy(text: &str) -> String {
    let words: Vec<&str> = text.split(|c: char| c.is_whitespace() || c.is_control()).collect();
    let line = words.into_iter().filter(|w| !w.is_empty()).collect::<Vec<_>>().join(" ");
    match line.char_indices().nth(120) {
        Some((end, _)) => format!("{}…", &line[..end]),
        None => line,
    }
}

fn add(found: &mut Vec<Found>, key: &'static str, value: impl Into<String>) {
    let value = value.into();
    if !value.trim().is_empty() {
        found.push(Found { key, value });
    }
}

/// Something that is there, but has no text to show.
fn mark(found: &mut Vec<Found>, key: &'static str) {
    found.push(Found { key, value: String::new() });
}

fn in_pdf(path: &Path) -> Result<Vec<Found>, Stop> {
    let (texts, xmp) = pdf::info(&pdf::load(path)?);
    let mut found = Vec::new();
    for (key, text) in texts {
        match key.as_str() {
            "Title" => add(&mut found, "title", text),
            "Author" => add(&mut found, "author", text),
            "Subject" => add(&mut found, "subject", text),
            "Keywords" => add(&mut found, "keywords", text),
            "Creator" => add(&mut found, "creator", text),
            "Producer" => add(&mut found, "producer", text),
            "CreationDate" => add(&mut found, "created", pdf_date(&text)),
            "ModDate" => add(&mut found, "modified", pdf_date(&text)),
            _ => add(&mut found, "other", format!("{key}: {text}")),
        }
    }
    if xmp {
        mark(&mut found, "xmp");
    }
    Ok(found)
}

/// "D:20241231235959+07'00'" as "2024-12-31 23:59".
fn pdf_date(text: &str) -> String {
    let digits: String = text.trim_start_matches("D:").chars().take_while(char::is_ascii_digit).collect();
    if digits.len() < 8 {
        return text.into();
    }
    let day = format!("{}-{}-{}", &digits[..4], &digits[4..6], &digits[6..8]);
    if digits.len() < 12 {
        return day;
    }
    format!("{day} {}:{}", &digits[8..10], &digits[10..12])
}

/// The texts of the 3GPP standard, which ffmpeg does not show: in "udta" inside "moov".
fn in_3gp(path: &Path) -> io::Result<Vec<Found>> {
    const MAX_HEADER: u64 = 64 << 20;
    let mut file = fs::File::open(path)?;
    let mut moov = Vec::new();
    let mut start = [0; 8];
    while file.read_exact(&mut start).is_ok() {
        let [a, b, c, d, kind @ ..] = start;
        let length = match u32::from_be_bytes([a, b, c, d]) {
            0 => u64::MAX, // up to the end
            1 => {
                let mut long = [0; 8];
                file.read_exact(&mut long)?;
                u64::from_be_bytes(long).saturating_sub(16)
            }
            short => u64::from(short).saturating_sub(8),
        };
        if kind == *b"moov" {
            (&mut file).take(length.min(MAX_HEADER)).read_to_end(&mut moov)?;
            break;
        }
        let Ok(length) = i64::try_from(length) else { break };
        file.seek(io::SeekFrom::Current(length))?;
    }
    let mut found = Vec::new();
    for (_, texts) in boxes(&moov).into_iter().filter(|(kind, _)| *kind == b"udta") {
        for (kind, body) in boxes(texts) {
            let key = match kind {
                b"titl" => "title",
                b"auth" => "author",
                b"perf" => "artist",
                b"albm" => "album",
                b"gnre" => "genre",
                b"dscp" => "comment",
                b"cprt" => "copyright",
                _ => continue,
            };
            // Four zeros and the language come first.
            if let Some(([0, 0, 0, 0, _, _], text)) = body.split_first_chunk::<6>() {
                let wide = text.strip_prefix(b"\xFE\xFF").map(|text| {
                    let units = text.as_chunks::<2>().0.iter().map(|c| u16::from_be_bytes(*c));
                    String::from_utf16_lossy(&units.take_while(|c| *c != 0).collect::<Vec<_>>())
                });
                add(&mut found, key, wide.unwrap_or_else(|| string(text)));
            }
        }
    }
    Ok(found)
}

/// The parts of an MP4 box: a length that counts itself, a name, and the content.
fn boxes(mut bytes: &[u8]) -> Vec<(&[u8], &[u8])> {
    let mut found = Vec::new();
    while let Some((length, rest)) = bytes.split_first_chunk::<4>() {
        let length = u32::from_be_bytes(*length) as usize;
        let Some(content) = length.checked_sub(4).and_then(|end| rest.get(..end)) else { break };
        let Some((kind, body)) = content.split_at_checked(4) else { break };
        found.push((kind, body));
        bytes = &rest[content.len()..];
    }
    found
}

fn in_media(tags: media::Tags) -> Vec<Found> {
    let mut found = Vec::new();
    let mut camera = Vec::new();
    for (name, value) in tags.texts {
        let name = name.to_ascii_lowercase();
        // "title-eng" is the title in English.
        let plain = match name.rsplit_once('-') {
            Some((plain, language)) if language.len() == 3 => plain,
            _ => name.as_str(),
        };
        match plain.trim_start_matches("com.apple.quicktime.") {
            "title" => add(&mut found, "title", value),
            "artist" | "album_artist" => add(&mut found, "artist", value),
            "album" => add(&mut found, "album", value),
            "author" => add(&mut found, "author", value),
            "composer" => add(&mut found, "composer", value),
            "genre" => add(&mut found, "genre", value),
            "comment" | "description" | "synopsis" => add(&mut found, "comment", value),
            "keywords" => add(&mut found, "keywords", value),
            "copyright" => add(&mut found, "copyright", value),
            "location" | "location.iso6709" => add(&mut found, "location", value),
            "make" | "model" => camera.push(value),
            "date" | "year" | "creation_time" | "creationdate" => {
                // Files without a date say 1904 or 1970.
                if !value.starts_with("1904") && !value.starts_with("1970") {
                    add(&mut found, "created", value);
                }
            }
            // What ffmpeg writes into every file says nothing about the user.
            "encoder" if value.starts_with("Lav") => {}
            "software" | "encoder" | "encoded_by" => add(&mut found, "software", value),
            // Facts about the format.
            "major_brand" | "minor_version" | "compatible_brands" | "handler_name" | "vendor_id"
            | "language" | "duration" | "alpha_mode" | "rotate" => {}
            _ => add(&mut found, "other", format!("{name}: {value}")),
        }
    }
    add(&mut found, "camera", camera.join(" "));
    if tags.pictures {
        mark(&mut found, "picture");
    }
    if tags.chapters > 0 {
        add(&mut found, "chapters", tags.chapters.to_string());
    }
    found
}

fn in_jpeg(bytes: &[u8]) -> Option<Vec<Found>> {
    let mut found = Vec::new();
    for (marker, body) in jpeg_segments(bytes)?.0 {
        match marker {
            0xE1 if body.starts_with(EXIF) => found.extend(in_exif(&body[EXIF.len()..])),
            0xE1 if body.starts_with(b"http://ns.adobe.com/") => mark(&mut found, "xmp"),
            0xED => add(&mut found, "other", "IPTC"),
            0xFE => add(&mut found, "comment", String::from_utf8_lossy(body)),
            _ => {}
        }
    }
    Some(found)
}

fn in_png(bytes: &[u8]) -> Option<Vec<Found>> {
    let mut found = Vec::new();
    for (kind, body, _) in png_chunks(bytes)? {
        match kind {
            b"eXIf" => found.extend(in_exif(body)),
            b"tEXt" | b"zTXt" | b"iTXt" => {
                let split = body.iter().position(|b| *b == 0).unwrap_or(body.len());
                let name = String::from_utf8_lossy(&body[..split]).into_owned();
                // The other two are packed, or have a language before the text.
                let latin = |bytes: &[u8]| bytes.iter().map(|b| char::from(*b)).collect::<String>();
                let text = if kind == b"tEXt" { latin(body.get(split + 1..)?) } else { String::new() };
                match (name.as_str(), text.is_empty()) {
                    ("XML:com.adobe.xmp", _) => mark(&mut found, "xmp"),
                    ("Title", false) => add(&mut found, "title", text),
                    ("Author", false) => add(&mut found, "author", text),
                    ("Description", false) => add(&mut found, "subject", text),
                    ("Copyright", false) => add(&mut found, "copyright", text),
                    ("Creation Time", false) => add(&mut found, "created", text),
                    ("Software", false) => add(&mut found, "software", text),
                    ("Comment", false) => add(&mut found, "comment", text),
                    (_, false) => add(&mut found, "other", format!("{name}: {text}")),
                    (_, true) => add(&mut found, "other", name),
                }
            }
            b"tIME" => {
                if let [a, b, month, day, hour, minute, _] = body {
                    let year = u16::from_be_bytes([*a, *b]);
                    let time = format!("{year}-{month:02}-{day:02} {hour:02}:{minute:02}");
                    add(&mut found, "modified", time);
                }
            }
            _ => {}
        }
    }
    Some(found)
}

fn in_webp(bytes: &[u8]) -> Option<Vec<Found>> {
    let mut found = Vec::new();
    for (kind, body) in webp_chunks(bytes)? {
        match kind {
            b"EXIF" => found.extend(in_exif(body.strip_prefix(EXIF).unwrap_or(body))),
            b"XMP " => mark(&mut found, "xmp"),
            _ => {}
        }
    }
    Some(found)
}

// --- EXIF ---------------------------------------------------------------------------

/// What a JPEG puts in front of the EXIF data.
const EXIF: &[u8] = b"Exif\0\0";

/// EXIF data has the structure of a TIFF file: tables of numbered fields.
struct Tiff<'a> {
    bytes: &'a [u8],
    little: bool,
}

struct Field<'a> {
    tag: u16,
    /// The position of a table that this field may point to.
    link: usize,
    data: &'a [u8],
}

impl<'a> Tiff<'a> {
    fn open(bytes: &'a [u8]) -> Option<Self> {
        let little = match bytes.get(..4)? {
            b"II*\0" => true,
            b"MM\0*" => false,
            _ => return None,
        };
        Some(Self { bytes, little })
    }

    fn short(&self, at: usize) -> Option<u16> {
        let b = self.bytes.get(at..at.checked_add(2)?)?.try_into().ok()?;
        Some(if self.little { u16::from_le_bytes(b) } else { u16::from_be_bytes(b) })
    }

    fn number(&self, bytes: &[u8]) -> Option<u32> {
        let b = bytes.get(..4)?.try_into().ok()?;
        Some(if self.little { u32::from_le_bytes(b) } else { u32::from_be_bytes(b) })
    }

    fn long(&self, at: usize) -> Option<u32> {
        self.number(self.bytes.get(at..)?)
    }

    fn table(&self, at: usize) -> Vec<Field<'a>> {
        let count = usize::from(self.short(at).unwrap_or(0));
        (0..count).map_while(|i| at.checked_add(2 + i * 12)).filter_map(|e| self.field(e)).collect()
    }

    fn field(&self, at: usize) -> Option<Field<'a>> {
        const SIZES: [usize; 13] = [0, 1, 1, 2, 4, 8, 1, 1, 2, 4, 8, 4, 8];
        let size = *SIZES.get(usize::from(self.short(at + 2)?))?;
        let length = size.checked_mul(self.long(at + 4)? as usize)?;
        let link = self.long(at + 8)? as usize;
        let start = if length <= 4 { at + 8 } else { link };
        let data = self.bytes.get(start..start.checked_add(length)?)?;
        Some(Field { tag: self.short(at)?, link, data })
    }

    /// Degrees, minutes and seconds.
    fn degrees(&self, data: &[u8]) -> Option<f64> {
        let part = |i: usize| {
            let (a, b) = (self.number(data.get(i * 8..)?)?, self.number(data.get(i * 8 + 4..)?)?);
            (b != 0).then(|| f64::from(a) / f64::from(b))
        };
        Some(part(0)? + part(1).unwrap_or(0.0) / 60.0 + part(2).unwrap_or(0.0) / 3600.0)
    }

    /// The first eight bytes of a comment name its encoding.
    fn comment(&self, data: &[u8]) -> String {
        let Some((encoding, text)) = data.split_at_checked(8) else { return String::new() };
        if encoding != b"UNICODE\0" {
            return string(text);
        }
        let units = text.as_chunks::<2>().0.iter().map(|c| {
            if self.little {
                u16::from_le_bytes(*c)
            } else {
                u16::from_be_bytes(*c)
            }
        });
        String::from_utf16_lossy(&units.take_while(|c| *c != 0).collect::<Vec<_>>())
    }
}

fn string(data: &[u8]) -> String {
    String::from_utf8_lossy(data.split(|b| *b == 0).next().unwrap_or_default()).trim().into()
}

/// "2024:12:31 23:59:59" as "2024-12-31 23:59".
fn exif_date(text: &str) -> String {
    match (text.get(..10), text.get(10..16)) {
        (Some(day), Some(time)) => day.replace(':', "-") + time,
        _ => text.into(),
    }
}

fn in_exif(bytes: &[u8]) -> Vec<Found> {
    const ORIENTATION: u16 = 0x0112;
    let mut found = Vec::new();
    let Some(tiff) = Tiff::open(bytes) else { return found };
    let main = tiff.table(tiff.long(4).unwrap_or(0) as usize);
    let link = |tag: u16| main.iter().find(|f| f.tag == tag).map(|f| tiff.table(f.link)).unwrap_or_default();
    let (photo, gps) = (link(0x8769), link(0x8825));
    let get = |table: &[Field], tag: u16| table.iter().find(|f| f.tag == tag).map(|f| f.data.to_vec());
    let text = |table: &[Field], tag: u16| get(table, tag).map(|data| string(&data)).unwrap_or_default();

    let (make, model) = (text(&main, 0x010F), text(&main, 0x0110));
    let same = !make.is_empty() && model.to_lowercase().starts_with(&make.to_lowercase());
    add(&mut found, "camera", if same { model } else { format!("{make} {model}").trim().to_string() });
    let taken = text(&photo, 0x9003);
    let created = if taken.is_empty() { text(&main, 0x0132) } else { taken };
    add(&mut found, "created", exif_date(&created));
    let place = |side: u16, value: u16, negative: &str| {
        let degrees = tiff.degrees(&get(&gps, value)?)?;
        Some(if text(&gps, side) == negative { -degrees } else { degrees })
    };
    if let (Some(latitude), Some(longitude)) = (place(1, 2, "S"), place(3, 4, "W")) {
        add(&mut found, "location", format!("{latitude:.5}, {longitude:.5}"));
    }
    add(&mut found, "software", text(&main, 0x0131));
    add(&mut found, "author", text(&main, 0x013B));
    add(&mut found, "copyright", text(&main, 0x8298));
    add(&mut found, "subject", text(&main, 0x010E));
    add(&mut found, "comment", get(&photo, 0x9286).map(|c| tiff.comment(&c)).unwrap_or_default());
    // The clean copy keeps which side is up, and nothing else.
    if found.is_empty() && main.iter().any(|f| f.tag != ORIENTATION) {
        mark(&mut found, "exif");
    }
    found
}

/// EXIF data that only says which side is up; None if that is the usual one.
fn only_orientation(exif: &[u8]) -> Option<Vec<u8>> {
    let side = Orientation::from_exif_chunk(exif)?.to_exif();
    // One table with one field: number 0x0112, a short.
    (side != 1).then(|| {
        let mut tiff = b"II*\0\x08\0\0\0\x01\0\x12\x01\x03\0\x01\0\0\0".to_vec();
        tiff.extend_from_slice(&[side, 0, 0, 0, 0, 0, 0, 0]);
        tiff
    })
}

// --- Remove -------------------------------------------------------------------------

type JpegSegments<'a> = Vec<(u8, &'a [u8])>;

/// The parts before the image data as (marker, content), and where the image data begins.
fn jpeg_segments(bytes: &[u8]) -> Option<(JpegSegments<'_>, usize)> {
    let mut at = bytes.starts_with(b"\xFF\xD8").then_some(2)?;
    let mut segments = Vec::new();
    loop {
        if *bytes.get(at)? != 0xFF {
            return None;
        }
        while *bytes.get(at)? == 0xFF {
            at += 1;
        }
        let marker = bytes[at];
        let length = usize::from(u16::from_be_bytes(bytes.get(at + 1..at + 3)?.try_into().ok()?));
        segments.push((marker, bytes.get(at + 3..at + 1 + length)?));
        at += 1 + length;
        if marker == 0xDA {
            return Some((segments, at));
        }
    }
}

/// Where the image data ends. Phones put more behind it: the film of a moving photo, or preview
/// pictures with their own EXIF data.
fn jpeg_end(bytes: &[u8], mut at: usize) -> usize {
    while let (Some(&byte), Some(&next)) = (bytes.get(at), bytes.get(at + 1)) {
        at += match (byte, next) {
            (0xFF, 0xD9) => return at + 2,
            (0xFF, 0x00 | 0x01 | 0xD0..=0xD7) => 2,
            (0xFF, 0xFF) => 1,
            // A segment between two scans.
            (0xFF, _) => match bytes.get(at + 2..at + 4) {
                Some(length) => 2 + usize::from(u16::from_be_bytes([length[0], length[1]])),
                None => break,
            },
            _ => 1,
        };
    }
    bytes.len()
}

fn clean_jpeg(bytes: &[u8]) -> Option<Vec<u8>> {
    let (segments, data) = jpeg_segments(bytes)?;
    let mut exif = segments.iter().filter(|(marker, _)| *marker == 0xE1);
    let side = exif.find_map(|(_, body)| only_orientation(body.strip_prefix(EXIF)?));
    let mut side = side.map(|tiff| [EXIF, &tiff].concat());
    let mut clean = b"\xFF\xD8".to_vec();
    let mut put = |marker: u8, body: &[u8]| {
        clean.extend_from_slice(&[0xFF, marker]);
        clean.extend_from_slice(&(body.len() as u16 + 2).to_be_bytes());
        clean.extend_from_slice(body);
    };
    for (marker, body) in segments {
        let keep = match marker {
            0xE0 => body.starts_with(b"JFIF"),
            0xE2 => body.starts_with(b"ICC_PROFILE\0"),
            0xEE => true, // how the colours are stored
            0xE1..=0xEF | 0xFE => false,
            _ => true,
        };
        if marker != 0xE0 {
            if let Some(side) = side.take() {
                put(0xE1, &side);
            }
        }
        if keep {
            put(marker, body);
        }
    }
    clean.extend_from_slice(&bytes[data..jpeg_end(bytes, data)]);
    Some(clean)
}

type PngChunk<'a> = (&'a [u8; 4], &'a [u8], &'a [u8]);

/// The parts as (kind, content, everything with length and checksum).
fn png_chunks(bytes: &[u8]) -> Option<Vec<PngChunk<'_>>> {
    let mut at = bytes.starts_with(b"\x89PNG\r\n\x1A\n").then_some(8_usize)?;
    let mut chunks = Vec::new();
    loop {
        let length = u32::from_be_bytes(bytes.get(at..at + 4)?.try_into().ok()?) as usize;
        let end = at.checked_add(length)?.checked_add(12)?;
        let whole = bytes.get(at..end)?;
        let kind: &[u8; 4] = whole[4..8].try_into().ok()?;
        chunks.push((kind, &whole[8..8 + length], whole));
        if kind == b"IEND" {
            return Some(chunks);
        }
        at = end;
    }
}

fn clean_png(bytes: &[u8]) -> Option<Vec<u8>> {
    let chunks = png_chunks(bytes)?;
    let side = chunks.iter().find(|c| c.0 == b"eXIf").and_then(|c| only_orientation(c.1));
    let mut clean = bytes[..8].to_vec();
    for (kind, _, whole) in chunks {
        if !matches!(kind, b"eXIf" | b"tEXt" | b"zTXt" | b"iTXt" | b"tIME") {
            clean.extend_from_slice(whole);
        }
        // It has to come before the image data.
        if let (b"IHDR", Some(side)) = (kind, &side) {
            clean.extend_from_slice(&(side.len() as u32).to_be_bytes());
            let mut sum = Crc::new();
            for part in [b"eXIf".as_slice(), side.as_slice()] {
                sum.update(part);
                clean.extend_from_slice(part);
            }
            clean.extend_from_slice(&sum.sum().to_be_bytes());
        }
    }
    Some(clean)
}

fn webp_chunks(bytes: &[u8]) -> Option<Vec<(&[u8; 4], &[u8])>> {
    if !bytes.starts_with(b"RIFF") || bytes.get(8..12)? != b"WEBP" {
        return None;
    }
    let mut at = 12;
    let mut chunks = Vec::new();
    while let Some(head) = bytes.get(at..at + 8) {
        let length = u32::from_le_bytes(head[4..].try_into().ok()?) as usize;
        let end = (at + 8).checked_add(length)?;
        chunks.push((head[..4].try_into().ok()?, bytes.get(at + 8..end)?));
        at = end + length % 2;
    }
    Some(chunks)
}

fn clean_webp(bytes: &[u8]) -> Option<Vec<u8>> {
    const HAS_XMP: u8 = 0x04;
    const HAS_EXIF: u8 = 0x08;
    let chunks = webp_chunks(bytes)?;
    let exif = chunks.iter().find(|(kind, _)| *kind == b"EXIF");
    let side = exif.and_then(|(_, body)| only_orientation(body.strip_prefix(EXIF).unwrap_or(body)));
    let mut clean = b"RIFF\0\0\0\0WEBP".to_vec();
    let mut put = |kind: &[u8; 4], body: &[u8]| {
        clean.extend_from_slice(kind);
        clean.extend_from_slice(&(body.len() as u32).to_le_bytes());
        clean.extend_from_slice(body);
        if body.len() % 2 == 1 {
            clean.push(0);
        }
    };
    for (kind, body) in chunks {
        match kind {
            b"XMP " | b"EXIF" => {}
            b"VP8X" => {
                let mut body = body.to_vec();
                let flags = body.first_mut()?;
                *flags &= !(HAS_XMP | HAS_EXIF);
                if side.is_some() {
                    *flags |= HAS_EXIF;
                }
                put(kind, &body);
            }
            _ => put(kind, body),
        }
    }
    if let Some(side) = side {
        put(b"EXIF", &side);
    }
    let size = (clean.len() - 8) as u32;
    clean[4..8].copy_from_slice(&size.to_le_bytes());
    Some(clean)
}

/// Cuts off the ID3 tags at the start, and the ID3 and APE tags at the end.
fn clean_mp3(bytes: &[u8]) -> Option<Vec<u8>> {
    let mut start = 0_usize;
    while let Some([b'I', b'D', b'3', _, _, flags, size @ ..]) = bytes.get(start..start + 10) {
        let size = size.iter().fold(0_usize, |sum, b| sum << 7 | usize::from(b & 0x7F));
        let footer = if flags & 0x10 != 0 { 10 } else { 0 };
        start += 10 + size + footer;
    }
    let mut sound = bytes.get(start..)?;
    if let Some((rest, tag)) = sound.len().checked_sub(128).map(|at| sound.split_at(at)) {
        if tag.starts_with(b"TAG") {
            sound = rest;
        }
    }
    if let Some((_, tag)) = sound.len().checked_sub(32).map(|at| sound.split_at(at)) {
        if tag.starts_with(b"APETAGEX") {
            let size = u32::from_le_bytes(tag[12..16].try_into().ok()?) as usize;
            let header = if tag[23] & 0x80 != 0 { 32 } else { 0 };
            sound = sound.get(..sound.len().checked_sub(size + header)?)?;
        }
    }
    (!sound.is_empty()).then(|| sound.to_vec())
}

/// Writes "name (clean).ext" next to each file. The files themselves stay as they are.
pub struct MetadataTask {
    pub sources: Vec<PathBuf>,
}

impl Task for MetadataTask {
    fn kind(&self) -> &'static str {
        "metadata"
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    fn options(&self) -> BTreeMap<String, String> {
        BTreeMap::new()
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let count = self.sources.len();
        for (index, source) in self.sources.iter().enumerate() {
            let name = outputs::file_name(source);
            let tick = |part: Option<f64>| {
                if let Some(part) = part {
                    ctx.report(Progress {
                        file_index: index,
                        file_count: count,
                        file_name: name.clone(),
                        overall: (index as f64 + part) / count as f64,
                    });
                }
                ctx.check_cancelled()
            };
            let done = tick(Some(0.0)).map_err(Stop::from).and_then(|()| {
                let mut made = Made::Whole;
                let output = outputs::guarded("unreadable", || clean(source, &name, &mut made, &tick))?;
                Ok((output, made))
            });
            match done {
                Ok((output, made)) => {
                    result.outputs.push(output);
                    if made == Made::CutShort {
                        result.errors.push(JobError::new(name, "media_cut_short", ""));
                    }
                }
                Err(Stop::Problem(code, detail)) => result.errors.push(JobError::new(name, code, detail)),
                Err(Stop::Cancelled) => {
                    result.outputs.iter().for_each(|o| drop(fs::remove_file(o)));
                    return Err(Cancelled);
                }
            }
        }
        Ok(result)
    }
}

fn clean(
    source: &Path,
    name: &str,
    made: &mut Made,
    tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
) -> Result<PathBuf, Stop> {
    let how = How::of(name).ok_or(Stop::code("metadata_unsupported"))?;
    let extension = Path::new(name).extension().unwrap_or_default().to_string_lossy();
    let result = format!("{} (clean).{extension}", outputs::stem(source));
    let rewrite = |clean: fn(&[u8]) -> Option<Vec<u8>>| {
        let bytes = clean(&fs::read(source)?).ok_or(Stop::code("unreadable"))?;
        outputs::save(source, &result, &bytes)
    };
    match how {
        How::Jpeg => rewrite(clean_jpeg),
        How::Png => rewrite(clean_png),
        How::Webp => rewrite(clean_webp),
        How::Mp3 => {
            media::Info::of(source)?; // is it sound at all?
            rewrite(clean_mp3)
        }
        How::Pdf => {
            let mut doc = pdf::load(source)?;
            pdf::drop_metadata(&mut doc);
            doc.trailer.remove(b"ID"); // the same in every version of a document
            outputs::create(source, &result, |file| pdf::write(&mut doc, file))
        }
        How::Media(format, video) => outputs::create_at(source, &result, |target| {
            *made = media::copy_without_tags(source, target, format, video, tick)?;
            Ok(())
        }),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{media::testing, store::testing::TempDir};
    use image::{ImageDecoder, ImageFormat, ImageReader, Rgb, RgbImage};
    use img_parts::{Bytes, DynImage, ImageEXIF, ImageICC};
    use std::sync::atomic::AtomicBool;

    /// EXIF data of a camera, turned right, at 6.2° south.
    fn exif() -> Vec<u8> {
        let field = |(tag, kind, count, value): (u16, u16, u32, u32)| {
            [&tag.to_le_bytes()[..], &kind.to_le_bytes(), &count.to_le_bytes(), &value.to_le_bytes()].concat()
        };
        let table = |fields: [(u16, u16, u32, u32); 4]| {
            [b"\x04\0".to_vec(), fields.map(field).concat(), vec![0; 4]].concat()
        };
        // The tables are at 8 and 62; the longer values follow.
        [
            b"II*\0\x08\0\0\0".to_vec(),
            table([(0x010F, 2, 10, 116), (0x0112, 3, 1, 6), (0x0132, 2, 20, 126), (0x8825, 4, 1, 62)]),
            table([(1, 2, 2, b'S'.into()), (2, 5, 3, 146), (3, 2, 2, b'E'.into()), (4, 5, 3, 146)]),
            b"SecretCam\x002024:12:31 23:59:59\0".to_vec(),
            [6_u32, 1, 12, 1, 0, 1].map(u32::to_le_bytes).concat(),
        ]
        .concat()
    }

    fn picture(t: &TempDir, name: &str, format: ImageFormat) -> PathBuf {
        let image = RgbImage::from_fn(40, 20, |x, y| Rgb([x as u8 * 6, y as u8 * 12, 90]));
        let mut bytes = std::io::Cursor::new(Vec::new());
        image.write_to(&mut bytes, format).unwrap();
        let mut file = DynImage::from_bytes(bytes.into_inner().into()).unwrap().unwrap();
        file.set_exif(Some(Bytes::from(exif())));
        file.set_icc_profile(Some(Bytes::from_static(b"a colour profile")));
        let path = t.path().join(name);
        fs::write(&path, file.encoder().bytes()).unwrap();
        path
    }

    fn run(sources: &[&PathBuf]) -> JobResult {
        let mut task = MetadataTask { sources: sources.iter().map(|p| p.to_path_buf()).collect() };
        task.run(&JobContext::for_test(Path::new("."), &AtomicBool::new(false), &|_| {})).unwrap()
    }

    fn texts(found: &[Found]) -> Vec<(&str, &str)> {
        found.iter().map(|f| (f.key, f.value.as_str())).collect()
    }

    #[test]
    fn cleans_photos_but_keeps_what_they_look_like() {
        let t = TempDir::new();
        for (name, format) in
            [("a.jpg", ImageFormat::Jpeg), ("a.png", ImageFormat::Png), ("a.webp", ImageFormat::WebP)]
        {
            let photo = picture(&t, name, format);
            assert_eq!(
                texts(&inspect(&photo).unwrap()),
                [("camera", "SecretCam"), ("created", "2024-12-31 23:59"), ("location", "-6.20000, 6.20000")],
                "{name}"
            );
            let result = run(&[&photo]);
            assert!(result.errors.is_empty(), "{name}: {:?}", result.errors);
            let clean = &result.outputs[0];
            assert!(inspect(clean).unwrap().is_empty(), "{name}: {:?}", inspect(clean));
            let bytes = fs::read(clean).unwrap();
            assert!(!bytes.windows(6).any(|w| w == b"Secret"), "{name}");
            assert_eq!(image::open(clean).unwrap(), image::open(&photo).unwrap(), "{name}");
            let mut decoder = ImageReader::open(clean).unwrap().into_decoder().unwrap();
            assert_eq!(decoder.orientation().unwrap(), Orientation::Rotate90, "{name}");
            assert_eq!(decoder.icc_profile().unwrap().unwrap(), b"a colour profile", "{name}");
        }
    }

    #[test]
    fn drops_what_hides_in_a_jpeg() {
        let t = TempDir::new();
        let photo = picture(&t, "a.jpg", ImageFormat::Jpeg);
        let mut bytes = fs::read(&photo).unwrap();
        let hidden: [&[u8]; 3] =
            [b"\xFF\xFE\0\x08Secret", b"\xFF\xE1\0\x1Ehttp://ns.adobe.com/xap/1.0/", b"\xFF\xED\0\x08Secret"];
        bytes.splice(2..2, hidden.concat());
        bytes.extend_from_slice(b"Secret film");
        fs::write(&photo, bytes).unwrap();
        let found = inspect(&photo).unwrap();
        assert_eq!(texts(&found)[..3], [("comment", "Secret"), ("xmp", ""), ("other", "IPTC")]);
        let clean = fs::read(&run(&[&photo]).outputs[0]).unwrap();
        assert!(clean.ends_with(b"\xFF\xD9") && !clean.windows(6).any(|w| w == b"Secret"));
    }

    #[test]
    fn cleans_sound_and_video() {
        let t = TempDir::new();
        let film = testing::talkie(t.path(), "a.mp4", 2);
        assert_eq!(texts(&inspect(&film).unwrap()), [("title", "Secret")]);
        let mut sources = vec![film];
        for (name, format) in [
            ("a.m4a", "ipod"),
            ("a.mp3", "mp3"),
            ("a.ogg", "ogg"),
            ("a.opus", "opus"),
            ("a.flac", "flac"),
            ("a.wav", "wav"),
        ] {
            sources.push(testing::tagged(t.path(), name, format));
        }
        for (name, format) in [("a.mov", "mov"), ("a.mkv", "matroska"), ("b.3gp", "3gp")] {
            let path = t.path().join(name);
            testing::copy(&sources[0], &path, format);
            sources.push(path);
        }
        for source in &sources {
            let name = outputs::file_name(source);
            let found = inspect(source).unwrap();
            assert!(found.contains(&Found { key: "title", value: "Secret".into() }), "{name}: {found:?}");
            let result = run(&[source]);
            assert!(result.errors.is_empty(), "{name}: {:?}", result.errors);
            let clean = &result.outputs[0];
            assert!(inspect(clean).unwrap().is_empty(), "{name}: {:?}", inspect(clean));
            assert!(!fs::read(clean).unwrap().windows(6).any(|w| w == b"Secret"), "{name}");
            assert!(testing::same_content(clean, source), "{name}");
        }
    }

    #[test]
    fn cuts_tags_off_an_mp3() {
        let ape = [b"APETAGEX\0\0\0\0\x24\0\0\0".to_vec(), vec![0; 16]].concat();
        let id3v1 = [b"TAG".to_vec(), vec![b'x'; 125]].concat();
        let file = [b"ID3\x04\0\0\0\0\x01\x02".to_vec(), vec![b'x'; 130], b"\xFF\xFBsound".to_vec()];
        let file = [file.concat(), b"song".to_vec(), ape, id3v1].concat();
        assert_eq!(clean_mp3(&file).unwrap(), b"\xFF\xFBsound");
        assert_eq!(clean_mp3(b"\xFF\xFBsound").unwrap(), b"\xFF\xFBsound");
        assert!(clean_mp3(b"ID3\x04\0\0\x7F\x7F\x7F\x7Fcut off").is_none());
    }

    #[test]
    fn goes_on_after_files_it_cannot_clean() {
        let t = TempDir::new();
        let photo = picture(&t, "a.png", ImageFormat::Png);
        let (text, bad) = (t.file("b.txt", "x"), t.file("c.jpg", "not a photo"));
        let (sound, pdf) = (t.file("d.mp3", "not a song"), t.file("e.pdf", "not a PDF"));
        assert!(!supported(&text) && supported(&photo));
        let result = run(&[&text, &bad, &sound, &pdf, &photo]);
        assert_eq!(result.outputs, [t.path().join("a (clean).png")]);
        let codes: Vec<&str> = result.errors.iter().map(|e| e.code.as_str()).collect();
        assert_eq!(codes, ["metadata_unsupported", "unreadable", "media_unreadable", "pdf_unreadable"]);
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 6, "no half files");
    }

    #[test]
    fn reads_dates() {
        assert_eq!(pdf_date("D:20241231235959+07'00'"), "2024-12-31 23:59");
        assert_eq!(pdf_date("D:20241231"), "2024-12-31");
        assert_eq!(pdf_date("last year"), "last year");
        assert_eq!(exif_date("2024:12:31 23:59:59"), "2024-12-31 23:59");
        assert_eq!(tidy(" a\n\0 b "), "a b");
    }
}
