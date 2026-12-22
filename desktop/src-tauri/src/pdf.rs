//! PDF files: copying pages between them, making them smaller, making one from images, and
//! drawing pages. The same rules as the Android app (spec/COMPRESSION.md).

use crate::{
    jobs::JobContext,
    outputs::{self, Stop},
    picture::{decode, encode, failed, fit, on_white, Level, Settings},
    sheet::{self, Cell, Sheet},
};
use hayro::{
    hayro_interpret::InterpreterSettings,
    hayro_syntax::{page::Page, LoadPdfError, Pdf},
    vello_cpu::color::palette::css::WHITE,
    PixmapSettings, RenderCache, RenderSettings,
};
use image::{metadata::Orientation, DynamicImage, GrayImage, ImageFormat, ImageReader, RgbImage};
use img_parts::{jpeg::Jpeg, png::Png, Bytes, ImageEXIF, ImageICC};
use lopdf::{
    decode_text_string, dictionary,
    encryption::{
        crypt_filters::{Aes256CryptFilter, CryptFilter},
        DecryptionError,
    },
    Dictionary, Document, EncryptionState, EncryptionVersion, Error, Object, ObjectId, Permissions, Stream,
    StringFormat, Writer,
};
use serde::Deserialize;
use std::{
    borrow::Cow,
    collections::{BTreeMap, HashMap, HashSet, VecDeque},
    fs,
    io::{self, BufWriter, Cursor, Write},
    path::Path,
    sync::Arc,
};

const MAX_IMAGE_PIXELS: i64 = 60_000_000;
/// Pages are drawn at most this wide or high.
const MAX_SIDE: f32 = 8192.0;

fn unreadable(e: impl std::fmt::Display) -> Stop {
    Stop::Problem("pdf_unreadable", e.to_string())
}

fn guarded<T>(work: impl FnOnce() -> Result<T, Stop>) -> Result<T, Stop> {
    outputs::guarded("pdf_unreadable", work)
}

// --- Reading and writing ----------------------------------------------------------

/// Opens a PDF to change it. One with a password or limits is refused, even if it opens without one.
pub fn load(path: &Path) -> Result<Document, Stop> {
    let doc = guarded(|| {
        Document::load(path).map_err(|e| match e {
            Error::IO(e) => e.into(),
            Error::InvalidPassword | Error::Decryption(_) | Error::UnsupportedSecurityHandler(_) => {
                Stop::code("pdf_encrypted")
            }
            e => unreadable(e),
        })
    })?;
    if doc.trailer.has(b"Encrypt") || doc.was_encrypted() {
        return Err(Stop::code("pdf_encrypted"));
    }
    with_pages(doc)
}

fn with_pages(doc: Document) -> Result<Document, Stop> {
    if doc.page_iter().next().is_none() {
        return Err(unreadable("no pages"));
    }
    Ok(doc)
}

pub fn write(doc: &mut Document, out: impl Write) -> Result<(), Stop> {
    if !doc.is_encrypted() {
        doc.compress(); // `protect` did it already: afterwards it is too late
    }
    let mut out = BufWriter::new(out);
    doc.save_modern(&mut out)?;
    Ok(out.flush()?)
}

// --- Passwords --------------------------------------------------------------------

/// What readers may do with a protected PDF without the owner password.
#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
pub struct Allow {
    pub print: bool,
    pub copy: bool,
    pub edit: bool,
}

impl Allow {
    const EVERYTHING: Self = Self { print: true, copy: true, edit: true };

    /// Copying for screen readers stays allowed.
    fn permissions(self) -> Permissions {
        let mut allowed = Permissions::all();
        if !self.print {
            allowed.remove(Permissions::PRINTABLE | Permissions::PRINTABLE_IN_HIGH_QUALITY);
        }
        if !self.copy {
            allowed.remove(Permissions::COPYABLE);
        }
        if !self.edit {
            allowed.remove(
                Permissions::MODIFIABLE
                    | Permissions::ANNOTABLE
                    | Permissions::FILLABLE
                    | Permissions::ASSEMBLABLE,
            );
        }
        allowed
    }
}

fn random<const N: usize>() -> Result<[u8; N], Stop> {
    let mut bytes = [0; N];
    getrandom::fill(&mut bytes).map_err(failed)?;
    Ok(bytes)
}

/// Encrypts with AES-256. `open` is asked on opening; it may be empty if only `allow` is limited.
/// `owner` lifts the limits. After this the document can only be written.
pub fn protect(doc: &mut Document, open: &str, owner: &str, allow: Allow) -> Result<(), Stop> {
    // Without an owner password the limits get a random one that nobody knows.
    let owner = match owner {
        "" if allow == Allow::EVERYTHING => open.to_string(),
        "" => random::<24>()?.iter().map(|b| format!("{b:02x}")).collect(),
        owner => owner.to_string(),
    };
    doc.prune_objects();
    doc.compress();
    if doc.version.as_str() < "1.7" {
        doc.version = "1.7".into();
    }
    let level = dictionary! { "BaseVersion" => "1.7", "ExtensionLevel" => 8 };
    doc.catalog_mut().map_err(unreadable)?.set("Extensions", dictionary! { "ADBE" => level });
    let id = Object::String(random::<16>()?.to_vec(), StringFormat::Hexadecimal);
    doc.trailer.set("ID", vec![id.clone(), id]);

    let filter: Arc<dyn CryptFilter> = Arc::new(Aes256CryptFilter);
    let state = EncryptionState::try_from(EncryptionVersion::V5 {
        encrypt_metadata: true,
        crypt_filters: BTreeMap::from([(b"StdCF".to_vec(), filter)]),
        file_encryption_key: &random::<32>()?,
        stream_filter: b"StdCF".to_vec(),
        string_filter: b"StdCF".to_vec(),
        owner_password: &owner,
        user_password: open,
        permissions: allow.permissions(),
    })
    .map_err(failed)?;
    doc.encrypt(&state).map_err(failed)?;
    Ok(())
}

/// Opens a protected PDF with a password: the one to open it, or the one of the owner. What
/// `write` makes of it has no password any more.
pub fn unlock(path: &Path, password: &str) -> Result<Document, Stop> {
    let mut doc = guarded(|| {
        Document::load_with_password(path, password).map_err(|e| match e {
            Error::IO(e) => e.into(),
            Error::InvalidPassword | Error::Decryption(DecryptionError::IncorrectPassword) => {
                Stop::code("pdf_wrong_password")
            }
            e => unreadable(e),
        })
    })?;
    let state = doc.encryption_state.as_ref().ok_or(Stop::code("pdf_not_protected"))?;

    // A PDF that only has limits opens with any password: lopdf tries an empty one first. The
    // limits are only for someone who knows the owner password to lift.
    let mut lock = Document::with_version("2.0");
    let id = lock.add_object(state.encode().map_err(unreadable)?);
    lock.trailer.set("Encrypt", id);
    if let Ok(id) = doc.trailer.get_deref(b"ID", &doc) {
        lock.trailer.set("ID", id.clone());
    }
    if lock.authenticate_password("").is_ok() && lock.authenticate_password(password).is_err() {
        return Err(Stop::code("pdf_wrong_password"));
    }
    doc.prune_objects();
    with_pages(doc)
}

// --- Pages ------------------------------------------------------------------------

/// A page of `docs[doc]` for a new PDF, turned clockwise by `rotation` degrees.
#[derive(Clone, Copy, Debug)]
pub struct Pick {
    pub doc: usize,
    pub page: usize,
    pub rotation: i64,
}

/// Page numbers such as "1-3,5" in a document with `count` pages, as indices. "3-1" goes backwards.
pub fn parse_pages(text: &str, count: usize) -> Option<Vec<usize>> {
    let number = |s: &str| s.trim().parse().ok().filter(|n| (1..=count).contains(n));
    let mut pages = Vec::new();
    for part in text.split(',').filter(|p| !p.trim().is_empty()) {
        let (a, b): (usize, usize) = match part.split_once('-') {
            Some((a, b)) => (number(a)?, number(b)?),
            None => (number(part)?, number(part)?),
        };
        if a <= b {
            pages.extend(a - 1..b);
        } else {
            pages.extend((b - 1..a).rev());
        }
    }
    (!pages.is_empty()).then_some(pages)
}

/// A value that a page may take over from the nodes above it.
pub(crate) fn inherited<'a>(doc: &'a Document, page: ObjectId, key: &[u8]) -> Option<&'a Object> {
    let mut node = doc.get_dictionary(page).ok()?;
    for _ in 0..64 {
        if let Some(value) = node.get(key).ok().filter(|v| !v.is_null()) {
            return Some(value);
        }
        node = node.get_deref(b"Parent", doc).ok()?.as_dict().ok()?;
    }
    None
}

/// Copies pages with only the objects they need, so unused objects, old revisions and the
/// metadata of the originals stay behind.
struct Copier<'a> {
    docs: &'a [Document],
    out: Document,
    copied: HashMap<(usize, ObjectId), ObjectId>,
    /// The first page taken from each document.
    first: HashMap<usize, ObjectId>,
    /// Objects that have an id in `out` but no value yet. A queue, because chains can be very long.
    pending: VecDeque<(usize, ObjectId, ObjectId)>,
}

pub fn assemble(docs: &[Document], picks: &[Pick]) -> Result<Document, Stop> {
    let pages: Vec<Vec<ObjectId>> = docs.iter().map(|d| d.page_iter().collect()).collect();
    let mut c = Copier {
        docs,
        out: Document::with_version("1.7"),
        copied: HashMap::new(),
        first: HashMap::new(),
        pending: VecDeque::new(),
    };
    let parent = c.out.new_object_id();
    // All pages get their id first, so that links between them stay right.
    let mut kids = Vec::new();
    for pick in picks {
        let source = *pages[pick.doc].get(pick.page).ok_or(unreadable("a page is missing"))?;
        let id = c.out.new_object_id();
        c.copied.insert((pick.doc, source), id);
        c.first.entry(pick.doc).or_insert(id);
        kids.push((id, source, pick));
    }
    for &(id, source, pick) in &kids {
        let doc = &docs[pick.doc];
        let mut page = dictionary! { "Type" => "Page", "Parent" => parent };
        for key in ["MediaBox", "CropBox", "Resources"] {
            if let Some(value) = inherited(doc, source, key.as_bytes()) {
                page.set(key, c.value(pick.doc, value));
            }
        }
        if !page.has(b"MediaBox") {
            page.set("MediaBox", vec![0.into(), 0.into(), 612.into(), 792.into()]);
        }
        for key in ["Contents", "UserUnit", "Group", "Annots"] {
            if let Ok(value) = doc.get_dictionary(source).and_then(|d| d.get(key.as_bytes())) {
                page.set(key, c.value(pick.doc, value));
            }
        }
        let turned =
            inherited(doc, source, b"Rotate").and_then(|r| doc.dereference(r).ok()?.1.as_float().ok());
        let rotation = (turned.unwrap_or(0.0) as i64 + pick.rotation).rem_euclid(360);
        if rotation != 0 {
            page.set("Rotate", rotation);
        }
        c.out.set_object(id, page);
    }
    while let Some((doc, from, to)) = c.pending.pop_front() {
        let value = c.docs[doc].get_object(from).map_or(Object::Null, |v| c.value(doc, v));
        c.out.set_object(to, value);
    }
    let count = kids.len() as i64;
    let kids: Vec<Object> = kids.into_iter().map(|(id, ..)| id.into()).collect();
    c.out.set_object(parent, dictionary! { "Type" => "Pages", "Kids" => kids, "Count" => count });
    let catalog = c.out.add_object(dictionary! { "Type" => "Catalog", "Pages" => parent });
    c.out.trailer.set("Root", catalog);
    Ok(c.out)
}

impl Copier<'_> {
    fn value(&mut self, doc: usize, value: &Object) -> Object {
        match value {
            Object::Reference(id) => self.reference(doc, *id),
            Object::Array(items) => items.iter().map(|v| self.value(doc, v)).collect::<Vec<_>>().into(),
            Object::Dictionary(dict) => self.dictionary(doc, dict).into(),
            Object::Stream(s) => Stream::new(self.dictionary(doc, &s.dict), s.content.clone()).into(),
            other => other.clone(),
        }
    }

    fn dictionary(&mut self, doc: usize, dict: &Dictionary) -> Dictionary {
        let mut copy = Dictionary::new();
        for (key, value) in dict.iter().filter(|(key, _)| !is_metadata(key) && *key != b"Length") {
            copy.set(key.clone(), self.value(doc, value));
        }
        copy
    }

    fn reference(&mut self, doc: usize, id: ObjectId) -> Object {
        if let Some(copy) = self.copied.get(&(doc, id)) {
            return (*copy).into();
        }
        let Ok(value) = self.docs[doc].get_object(id) else { return Object::Null };
        // A link to a page that was not picked must not bring that page along.
        if value.as_dict().is_ok_and(|d| d.has_type(b"Page")) {
            return self.first[&doc].into();
        }
        let copy = self.out.new_object_id();
        self.copied.insert((doc, id), copy);
        self.pending.push_back((doc, id, copy));
        copy.into()
    }
}

// --- Compressing ------------------------------------------------------------------

fn is_metadata(key: &[u8]) -> bool {
    matches!(key, b"Metadata" | b"PieceInfo")
}

fn remove_metadata(object: &mut Object) {
    let dict = match object {
        Object::Array(items) => return items.iter_mut().for_each(remove_metadata),
        Object::Dictionary(dict) => dict,
        Object::Stream(stream) => &mut stream.dict,
        _ => return,
    };
    dict.remove(b"Metadata");
    dict.remove(b"PieceInfo");
    dict.iter_mut().for_each(|(_, value)| remove_metadata(value));
}

/// Removes the document info, XMP and the private data of apps, together with the objects that
/// only they use. What the pages show stays.
pub fn drop_metadata(doc: &mut Document) {
    doc.trailer.remove(b"Info");
    doc.objects.values_mut().for_each(remove_metadata);
    doc.prune_objects();
}

/// The texts of the document info, and whether there is XMP metadata.
pub fn info(doc: &Document) -> (Vec<(String, String)>, bool) {
    let info = doc.trailer.get_deref(b"Info", doc).and_then(Object::as_dict);
    let texts = info.into_iter().flat_map(Dictionary::iter).filter_map(|(key, value)| {
        let text = decode_text_string(doc.dereference(value).ok()?.1).ok()?;
        Some((String::from_utf8_lossy(key).into_owned(), text))
    });
    let xmp = |object: &Object| match object {
        Object::Dictionary(dict) => dict.has(b"Metadata"),
        Object::Stream(stream) => stream.dict.has(b"Metadata"),
        _ => false,
    };
    (texts.collect(), doc.objects.values().any(xmp))
}

/// Makes the images smaller and drops unused objects. Everything else stays: text, links,
/// bookmarks and forms.
pub fn compress(
    doc: &mut Document,
    level: Level,
    greyscale: bool,
    keep_metadata: bool,
    ctx: &JobContext,
) -> Result<(), Stop> {
    if !keep_metadata {
        drop_metadata(doc);
    }
    doc.prune_objects();
    // Masks have to stay grey and exact.
    let masks: HashSet<ObjectId> = doc
        .objects
        .values()
        .filter_map(|o| o.as_stream().ok())
        .flat_map(|s| [s.dict.get(b"SMask"), s.dict.get(b"Mask")])
        .filter_map(|mask| mask.ok()?.as_reference().ok())
        .collect();
    let streams = doc.objects.iter().filter(|(id, o)| o.as_stream().is_ok() && !masks.contains(id));
    for id in streams.map(|(id, _)| *id).collect::<Vec<_>>() {
        ctx.check_cancelled()?;
        let smaller = doc.objects[&id].as_stream().ok().and_then(|s| smaller_image(doc, s, level, greyscale));
        if let Some(image) = smaller {
            doc.objects.insert(id, image.into());
        }
    }
    Ok(())
}

/// 1 for grey, 3 for RGB, and None for colours that are left alone.
fn channels(doc: &Document, space: &Object) -> Option<u8> {
    match space {
        Object::Name(name) => match name.as_slice() {
            b"DeviceGray" => Some(1),
            b"DeviceRGB" => Some(3),
            _ => None,
        },
        Object::Array(parts) => match parts.first()?.as_name().ok()? {
            b"CalGray" => Some(1),
            b"CalRGB" => Some(3),
            b"ICCBased" => {
                let profile = doc.dereference(parts.get(1)?).ok()?.1.as_stream().ok()?;
                let n = profile.dict.get_deref(b"N", doc).ok()?.as_i64().ok()?;
                matches!(n, 1 | 3).then_some(n as u8)
            }
            _ => None,
        },
        _ => None,
    }
}

fn smaller_image(doc: &Document, stream: &Stream, level: Level, greyscale: bool) -> Option<Stream> {
    let dict = &stream.dict;
    let get = |key: &str| dict.get_deref(key.as_bytes(), doc).ok();
    let number = |key| get(key).and_then(|v| v.as_i64().ok());
    if get("Subtype")?.as_name().ok()? != b"Image"
        || ["SMask", "Mask", "Decode"].iter().any(|key| dict.has(key.as_bytes()))
        || get("ImageMask").is_some_and(|m| m.as_bool().is_ok_and(|mask| mask))
        || number("BitsPerComponent").is_some_and(|bits| bits != 8)
    {
        return None;
    }
    let (w, h) = (number("Width")?, number("Height")?);
    if w <= 0 || h <= 0 || w.checked_mul(h)? > MAX_IMAGE_PIXELS {
        return None;
    }
    let channels = channels(doc, get("ColorSpace")?)?;
    let filters = stream.filters().ok()?;
    let (last, before) = filters.split_last()?;
    let mut original = Cow::Borrowed(&stream.content);
    let pixels = match *last {
        b"DCTDecode" | b"DCT" => {
            if dict.has(b"DecodeParms") {
                return None;
            }
            if !before.is_empty() {
                // A JPEG that was packed once more.
                let names: Vec<Object> = before.iter().map(|name| Object::Name(name.to_vec())).collect();
                let packed = Stream::new(dictionary! { "Filter" => names }, stream.content.clone());
                original = Cow::Owned(
                    packed.decompressed_content_with_limit(lopdf::DEFAULT_MAX_DECOMPRESSED_SIZE).ok()?,
                );
            }
            ImageReader::with_format(Cursor::new(original.as_slice()), ImageFormat::Jpeg).decode().ok()?
        }
        b"FlateDecode" | b"Fl" | b"LZWDecode" | b"LZW" => {
            let indirect = |v: &Object| v.as_reference().is_ok();
            let parms = dict.get(b"DecodeParms").ok();
            if parms.is_some_and(|p| indirect(p) || p.as_array().is_ok_and(|a| a.iter().any(indirect))) {
                return None;
            }
            let size = (w * h) as usize * usize::from(channels);
            // PNG prediction adds a byte to each row.
            let mut raw = stream.decompressed_content_with_limit(size + h as usize + 1024).ok()?;
            if raw.len() < size {
                return None;
            }
            raw.truncate(size);
            match channels {
                1 => DynamicImage::ImageLuma8(GrayImage::from_raw(w as u32, h as u32, raw)?),
                _ => DynamicImage::ImageRgb8(RgbImage::from_raw(w as u32, h as u32, raw)?),
            }
        }
        _ => return None,
    };
    if pixels.color().channel_count() != channels {
        return None;
    }

    let (longest_side, quality) = match level {
        Level::High => (2200, 85),
        Level::Medium => (1600, 70),
        Level::Low => (1200, 50),
    };
    let mut pixels = fit(&pixels, longest_side).into_owned();
    let mut result = dict.clone();
    if greyscale && channels == 3 {
        pixels = pixels.to_luma8().into();
        result.set("ColorSpace", "DeviceGray");
    }
    let data = jpeg(&pixels, quality).ok()?;
    result.set("Filter", "DCTDecode");
    result.remove(b"DecodeParms");
    if data.len() >= original.len() {
        // Making it again does not pay, but unpacking it does.
        return (!before.is_empty() && matches!(*last, b"DCTDecode" | b"DCT")).then(|| {
            let mut unpacked = dict.clone();
            unpacked.set("Filter", "DCTDecode");
            Stream::new(unpacked, original.into_owned())
        });
    }
    result.set("Width", pixels.width());
    result.set("Height", pixels.height());
    result.set("BitsPerComponent", 8);
    Some(Stream::new(result, data))
}

fn jpeg(image: &DynamicImage, quality: u8) -> Result<Vec<u8>, jpeg_encoder::EncodingError> {
    use jpeg_encoder::{ColorType, Encoder, SamplingFactor};
    let mut out = Vec::new();
    let mut encoder = Encoder::new(&mut out, quality);
    encoder.set_sampling_factor(SamplingFactor::R_4_2_0);
    encoder.set_optimized_huffman_tables(true);
    let color = if image.color().has_color() { ColorType::Rgb } else { ColorType::Luma };
    encoder.encode(image.as_bytes(), image.width() as u16, image.height() as u16, color)?;
    Ok(out)
}

// --- Images to PDF ----------------------------------------------------------------

/// An image for a PDF.
pub struct Source<'a> {
    pub path: &'a Path,
    pub format: &'a str,
    /// Quarter turns to the right.
    pub turns: u32,
    /// In pixels, upright but not turned.
    pub size: (u32, u32),
}

impl Source<'_> {
    pub fn turned_size(&self) -> (f64, f64) {
        let (w, h) = (f64::from(self.size.0), f64::from(self.size.1));
        if self.turns % 2 == 1 {
            (h, w)
        } else {
            (w, h)
        }
    }
}

/// Writes a PDF object by object, so that a hundred photos do not have to fit in memory.
struct PdfWriter<W: Write> {
    out: W,
    position: usize,
    /// Where each object starts; object 1 is the first.
    offsets: Vec<usize>,
}

impl<W: Write> PdfWriter<W> {
    fn new(mut out: W) -> io::Result<Self> {
        const HEADER: &[u8] = b"%PDF-1.7\n%\xE2\xE3\xCF\xD3\n";
        out.write_all(HEADER)?;
        Ok(Self { out, position: HEADER.len(), offsets: Vec::new() })
    }

    /// An id for an object that is written later.
    fn reserve(&mut self) -> ObjectId {
        self.offsets.push(0);
        (self.offsets.len() as u32, 0)
    }

    fn put(&mut self, id: ObjectId, object: impl Into<Object>) -> io::Result<()> {
        let mut bytes = format!("{} 0 obj\n", id.0).into_bytes();
        Writer::write_object(&mut bytes, &object.into())?;
        bytes.extend_from_slice(b"\nendobj\n");
        self.offsets[id.0 as usize - 1] = self.position;
        self.position += bytes.len();
        self.out.write_all(&bytes)
    }

    fn add(&mut self, object: impl Into<Object>) -> io::Result<ObjectId> {
        let id = self.reserve();
        self.put(id, object)?;
        Ok(id)
    }

    fn finish(mut self, root: ObjectId) -> io::Result<()> {
        let size = self.offsets.len() + 1;
        write!(self.out, "xref\n0 {size}\n0000000000 65535 f \n")?;
        for offset in &self.offsets {
            writeln!(self.out, "{offset:010} 00000 n ")?;
        }
        let trailer = format!(
            "trailer\n<< /Size {size} /Root {} 0 R >>\nstartxref\n{}\n%%EOF\n",
            root.0, self.position
        );
        self.out.write_all(trailer.as_bytes())?;
        self.out.flush()
    }
}

/// Image data that goes into the PDF as it is.
struct Embedded {
    data: Vec<u8>,
    filter: &'static str,
    width: u32,
    height: u32,
    channels: u8,
    icc: Option<Vec<u8>>,
    /// EXIF orientation that is still to be applied: 1 is upright.
    orientation: u8,
}

/// `next` runs before each image.
pub fn from_images(
    out: impl Write,
    images: &[Source],
    sheet: &Sheet,
    next: impl Fn(usize) -> Result<(), Stop>,
) -> Result<(), Stop> {
    let sizes: Vec<_> = images.iter().map(Source::turned_size).collect();
    let pages = sheet::plan(&sizes, sheet)?;
    let mut pdf = PdfWriter::new(BufWriter::new(out))?;
    let mut profiles = HashMap::new(); // a phone uses one colour profile for all photos
    let parent = pdf.reserve();
    let mut kids: Vec<Object> = Vec::new();
    for page in &pages {
        let (mut draw, mut objects) = (String::new(), Dictionary::new());
        for (number, cell) in page.cells.iter().enumerate() {
            next(cell.image)?;
            let source = &images[cell.image];
            let image = embedded(source, cell, sheet)?;
            let orientation = turned(image.orientation, source.turns);
            let (w, h) = (f64::from(image.width), f64::from(image.height));
            let shown = if orientation >= 5 { (h, w) } else { (w, h) };
            let shown = cell.shown(shown.0, shown.1, sheet.fill);
            let name = format!("I{number}");
            draw += &place(shown, cell, page.height as f64, sheet.fill, orientation, &name);
            objects.set(name, embed(&mut pdf, &mut profiles, image)?);
        }
        let content = pdf.add(Stream::new(Dictionary::new(), draw.into_bytes()))?;
        let page = pdf.add(dictionary! {
            "Type" => "Page", "Parent" => parent, "Contents" => content,
            "MediaBox" => vec![0.into(), 0.into(), page.width.into(), page.height.into()],
            "Resources" => dictionary! { "XObject" => objects },
        })?;
        kids.push(page.into());
    }
    let count = kids.len() as i64;
    pdf.put(parent, dictionary! { "Type" => "Pages", "Kids" => kids, "Count" => count })?;
    let root = pdf.add(dictionary! { "Type" => "Catalog", "Pages" => parent })?;
    Ok(pdf.finish(root)?)
}

/// The image as it is in its file, or a smaller JPEG if it has more pixels than the quality needs.
fn embedded(source: &Source, cell: &Cell, sheet: &Sheet) -> Result<Embedded, Stop> {
    /// Almost small enough is not worth encoding again.
    const TOLERANCE: f64 = 1.1;
    let (w, h) = source.turned_size();
    let (shown_w, shown_h) = cell.shown(w, h, sheet.fill);
    if let Some((dpi, quality)) = sheet.quality.limits() {
        let wanted = shown_w.max(shown_h) / 72.0 * dpi;
        if w.max(h) > wanted * TOLERANCE {
            let picture = decode(source.path, source.format)?;
            let image = fit(&picture.image, wanted.ceil().max(1.0) as u32);
            let settings = Settings { quality, longest_side: 0, colors: 0 };
            return Ok(Embedded {
                data: encode(&image, "jpg", settings)?,
                filter: "DCTDecode",
                width: image.width(),
                height: image.height(),
                channels: 3,
                icc: picture.icc,
                orientation: 1,
            });
        }
    }
    match photo(source.path)? {
        Some(photo) => Ok(photo),
        None => pixels(source.path, source.format),
    }
}

fn embed<W: Write>(
    pdf: &mut PdfWriter<W>,
    profiles: &mut HashMap<Vec<u8>, ObjectId>,
    image: Embedded,
) -> Result<ObjectId, Stop> {
    let device = if image.channels == 1 { "DeviceGray" } else { "DeviceRGB" };
    let space: Object = match image.icc {
        None => device.into(),
        Some(icc) => {
            let id = match profiles.get(&icc) {
                Some(id) => *id,
                None => {
                    let about = dictionary! { "N" => image.channels, "Alternate" => device };
                    let mut profile = Stream::new(about, icc.clone());
                    profile.compress().map_err(unreadable)?;
                    *profiles.entry(icc).or_insert(pdf.add(profile)?)
                }
            };
            vec!["ICCBased".into(), id.into()].into()
        }
    };
    let mut dict = dictionary! {
        "Type" => "XObject", "Subtype" => "Image", "Width" => image.width, "Height" => image.height,
        "ColorSpace" => space, "BitsPerComponent" => 8, "Filter" => image.filter,
    };
    if image.filter == "FlateDecode" {
        let columns = image.width;
        dict.set("DecodeParms", dictionary! { "Predictor" => 15, "Colors" => 3, "Columns" => columns });
    }
    Ok(pdf.add(Stream::new(dict, image.data))?)
}

/// The EXIF orientation after `turns` more quarter turns to the right.
fn turned(orientation: u8, turns: u32) -> u8 {
    let next = |o| match o {
        1 => 6,
        6 => 3,
        3 => 8,
        8 => 1,
        2 => 7,
        7 => 4,
        4 => 5,
        5 => 2,
        _ => 6,
    };
    (0..turns % 4).fold(orientation, |o, _| next(o))
}

/// Draws the image `name` with the size `w` × `h` in the middle of its cell.
fn place((w, h): (f64, f64), cell: &Cell, page_h: f64, clip: bool, orientation: u8, name: &str) -> String {
    let bottom = page_h - cell.y - cell.height; // here the y axis points up
    let (x, y) = (cell.x + (cell.width - w) / 2.0, bottom + (cell.height - h) / 2.0);
    // Where the image's unit square lands.
    let m = match orientation {
        2 => [-w, 0.0, 0.0, h, x + w, y],
        3 => [-w, 0.0, 0.0, -h, x + w, y + h],
        4 => [w, 0.0, 0.0, -h, x, y + h],
        5 => [0.0, -h, -w, 0.0, x + w, y + h],
        6 => [0.0, -h, w, 0.0, x, y + h],
        7 => [0.0, h, w, 0.0, x, y],
        8 => [0.0, h, -w, 0.0, x + w, y],
        _ => [w, 0.0, 0.0, h, x, y],
    };
    let clip = match clip {
        true => format!("{:.4} {bottom:.4} {:.4} {:.4} re W n ", cell.x, cell.width, cell.height),
        false => String::new(),
    };
    format!("q {clip}{} cm /{name} Do Q\n", m.map(|n| format!("{n:.4}")).join(" "))
}

/// A JPEG goes in as it is, without its metadata: nothing is lost and the file stays small.
/// None for other files, and for JPEGs that a PDF cannot hold or show right (CMYK, 12 bits).
fn photo(path: &Path) -> Result<Option<Embedded>, Stop> {
    let Ok(mut file) = Jpeg::from_bytes(Bytes::from(fs::read(path)?)) else { return Ok(None) };
    let frame =
        file.segments().iter().find(|s| matches!(s.marker(), 0xC0..=0xC2)).map(|s| s.contents().clone());
    let Some([8, h1, h0, w1, w0, channels @ (1 | 3), ..]) = frame.as_deref() else { return Ok(None) };
    let (width, height) = (u16::from_be_bytes([*w1, *w0]).into(), u16::from_be_bytes([*h1, *h0]).into());
    decode(path, "jpg")?; // a damaged photo must not end up as a blank page
    let kind: &[u8] = if *channels == 1 { b"GRAY" } else { b"RGB " };
    let icc = file.icc_profile().filter(|p| p.get(16..20) == Some(kind)).map(Vec::from);
    let orientation =
        file.exif().and_then(|e| Orientation::from_exif_chunk(&e)).map_or(1, Orientation::to_exif);
    // APP0 and APP14 say how the colours are stored; the other APP segments and comments go.
    file.segments_mut().retain(|s| !matches!(s.marker(), 0xE1..=0xED | 0xEF | 0xFE));
    let data = file.encoder().bytes().into();
    Ok(Some(Embedded { data, filter: "DCTDecode", width, height, channels: *channels, icc, orientation }))
}

/// Any other image, without loss; transparent areas become white.
fn pixels(path: &Path, format: &str) -> Result<Embedded, Stop> {
    let picture = decode(path, format)?;
    let (width, height) = (picture.image.width(), picture.image.height());
    let mut png = Vec::new();
    let mut encoder = png::Encoder::new(&mut png, width, height);
    encoder.set_color(png::ColorType::Rgb);
    encoder.set_depth(png::BitDepth::Eight);
    encoder.set_filter(png::Filter::Adaptive);
    let mut writer = encoder.write_header().map_err(failed)?;
    writer.write_image_data(&on_white(&picture.image)).map_err(failed)?;
    writer.finish().map_err(failed)?;
    // The pixel data of a PNG is exactly what PDF calls Flate with predictor 15.
    let png = Png::from_bytes(png.into()).map_err(failed)?;
    let data = png.chunks_by_type(*b"IDAT").flat_map(|c| c.contents().iter().copied()).collect();
    Ok(Embedded { data, filter: "FlateDecode", width, height, channels: 3, icc: picture.icc, orientation: 1 })
}

// --- Drawing pages ----------------------------------------------------------------

/// Opens a PDF to show it.
pub fn open(path: &Path) -> Result<Pdf, Stop> {
    let data = fs::read(path)?;
    let pdf = guarded(|| {
        Pdf::new(data).map_err(|e| match e {
            LoadPdfError::Decryption(_) => Stop::code("pdf_encrypted"),
            LoadPdfError::Invalid => unreadable("not a PDF"),
        })
    })?;
    if pdf.pages().is_empty() {
        return Err(unreadable("no pages"));
    }
    Ok(pdf)
}

pub enum Scale {
    Dpi(u32),
    /// The longest side in pixels.
    Side(u32),
}

/// Draws a page on white. Pages of the same PDF can share `cache`.
pub fn draw<'a>(page: &'a Page<'a>, cache: &RenderCache<'a>, scale: Scale) -> Result<DynamicImage, Stop> {
    let (width, height) = page.render_dimensions();
    let longest = width.max(height).max(1.0);
    let scale = match scale {
        Scale::Dpi(dpi) => (dpi as f32 / 72.0).min(MAX_SIDE / longest),
        Scale::Side(side) => side as f32 / longest,
    };
    // The renderer rounds down; a little more than the wanted whole number is safe.
    let factor = |side: f32| ((side * scale).round().max(1.0) + 0.01) / side.max(0.01);
    let settings = PixmapSettings { x_scale: factor(width), y_scale: factor(height), bg_color: WHITE };
    guarded(|| {
        let pixels = hayro::render(
            page,
            cache,
            &InterpreterSettings::default(),
            &RenderSettings::default(),
            &settings,
        );
        let rgb =
            pixels.data_as_u8_slice().as_chunks::<4>().0.iter().flat_map(|p| [p[0], p[1], p[2]]).collect();
        let image = RgbImage::from_raw(pixels.width().into(), pixels.height().into(), rgb);
        Ok(image.ok_or(Stop::code("too_large"))?.into())
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reads_page_numbers() {
        assert_eq!(parse_pages("1-3, 5", 5), Some(vec![0, 1, 2, 4]));
        assert_eq!(parse_pages("3-1", 3), Some(vec![2, 1, 0]));
        for bad in ["", ",", "0", "6", "1-6", "a", "-2", "1-2-3"] {
            assert_eq!(parse_pages(bad, 5), None, "{bad}");
        }
    }

    #[test]
    fn puts_images_in_the_middle_of_the_cell() {
        let cell = Cell { image: 0, x: 10.0, y: 20.0, width: 100.0, height: 100.0 };
        let draw = place((100.0, 50.0), &cell, 500.0, false, 1, "I0");
        assert_eq!(draw, "q 100.0000 0.0000 0.0000 50.0000 10.0000 405.0000 cm /I0 Do Q\n");
        let draw = place((200.0, 100.0), &cell, 500.0, true, 1, "I1");
        let clip = "10.0000 380.0000 100.0000 100.0000 re W n";
        assert_eq!(draw, format!("q {clip} 200.0000 0.0000 0.0000 100.0000 -40.0000 380.0000 cm /I1 Do Q\n"));
    }

    #[test]
    fn four_turns_change_nothing() {
        for orientation in 1..=8 {
            assert_eq!(turned(orientation, 4), orientation);
            assert_eq!(turned(turned(orientation, 1), 3), orientation);
        }
        assert_eq!([0, 1, 2, 3].map(|turns| turned(1, turns)), [1, 6, 3, 8]);
    }
}
