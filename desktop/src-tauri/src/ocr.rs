//! OCR: scanned PDFs and pictures to searchable PDFs, with the tesseract that ships inside the
//! app (desktop/tesseract/build.sh) and its English and Indonesian models.
//!
//! Each page is drawn with the page renderer (a picture is made into a one-page PDF first, as in
//! Images → PDF) and handed to tesseract as a grey PGM. Tesseract answers with a PDF page of
//! invisible text only (`textonly_pdf`), as large as the picture; that page is laid over the
//! original one, so the page itself is not encoded again. The same steps as the Android plugin.

use crate::{
    formats::Registry,
    installed,
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    outputs::{self, Stop},
    pdf::{self, Pick, Scale, Source},
    picture,
    sheet::{Orientation, Paper, Quality, Sheet},
    system,
};
use flate2::{write::ZlibEncoder, Compression};
use hayro::RenderCache;
use image::GrayImage;
use lopdf::{dictionary, Dictionary, Document, Object, ObjectId, Stream};
use serde::Deserialize;
use std::{
    collections::BTreeMap,
    env,
    fs::{self, File},
    io::{BufWriter, Write},
    path::{Path, PathBuf},
    process::{Command, Stdio},
    sync::OnceLock,
    thread,
    time::Duration,
};

/// Scans are read at this resolution: what tesseract reads best.
const DPI: u32 = 300;
/// A picture made into a page is 96 dpi (0.75 pt a pixel): drawn at its own size.
const PICTURE_DPI: u32 = 96;

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Language {
    English,
    Indonesian,
    Both,
}

impl Language {
    /// What tesseract calls it.
    pub fn code(self) -> &'static str {
        match self {
            Self::English => "eng",
            Self::Indonesian => "ind",
            Self::Both => "eng+ind",
        }
    }
}

// --- The program and its models ---------------------------------------------------

static MODELS: OnceLock<PathBuf> = OnceLock::new();

/// Where the app keeps its resources; the models are in "tessdata" there. Set once at start.
pub fn set_resources(dir: PathBuf) {
    let _ = MODELS.set(dir.join("tessdata"));
}

/// Next to the app, or, for tests and `tauri dev`, a few folders up from it.
fn near_app(name: &str) -> Option<PathBuf> {
    let app = env::current_exe().ok()?;
    let folders = app.ancestors().skip(1).take(if cfg!(test) { 6 } else { 1 });
    folders.map(|dir| dir.join(name)).find(|p| p.exists())
}

fn bundled() -> Option<PathBuf> {
    near_app(&format!("filekit-tesseract{}", env::consts::EXE_SUFFIX))
}

/// For Settings: FileKit's own tesseract, and one installed on the computer.
pub fn engine() -> installed::Engine {
    installed::Engine { bundled: bundled().is_some(), installed: installed::find("tesseract") }
}

/// FileKit's own tesseract, or else an installed one. Tests use only the bundled one.
fn program() -> Result<PathBuf, Stop> {
    let theirs = || if cfg!(test) { None } else { installed::find("tesseract") };
    bundled().or_else(theirs).ok_or(Stop::code("ocr_engine"))
}

/// FileKit's own models, or else those of an installed tesseract.
fn models() -> Result<PathBuf, Stop> {
    let has = |dir: &PathBuf| dir.join("eng.traineddata").is_file();
    let found = MODELS.get().filter(|dir| has(dir)).cloned().or_else(|| near_app("tessdata"));
    let theirs = || {
        let program = installed::find("tesseract").filter(|_| !cfg!(test))?;
        installed::tessdata_folders(&program).into_iter().find(has)
    };
    found.or_else(theirs).ok_or(Stop::code("ocr_engine"))
}

/// Whether OCR can run: the program and both models are there.
pub fn available() -> bool {
    program().is_ok() && models().is_ok_and(|dir| dir.join("ind.traineddata").is_file())
}

// --- Reading one page -------------------------------------------------------------

/// Grey PGM (P5): Leptonica reads it without any image library.
fn write_pgm(image: &GrayImage, path: &Path) -> Result<(), Stop> {
    let mut out = BufWriter::new(File::create(path)?);
    write!(out, "P5\n{} {}\n255\n", image.width(), image.height())?;
    out.write_all(image.as_raw())?;
    Ok(out.flush()?)
}

/// The tesseract command line, the same as the Android plugin's (Tesseract.kt).
fn arguments(
    input: &Path,
    base: &Path,
    models: &Path,
    language: Language,
    dpi: u32,
    text: bool,
) -> Vec<String> {
    let mut args: Vec<String> = vec![
        input.to_string_lossy().into_owned(),
        base.to_string_lossy().into_owned(),
        "--tessdata-dir".into(),
        models.to_string_lossy().into_owned(),
        "-l".into(),
        language.code().into(),
        // tessdata_fast has only the LSTM engine.
        "--oem".into(),
        "1".into(),
        "--dpi".into(),
        dpi.clamp(70, 1200).to_string(),
    ];
    for option in ["tessedit_create_pdf=1", "textonly_pdf=1"] {
        args.extend(["-c".into(), option.into()]);
    }
    if text {
        args.extend(["-c".into(), "tessedit_create_txt=1".into()]);
    }
    args
}

/// Reads one page picture. Returns tesseract's text-only PDF and, with `text`, what it read.
fn read_page(
    image: &GrayImage,
    dpi: u32,
    language: Language,
    text: bool,
    work: &Path,
    ctx: &JobContext,
) -> Result<(Document, Option<String>), Stop> {
    let (program, models) = (program()?, models()?);
    let input = work.join("page.pgm");
    write_pgm(image, &input)?;
    let base = work.join("page");
    let mut command = Command::new(program);
    command.args(arguments(&input, &base, &models, language, dpi, text));
    command.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::piped());
    system::separate(&mut command);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x0800_0000); // CREATE_NO_WINDOW: no console pops up
    }
    let mut child = command.spawn()?;
    let mut stderr = child.stderr.take();
    let said = thread::spawn(move || {
        let mut said = String::new();
        if let Some(err) = stderr.as_mut() {
            let _ = std::io::Read::read_to_string(err, &mut said);
        }
        said
    });
    let status = loop {
        if let Some(status) = child.try_wait()? {
            break status;
        }
        if let Err(cancelled) = ctx.check_cancelled() {
            let _ = child.kill();
            let _ = child.wait();
            return Err(cancelled.into());
        }
        thread::sleep(Duration::from_millis(50));
    };
    let said = said.join().unwrap_or_default();
    let _ = fs::remove_file(&input);
    if !status.success() {
        let last = said.lines().rev().find(|l| !l.trim().is_empty()).unwrap_or_default();
        return Err(Stop::Problem("ocr_failed", last.to_string()));
    }
    let layer =
        Document::load(base.with_extension("pdf")).map_err(|e| Stop::Problem("ocr_failed", e.to_string()))?;
    let read =
        if text { Some(fs::read_to_string(base.with_extension("txt")).unwrap_or_default()) } else { None };
    let _ = fs::remove_file(base.with_extension("pdf"));
    let _ = fs::remove_file(base.with_extension("txt"));
    Ok((layer, read))
}

// --- Laying the text over the page ------------------------------------------------

fn number(doc: &Document, value: &Object) -> Option<f64> {
    let value = doc.dereference(value).ok()?.1;
    value.as_float_f64().ok()
}

fn page_box(doc: &Document, page: &Dictionary, key: &[u8]) -> Option<[f64; 4]> {
    let value = doc.dereference(page.get(key).ok()?).ok()?.1;
    let n: Vec<f64> = value.as_array().ok()?.iter().filter_map(|v| number(doc, v)).collect();
    let [a, b, c, d] = n[..] else { return None };
    Some([a.min(c), b.min(d), a.max(c), b.max(d)])
}

/// The part of the page that shows: CropBox within MediaBox.
fn visible_box(doc: &Document, page: &Dictionary) -> [f64; 4] {
    let media = page_box(doc, page, b"MediaBox").unwrap_or([0.0, 0.0, 612.0, 792.0]);
    let Some(crop) = page_box(doc, page, b"CropBox") else { return media };
    let b = [crop[0].max(media[0]), crop[1].max(media[1]), crop[2].min(media[2]), crop[3].min(media[3])];
    if b[2] > b[0] && b[3] > b[1] {
        b
    } else {
        media
    }
}

/// Width and height as the page shows, turned by `rotation` degrees.
fn shown(b: [f64; 4], rotation: i64) -> (f64, f64) {
    let (w, h) = (b[2] - b[0], b[3] - b[1]);
    if rotation % 180 == 0 {
        (w, h)
    } else {
        (h, w)
    }
}

/// The cm matrix that maps a layer of `w` × `h` (origin at its lower left) onto `b` of a page
/// turned clockwise by `rotation` degrees. The same as TextLayer.matrix on Android.
fn matrix(b: [f64; 4], rotation: i64, w: f64, h: f64) -> [f64; 6] {
    let [x0, y0, x1, y1] = b;
    let (sw, sh) = shown(b, rotation);
    let (su, sv) = (sw / w, sh / h);
    match rotation.rem_euclid(360) {
        90 => [0.0, su, -sv, 0.0, x1, y0],
        180 => [-su, 0.0, 0.0, -sv, x1, y1],
        270 => [0.0, -su, sv, 0.0, x0, y1],
        _ => [su, 0.0, 0.0, sv, x0, y0],
    }
}

fn rotation(doc: &Document, page: &Dictionary) -> i64 {
    page.get(b"Rotate").ok().and_then(|r| number(doc, r)).unwrap_or(0.0) as i64
}

fn deflated(data: &[u8]) -> Result<Vec<u8>, Stop> {
    let mut z = ZlibEncoder::new(Vec::new(), Compression::best());
    z.write_all(data)?;
    Ok(z.finish()?)
}

/// Draws the first page of `layer` over page `page_id` of `doc`, as a form XObject. The page's
/// own drawing is wrapped in q/Q, so whatever state it leaves behind cannot move the layer.
fn overlay(doc: &mut Document, page_id: ObjectId, mut layer: Document) -> Result<(), Stop> {
    let bad = |what: &str| Stop::Problem("ocr_failed", what.to_string());
    // The layer's objects get ids after those of `doc`, then move over, except its page tree.
    layer.renumber_objects_with(doc.max_id + 1);
    let layer_page = layer.page_iter().next().ok_or(bad("no page in the text layer"))?;
    let ldict = layer.get_dictionary(layer_page).map_err(|_| bad("no page in the text layer"))?.clone();
    let lbox = page_box(&layer, &ldict, b"MediaBox").ok_or(bad("no size"))?;
    let content = layer.get_page_content(layer_page);
    let mut skip = vec![layer_page];
    if let Ok(Object::Reference(parent)) = ldict.get(b"Parent") {
        skip.push(*parent);
    }
    if let Ok(Object::Reference(root)) = layer.trailer.get(b"Root") {
        skip.push(*root);
    }
    for (id, object) in std::mem::take(&mut layer.objects) {
        if !skip.contains(&id) {
            doc.max_id = doc.max_id.max(id.0);
            doc.objects.insert(id, object);
        }
    }
    let mut form = dictionary! {
        "Type" => "XObject", "Subtype" => "Form", "Filter" => "FlateDecode",
        "BBox" => lbox.iter().map(|&v| Object::Real(v)).collect::<Vec<_>>(),
        "Matrix" => [1.0, 0.0, 0.0, 1.0, -lbox[0], -lbox[1]].iter().map(|&v| Object::Real(v)).collect::<Vec<_>>(),
    };
    if let Ok(resources) = ldict.get(b"Resources") {
        form.set("Resources", resources.clone());
    }
    let form = doc.add_object(Stream::new(form, deflated(&content)?));

    let page = doc.get_dictionary(page_id).map_err(|_| bad("page"))?.clone();
    let m = matrix(visible_box(doc, &page), rotation(doc, &page), lbox[2] - lbox[0], lbox[3] - lbox[1]);
    // The page's resources as a dictionary of its own: the old one may be shared with other pages.
    let mut resources = match page.get(b"Resources") {
        Ok(r) => doc.dereference(r).ok().and_then(|(_, r)| r.as_dict().ok().cloned()).unwrap_or_default(),
        Err(_) => Dictionary::new(),
    };
    let mut xobjects = match resources.get(b"XObject") {
        Ok(x) => doc.dereference(x).ok().and_then(|(_, x)| x.as_dict().ok().cloned()).unwrap_or_default(),
        Err(_) => Dictionary::new(),
    };
    let mut name = String::from("FkText");
    while xobjects.has(name.as_bytes()) {
        name.push('x');
    }
    xobjects.set(name.clone(), form);
    resources.set("XObject", xobjects);
    let numbers = m.iter().map(|v| format!("{v:.4}")).collect::<Vec<_>>().join(" ");
    let before = doc.add_object(Stream::new(Dictionary::new(), b"q\n".to_vec()));
    let after = doc.add_object(Stream::new(
        Dictionary::new(),
        format!("\nQ\nq {numbers} cm /{name} Do Q\n").into_bytes(),
    ));
    let mut contents: Vec<Object> = vec![before.into()];
    match page.get(b"Contents") {
        Ok(Object::Array(items)) => contents.extend(items.iter().cloned()),
        Ok(other) => match doc.dereference(other) {
            Ok((_, Object::Array(items))) => contents.extend(items.iter().cloned()),
            _ => contents.push(other.clone()),
        },
        Err(_) => {}
    }
    contents.push(after.into());
    let page = doc.get_dictionary_mut(page_id).map_err(|_| bad("page"))?;
    page.set("Resources", resources);
    page.set("Contents", contents);
    Ok(())
}

// --- The job ----------------------------------------------------------------------

pub struct OcrTask {
    pub sources: Vec<PathBuf>,
    pub language: Language,
    /// Also "name (OCR).txt".
    pub text: bool,
}

impl Task for OcrTask {
    fn kind(&self) -> &'static str {
        "ocr"
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    fn options(&self) -> BTreeMap<String, String> {
        let mut options = BTreeMap::from([("languages".to_string(), self.language.code().to_string())]);
        if self.text {
            options.insert("txt".into(), "true".into());
        }
        options
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let count = self.sources.len();
        for (index, source) in self.sources.iter().enumerate() {
            let name = outputs::file_name(source);
            let progress = |page: usize, pages: usize| {
                ctx.report(Progress {
                    file_index: index,
                    file_count: count,
                    file_name: if pages == 0 { name.clone() } else { format!("{name} {page}/{pages}") },
                    overall: (index as f64 + if pages == 0 { 0.0 } else { page as f64 / pages as f64 })
                        / count as f64,
                });
            };
            progress(0, 0);
            let work = ctx.workspace.join(format!("ocr-{index}"));
            let done = fs::create_dir_all(&work)
                .map_err(Stop::from)
                .and_then(|()| self.one(source, &name, &work, ctx, &progress));
            let _ = fs::remove_dir_all(&work);
            match done {
                Ok(made) => result.outputs.extend(made),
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

impl OcrTask {
    fn one(
        &self,
        source: &Path,
        name: &str,
        work: &Path,
        ctx: &JobContext,
        progress: &dyn Fn(usize, usize),
    ) -> Result<Vec<PathBuf>, Stop> {
        ctx.check_cancelled()?;
        let format = Registry::get().format_of(name).ok_or(Stop::code("ocr_not_scannable"))?;
        let scanned = format.id == "pdf";
        if !scanned && format.kind != "image" {
            return Err(Stop::code("ocr_not_scannable"));
        }
        if !available() {
            return Err(Stop::code("ocr_engine"));
        }
        let pdf_path = if scanned {
            source.to_path_buf()
        } else {
            let path = work.join("picture.pdf");
            let size = outputs::guarded("unreadable", || Ok(picture::size(source, &format.id)?))?;
            let image = Source { path: source, format: &format.id, turns: 0, size };
            let sheet = Sheet {
                paper: Paper::Fit,
                per_sheet: 1,
                columns: 0,
                orientation: Orientation::Auto,
                fill: false,
                margin: 0.0,
                gap: 0.0,
                quality: Quality::Original,
            };
            pdf::from_images(File::create(&path)?, &[image], &sheet, |_| Ok(()))?;
            path
        };
        let original = pdf::load(&pdf_path)?;
        let pages = original.page_iter().count();
        let picks: Vec<Pick> = (0..pages).map(|page| Pick { doc: 0, page, rotation: 0 }).collect();
        let mut doc = pdf::assemble(&[original], &picks)?;
        let page_ids: Vec<ObjectId> = doc.page_iter().collect();

        let drawn = pdf::open(&pdf_path)?;
        if drawn.pages().len() != page_ids.len() {
            return Err(Stop::Problem("pdf_unreadable", "page count".into()));
        }
        let cache = RenderCache::new();
        let mut text = String::new();
        progress(0, pages);
        for (index, page) in drawn.pages().iter().enumerate() {
            ctx.check_cancelled()?;
            let image =
                pdf::draw(page, &cache, Scale::Dpi(if scanned { DPI } else { PICTURE_DPI }))?.to_luma8();
            // The resolution tesseract is told: of the page itself, or a usual one for a photo.
            let dpi = if scanned {
                let dict = doc.get_dictionary(page_ids[index]).map_err(|_| Stop::code("pdf_unreadable"))?;
                let (w, _) = shown(visible_box(&doc, dict), rotation(&doc, dict));
                (f64::from(image.width()) * 72.0 / w.max(1.0)) as u32
            } else {
                DPI
            };
            let (layer, read) = read_page(&image, dpi, self.language, self.text, work, ctx)?;
            overlay(&mut doc, page_ids[index], layer)?;
            if let Some(read) = read {
                text.push_str(&read);
            }
            progress(index + 1, pages);
        }
        ctx.check_cancelled()?;
        let stem = outputs::stem(source);
        let mut made =
            vec![outputs::create(source, &format!("{stem} (OCR).pdf"), |file| pdf::write(&mut doc, file))?];
        if self.text {
            match outputs::save(source, &format!("{stem} (OCR).txt"), text.as_bytes()) {
                Ok(path) => made.push(path),
                Err(stop) => {
                    made.iter().for_each(|p| drop(fs::remove_file(p)));
                    return Err(stop);
                }
            }
        }
        Ok(made)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;
    use std::sync::atomic::AtomicBool;

    /// CI has tesseract on every system; elsewhere the tests that need it do nothing.
    fn installed() -> bool {
        let found = available();
        assert!(found || env::var_os("FILEKIT_NEEDS_OCR").is_none(), "no tesseract or models");
        found
    }

    fn run(sources: Vec<PathBuf>, language: Language, text: bool, work: &Path) -> JobResult {
        let cancelled = AtomicBool::new(false);
        let report = |_: Progress| {};
        let ctx = JobContext::for_test(work, &cancelled, &report);
        let mut task = OcrTask { sources, language, text };
        task.run(&ctx).unwrap_or_else(|_| panic!("cancelled"))
    }

    /// The text that the text layers of `pdf` hold: tesseract writes each word as UTF-16BE hex.
    fn layer_text(pdf: &Path) -> String {
        let doc = Document::load(pdf).unwrap();
        let mut words = Vec::new();
        for object in doc.objects.values() {
            let Ok(stream) = object.as_stream() else { continue };
            if !stream.dict.get(b"Subtype").is_ok_and(|s| s.as_name().is_ok_and(|n| n == b"Form")) {
                continue;
            }
            let data = stream.decompressed_content().unwrap_or_else(|_| stream.content.clone());
            let data = String::from_utf8_lossy(&data);
            for part in data.split('<').skip(1) {
                let hex = part.split('>').next().unwrap_or_default();
                let units: Vec<u16> = (0..hex.len() / 4)
                    .filter_map(|i| u16::from_str_radix(&hex[i * 4..i * 4 + 4], 16).ok())
                    .collect();
                words.push(String::from_utf16_lossy(&units));
            }
        }
        words.join(" ")
    }

    /// What pdftotext reads, if it is installed.
    fn pdftotext(pdf: &Path) -> Option<String> {
        let out = Command::new("pdftotext").arg(pdf).arg("-").output().ok()?;
        out.status.success().then(|| String::from_utf8_lossy(&out.stdout).into_owned())
    }

    /// A picture of two lines of known words, drawn from an SVG with the system's fonts.
    fn picture_of_words(t: &TempDir) -> PathBuf {
        let svg = t.file(
            "words.svg",
            r#"<svg xmlns="http://www.w3.org/2000/svg" width="1800" height="520">
<rect width="1800" height="520" fill="white"/>
<text x="80" y="170" font-family="DejaVu Sans, Arial, Helvetica, sans-serif" font-size="64">FileKit reads scanned pages</text>
<text x="80" y="330" font-family="DejaVu Sans, Arial, Helvetica, sans-serif" font-size="64">Dokumen ini bisa dicari</text>
</svg>"#,
        );
        let picture = picture::decode(&svg, "svg").unwrap();
        let png = t.path().join("words.png");
        picture.image.to_rgb8().save(&png).unwrap();
        png
    }

    #[test]
    fn lays_the_layer_on_what_shows_turned_like_it() {
        let b = [50.0, 50.0, 350.0, 450.0];
        let apply = |m: [f64; 6], x: f64, y: f64| (m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5]);
        let want = [
            (0, (50.0, 50.0), (350.0, 450.0)),
            (90, (350.0, 50.0), (50.0, 450.0)),
            (180, (350.0, 450.0), (50.0, 50.0)),
            (270, (50.0, 450.0), (350.0, 50.0)),
        ];
        for (turn, low, high) in want {
            let (w, h) = shown(b, turn);
            let m = matrix(b, turn, w * 4.0, h * 4.0);
            let near = |a: (f64, f64), b: (f64, f64)| (a.0 - b.0).abs() < 1e-6 && (a.1 - b.1).abs() < 1e-6;
            assert!(near(apply(m, 0.0, 0.0), low), "{turn}");
            assert!(near(apply(m, w * 4.0, h * 4.0), high), "{turn}");
        }
    }

    #[test]
    fn keeps_the_page_and_adds_the_layer() {
        let mut doc = Document::with_version("1.7");
        let pages = doc.new_object_id();
        let own_form = doc.add_object(Stream::new(
            dictionary! { "Type" => "XObject", "Subtype" => "Form" },
            b"0 0 9 9 re f".to_vec(),
        ));
        let content = doc.add_object(Stream::new(Dictionary::new(), b"1 0 0 rg 0 0 50 50 re f".to_vec()));
        let page = doc.add_object(dictionary! {
            "Type" => "Page", "Parent" => pages, "MediaBox" => [0, 0, 400, 500].map(Object::Integer).to_vec(),
            "Rotate" => 90, "Contents" => content, "Resources" => dictionary! { "XObject" => dictionary! { "FkText" => own_form } },
        });
        doc.objects.insert(
            pages,
            dictionary! { "Type" => "Pages", "Kids" => vec![Object::from(page)], "Count" => 1 }.into(),
        );
        let catalog = doc.add_object(dictionary! { "Type" => "Catalog", "Pages" => pages });
        doc.trailer.set("Root", catalog);

        let mut layer = Document::with_version("1.7");
        let lpages = layer.new_object_id();
        let font = layer
            .add_object(dictionary! { "Type" => "Font", "Subtype" => "Type1", "BaseFont" => "Helvetica" });
        let text = layer.add_object(Stream::new(
            Dictionary::new(),
            b"BT 3 Tr /F 20 Tf 10 10 Td (HIDDEN WORDS) Tj ET".to_vec(),
        ));
        let lpage = layer.add_object(dictionary! {
            "Type" => "Page", "Parent" => lpages, "MediaBox" => [0, 0, 2000, 1600].map(Object::Integer).to_vec(),
            "Contents" => text, "Resources" => dictionary! { "Font" => dictionary! { "F" => font } },
        });
        layer.objects.insert(
            lpages,
            dictionary! { "Type" => "Pages", "Kids" => vec![Object::from(lpage)], "Count" => 1 }.into(),
        );
        let lcatalog = layer.add_object(dictionary! { "Type" => "Catalog", "Pages" => lpages });
        layer.trailer.set("Root", lcatalog);

        overlay(&mut doc, page, layer).unwrap();
        let t = TempDir::new();
        let out = t.path().join("out.pdf");
        pdf::write(&mut doc, File::create(&out).unwrap()).unwrap();
        let doc = Document::load(&out).unwrap();
        let page = doc.page_iter().next().unwrap();
        let dict = doc.get_dictionary(page).unwrap();
        let resources = doc.dereference(dict.get(b"Resources").unwrap()).unwrap().1.as_dict().unwrap();
        let xobjects = doc.dereference(resources.get(b"XObject").unwrap()).unwrap().1.as_dict().unwrap();
        assert!(xobjects.has(b"FkText") && xobjects.has(b"FkTextx"), "the page's own form keeps its name");
        assert_eq!(doc.get_page_contents(page).len(), 3);
        let drawing = String::from_utf8_lossy(&doc.get_page_content(page)).into_owned();
        assert!(drawing.starts_with("q\n") && drawing.contains("/FkTextx Do"), "{drawing}");
        if let Some(read) = pdftotext(&out) {
            assert!(read.contains("HIDDEN WORDS"), "{read}");
        }
    }

    #[test]
    fn makes_a_picture_and_a_pdf_searchable() {
        if !installed() {
            return;
        }
        let t = TempDir::new();
        let png = picture_of_words(&t);
        // The same picture as the page of a scanned PDF.
        let scan = t.path().join("scan.pdf");
        let size = picture::size(&png, "png").unwrap();
        let sheet = Sheet {
            paper: Paper::A4,
            per_sheet: 1,
            columns: 0,
            orientation: Orientation::Landscape,
            fill: false,
            margin: 10.0,
            gap: 0.0,
            quality: Quality::Original,
        };
        pdf::from_images(
            File::create(&scan).unwrap(),
            &[Source { path: &png, format: "png", turns: 0, size }],
            &sheet,
            |_| Ok(()),
        )
        .unwrap();
        let work = t.path().join("work");
        fs::create_dir_all(&work).unwrap();
        let result = run(vec![png.clone(), scan.clone()], Language::Both, true, &work);
        assert!(result.errors.is_empty(), "{:?}", result.errors.iter().map(|e| &e.code).collect::<Vec<_>>());
        let names: Vec<String> = result.outputs.iter().map(|p| outputs::file_name(p)).collect();
        assert_eq!(names, ["words (OCR).pdf", "words (OCR).txt", "scan (OCR).pdf", "scan (OCR).txt"]);
        let words = ["FileKit", "reads", "scanned", "pages", "Dokumen", "ini", "bisa", "dicari"];
        for output in &result.outputs {
            let found = if output.extension().is_some_and(|e| e == "txt") {
                fs::read_to_string(output).unwrap()
            } else {
                // Only the text layer can hold words: the pages are pictures.
                let mut found = layer_text(output);
                if let Some(read) = pdftotext(output) {
                    found = read;
                }
                found
            };
            for word in words {
                assert!(found.contains(word), "'{word}' not in {}: {found}", outputs::file_name(output));
            }
        }
        // The page is the same picture as before, not drawn again.
        let made = Document::load(&result.outputs[2]).unwrap();
        let images = made.objects.values().filter(|o| {
            o.as_stream()
                .is_ok_and(|s| s.dict.get(b"Subtype").is_ok_and(|n| n.as_name().is_ok_and(|n| n == b"Image")))
        });
        assert_eq!(images.count(), 1);
        assert!(fs::read_dir(&work).unwrap().next().is_none(), "the working folder is left empty");
    }

    #[test]
    fn refuses_what_it_cannot_read() {
        let t = TempDir::new();
        let notes = t.file("notes.txt", "hello");
        let work = t.path().join("work");
        fs::create_dir_all(&work).unwrap();
        let result = run(vec![notes], Language::English, false, &work);
        assert!(result.outputs.is_empty());
        assert_eq!(result.errors[0].code, "ocr_not_scannable");
    }
}
