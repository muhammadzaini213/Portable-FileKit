//! The PDF tools as jobs: images to PDF and back, merge, split, change pages, and compress.
//! Everything is written to new files.

use crate::{
    formats::Registry,
    fs::OpError,
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    outputs::{self, Stop},
    pdf::{self, Allow, Pick, Scale, Source},
    picture::{self, encode, Edit, Level, Settings},
    redact::{self, Redaction},
    sheet::Sheet,
    stamp::{self, Stamp},
    trash::Trash,
};
use base64::{prelude::BASE64_STANDARD, Engine};
use hayro::{hayro_syntax::Pdf, RenderCache};
use image::DynamicImage;
use serde::Deserialize;
use std::{
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, PoisonError},
};

const PAGE_QUALITY: u8 = 90;
const PREVIEW_QUALITY: u8 = 80;

/// A page of the page editor: its index in the source, and extra rotation in degrees.
#[derive(Clone, Copy, Debug, Deserialize)]
pub struct PageEdit {
    pub page: usize,
    pub rotation: i64,
}

#[derive(Clone, Debug)]
pub enum Split {
    /// A new file after this many pages.
    Every(usize),
    /// One file with these pages.
    Extract(Vec<usize>),
}

pub enum Tool {
    FromImages {
        sheet: Sheet,
        /// For each source: quarter turns to the right.
        turns: Vec<u32>,
        /// The name of the PDF without its extension; empty for one made from the first image.
        name: String,
    },
    ToImages {
        dpi: u32,
        format: String,
    },
    Merge,
    Pages(Vec<PageEdit>),
    Split(Split),
    /// Without `trash` the original stays; with it, the original goes there and the result takes its name.
    Compress {
        level: Level,
        greyscale: bool,
        keep_metadata: bool,
        trash: Option<Arc<Mutex<Trash>>>,
    },
    /// Passwords stay in memory; they never get into the history.
    Protect {
        open: String,
        owner: String,
        allow: Allow,
    },
    Unlock {
        password: String,
    },
    /// Page numbers, a watermark or a signature.
    Stamp(Stamp),
    /// Takes away what is under boxes and found words.
    Redact(Redaction),
}

pub struct PdfTask {
    pub sources: Vec<PathBuf>,
    pub tool: Tool,
}

impl Task for PdfTask {
    fn kind(&self) -> &'static str {
        match self.tool {
            Tool::FromImages { .. } => "images_to_pdf",
            Tool::ToImages { .. } => "pdf_to_images",
            Tool::Merge => "merge_pdf",
            Tool::Pages(_) => "pdf_edit",
            Tool::Split(_) => "split_pdf",
            Tool::Compress { .. } => "compress_pdf",
            Tool::Protect { .. } => "protect_pdf",
            Tool::Unlock { .. } => "unlock_pdf",
            Tool::Stamp(Stamp::Numbers(_)) => "number_pdf",
            Tool::Stamp(Stamp::Watermark(_) | Stamp::Picture(_)) => "watermark_pdf",
            Tool::Stamp(Stamp::Signature(_)) => "sign_pdf",
            Tool::Redact(_) => "redact_pdf",
        }
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    fn options(&self) -> BTreeMap<String, String> {
        BTreeMap::new()
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let done = match &self.tool {
            Tool::FromImages { sheet, turns, name } => {
                self.images_to_pdf(sheet, turns, name, ctx, &mut result)
            }
            Tool::Merge => self.merge(ctx, &mut result),
            _ => self.each(ctx, &mut result),
        };
        match done {
            Ok(()) => Ok(result),
            Err(Stop::Problem(code, detail)) => {
                let name = self.sources.first().map(|p| outputs::file_name(p)).unwrap_or_default();
                result.errors.push(JobError::new(name, code, detail));
                Ok(result)
            }
            Err(Stop::Cancelled) => {
                // Results of a cancelled job are not kept, unless the original is already gone.
                if !matches!(self.tool, Tool::Compress { trash: Some(_), .. }) {
                    result.outputs.iter().for_each(|o| drop(fs::remove_file(o)));
                }
                Err(Cancelled)
            }
        }
    }
}

impl PdfTask {
    /// `part` of the work on file `index` is done.
    fn report(&self, ctx: &JobContext, index: usize, part: f64) -> Result<(), Stop> {
        ctx.check_cancelled()?;
        let count = self.sources.len();
        ctx.report(Progress {
            file_index: index,
            file_count: count,
            file_name: outputs::file_name(&self.sources[index]),
            overall: (index as f64 + part) / count as f64,
        });
        Ok(())
    }

    fn images_to_pdf(
        &self,
        sheet: &Sheet,
        turns: &[u32],
        name: &str,
        ctx: &JobContext,
        result: &mut JobResult,
    ) -> Result<(), Stop> {
        let registry = Registry::get();
        let (mut images, mut positions) = (Vec::new(), Vec::new());
        for (index, source) in self.sources.iter().enumerate() {
            ctx.check_cancelled()?;
            let file = outputs::file_name(source);
            let Some(format) = registry.format_of(&file).filter(|f| f.kind == "image") else {
                result.errors.push(JobError::new(file, "not_an_image", ""));
                continue;
            };
            let format = format.id.as_str();
            match outputs::guarded("unreadable", || Ok(picture::size(source, format)?)) {
                Ok(size) => {
                    let turns = turns.get(index).copied().unwrap_or(0);
                    images.push(Source { path: source, format, turns, size });
                    positions.push(index);
                }
                // A PDF with a page missing would go unnoticed.
                Err(Stop::Problem(code, detail)) => {
                    result.errors.push(JobError::new(file, code, detail));
                    return Ok(());
                }
                Err(stop) => return Err(stop),
            }
        }
        let Some(first) = images.first() else { return Ok(()) };
        let more = if images.len() > 1 { " (images)" } else { "" };
        let own = format!("{}{more}", outputs::stem(first.path));
        let name = format!("{}.pdf", if name.is_empty() { &own } else { name });
        let current = std::cell::Cell::new(0);
        let made = outputs::create(first.path, &name, |file| {
            pdf::from_images(file, &images, sheet, |index| {
                current.set(positions[index]);
                self.report(ctx, positions[index], 0.0)
            })
        });
        match made {
            Ok(output) => result.outputs.push(output),
            // Name the image that is the problem, not the first one.
            Err(Stop::Problem(code, detail)) => {
                let name = outputs::file_name(&self.sources[current.get()]);
                result.errors.push(JobError::new(name, code, detail));
            }
            Err(stop) => return Err(stop),
        }
        Ok(())
    }

    /// A PDF that cannot be opened is left out and named; nothing is made from fewer than two.
    fn merge(&self, ctx: &JobContext, result: &mut JobResult) -> Result<(), Stop> {
        let (mut docs, mut picks) = (Vec::new(), Vec::new());
        for (index, source) in self.sources.iter().enumerate() {
            self.report(ctx, index, 0.0)?;
            match pdf::load(source) {
                Ok(doc) => {
                    let pages = doc.page_iter().count();
                    picks.extend((0..pages).map(|page| Pick { doc: docs.len(), page, rotation: 0 }));
                    docs.push(doc);
                }
                Err(Stop::Problem(code, detail)) => {
                    result.errors.push(JobError::new(outputs::file_name(source), code, detail));
                }
                Err(stop) => return Err(stop),
            }
        }
        if docs.len() < 2 {
            return Ok(());
        }
        let mut merged = pdf::assemble(&docs, &picks)?;
        drop(docs);
        ctx.check_cancelled()?;
        let first = &self.sources[0];
        let name = format!("{} (merged).pdf", outputs::stem(first));
        result.outputs.push(outputs::create(first, &name, |file| pdf::write(&mut merged, file))?);
        Ok(())
    }

    fn each(&self, ctx: &JobContext, result: &mut JobResult) -> Result<(), Stop> {
        for (index, source) in self.sources.iter().enumerate() {
            self.report(ctx, index, 0.0)?;
            let progress = |part: f64| self.report(ctx, index, part);
            let done = match &self.tool {
                Tool::ToImages { dpi, format } => {
                    to_images(source, *dpi, format, progress, &mut result.outputs)
                }
                Tool::Pages(edits) => {
                    let picks = edits.iter().map(|e| Pick { doc: 0, page: e.page, rotation: e.rotation });
                    take(source, "edited", &picks.collect::<Vec<_>>())
                        .map(|output| result.outputs.push(output))
                }
                Tool::Split(Split::Extract(pages)) => {
                    let picks = pages.iter().map(|&page| Pick { doc: 0, page, rotation: 0 });
                    take(source, "extracted", &picks.collect::<Vec<_>>())
                        .map(|output| result.outputs.push(output))
                }
                Tool::Split(Split::Every(pages)) => split(source, *pages, progress, &mut result.outputs),
                Tool::Compress { level, greyscale, keep_metadata, trash } => {
                    let made = compress(source, *level, *greyscale, *keep_metadata, ctx);
                    made.map(|output| {
                        result.outputs.push(match trash {
                            Some(trash) => outputs::replace(source, output, trash),
                            None => output,
                        });
                    })
                }
                Tool::Protect { open, owner, allow } => {
                    protect(source, open, owner, *allow).map(|output| result.outputs.push(output))
                }
                Tool::Unlock { password } => {
                    unlock(source, password).map(|output| result.outputs.push(output))
                }
                Tool::Stamp(stamp) => stamp_pdf(source, stamp).map(|output| result.outputs.push(output)),
                Tool::Redact(redaction) => {
                    redact_pdf(source, redaction).map(|output| result.outputs.push(output))
                }
                Tool::FromImages { .. } | Tool::Merge => unreachable!("these work on all files at once"),
            };
            match done {
                Ok(()) => {}
                Err(Stop::Problem(code, detail)) => {
                    result.errors.push(JobError::new(outputs::file_name(source), code, detail));
                }
                Err(stop) => return Err(stop),
            }
        }
        Ok(())
    }
}

/// A new PDF with some pages of `source`.
fn take(source: &Path, suffix: &str, picks: &[Pick]) -> Result<PathBuf, Stop> {
    let mut doc = pdf::assemble(&[pdf::load(source)?], picks)?;
    outputs::create(source, &format!("{} ({suffix}).pdf", outputs::stem(source)), |file| {
        pdf::write(&mut doc, file)
    })
}

/// `number` with as many digits as `count` has, so that file managers sort the files right.
fn numbered(number: usize, count: usize) -> String {
    format!("{number:0width$}", width = count.to_string().len())
}

fn split(
    source: &Path,
    pages: usize,
    progress: impl Fn(f64) -> Result<(), Stop>,
    results: &mut Vec<PathBuf>,
) -> Result<(), Stop> {
    let docs = [pdf::load(source)?];
    let count = docs[0].page_iter().count();
    let all: Vec<Pick> = (0..count).map(|page| Pick { doc: 0, page, rotation: 0 }).collect();
    let parts = all.chunks(pages.max(1));
    let total = parts.len();
    for (index, picks) in parts.enumerate() {
        progress(index as f64 / total as f64)?;
        let mut part = pdf::assemble(&docs, picks)?;
        let name = format!("{}-part-{}.pdf", outputs::stem(source), numbered(index + 1, total));
        results.push(outputs::create(source, &name, |file| pdf::write(&mut part, file))?);
    }
    Ok(())
}

fn to_images(
    source: &Path,
    dpi: u32,
    format: &str,
    progress: impl Fn(f64) -> Result<(), Stop>,
    results: &mut Vec<PathBuf>,
) -> Result<(), Stop> {
    let pdf = pdf::open(source)?;
    let count = pdf.pages().len();
    let cache = RenderCache::new();
    for (index, page) in pdf.pages().iter().enumerate() {
        progress(index as f64 / count as f64)?;
        let image = pdf::draw(page, &cache, Scale::Dpi(dpi))?;
        let bytes = encode(&image, format, Settings { quality: PAGE_QUALITY, longest_side: 0, colors: 0 })?;
        let name = format!("{}-page-{}.{format}", outputs::stem(source), numbered(index + 1, count));
        results.push(outputs::save(source, &name, &bytes)?);
    }
    Ok(())
}

fn compress(
    source: &Path,
    level: Level,
    greyscale: bool,
    keep_metadata: bool,
    ctx: &JobContext,
) -> Result<PathBuf, Stop> {
    let size = fs::metadata(source)?.len();
    let mut doc = pdf::load(source)?;
    pdf::compress(&mut doc, level, greyscale, keep_metadata, ctx)?;
    outputs::create(source, &format!("{} (compressed).pdf", outputs::stem(source)), |file| {
        pdf::write(&mut doc, &*file)?;
        if file.metadata()?.len() >= size {
            return Err(Stop::code("not_smaller"));
        }
        Ok(())
    })
}

fn protect(source: &Path, open: &str, owner: &str, allow: Allow) -> Result<PathBuf, Stop> {
    let mut doc = pdf::load(source).map_err(|stop| match stop {
        Stop::Problem("pdf_encrypted", detail) => Stop::Problem("pdf_already_protected", detail),
        stop => stop,
    })?;
    pdf::protect(&mut doc, open, owner, allow)?;
    outputs::create(source, &format!("{} (protected).pdf", outputs::stem(source)), |file| {
        pdf::write(&mut doc, file)
    })
}

fn unlock(source: &Path, password: &str) -> Result<PathBuf, Stop> {
    let mut doc = pdf::unlock(source, password)?;
    outputs::create(source, &format!("{} (unlocked).pdf", outputs::stem(source)), |file| {
        pdf::write(&mut doc, file)
    })
}

fn stamp_pdf(source: &Path, what: &Stamp) -> Result<PathBuf, Stop> {
    let mut doc = pdf::load(source)?;
    if stamp::apply(&mut doc, what)? == 0 {
        return Err(Stop::code("stamp_no_pages"));
    }
    let name = format!("{} ({}).pdf", outputs::stem(source), what.suffix());
    outputs::create(source, &name, |file| pdf::write(&mut doc, file))
}

fn redact_pdf(source: &Path, redaction: &Redaction) -> Result<PathBuf, Stop> {
    let mut doc = pdf::load(source)?;
    if redact::apply_redaction(&mut doc, redaction)? == 0 {
        return Err(Stop::code("redact_nothing"));
    }
    let name = format!("{} (redacted).pdf", outputs::stem(source));
    outputs::create(source, &name, |file| pdf::write(&mut doc, file))
}

/// The longest side of the picture of a watermark; a larger one is made smaller.
const PICTURE_SIDE: u32 = 2000;

/// The picture of a watermark, ready to draw.
pub fn stamp_picture(path: &Path) -> Result<std::sync::Arc<image::RgbaImage>, Stop> {
    let format = image_format(path)?;
    let image = outputs::guarded("unreadable", || Ok(picture::decode(path, format)?.image))?;
    let image = if image.width().max(image.height()) > PICTURE_SIDE {
        image.thumbnail(PICTURE_SIDE, PICTURE_SIDE)
    } else {
        image
    };
    Ok(std::sync::Arc::new(image.to_rgba8()))
}

// --- For the dialogs ----------------------------------------------------------------

/// The PDF that a dialog shows, so that it is not read again for every page.
#[derive(Default)]
pub struct Preview(Mutex<Option<(PathBuf, Arc<Pdf>)>>);

impl From<Stop> for OpError {
    fn from(stop: Stop) -> Self {
        match stop {
            Stop::Problem(code, detail) => OpError { code, detail },
            Stop::Cancelled => OpError::new("cancelled"),
        }
    }
}

/// The width and height of an image file as it is shown.
pub fn image_size(path: &Path) -> Result<(u32, u32), Stop> {
    let format = image_format(path)?;
    outputs::guarded("unreadable", || Ok(picture::size(path, format)?))
}

/// An image file as a data URL, at most `side` pixels wide and high.
pub fn image_preview(path: &Path, turns: u32, side: u32) -> Result<String, Stop> {
    let format = image_format(path)?;
    let image = outputs::guarded("unreadable", || Ok(picture::decode(path, format)?.image))?;
    let small = image.thumbnail(side.clamp(1, 1000), side.clamp(1, 1000));
    let edit = Edit { rotate: turns % 4 * 90, ..Edit::default() };
    data_url(&edit.apply(small))
}

fn image_format(path: &Path) -> Result<&'static str, Stop> {
    let format = Registry::get().format_of(&outputs::file_name(path)).filter(|f| f.kind == "image");
    format.map(|f| f.id.as_str()).ok_or(Stop::code("not_an_image"))
}

fn data_url(image: &DynamicImage) -> Result<String, Stop> {
    let settings = Settings { quality: PREVIEW_QUALITY, longest_side: 0, colors: 0 };
    let jpeg = encode(image, "jpg", settings)?;
    Ok(format!("data:image/jpeg;base64,{}", BASE64_STANDARD.encode(jpeg)))
}

impl Preview {
    /// Reads the file and returns the number of its pages.
    pub fn open(&self, path: PathBuf) -> Result<usize, Stop> {
        let pdf = pdf::open(&path)?;
        let count = pdf.pages().len();
        *self.current() = Some((path, Arc::new(pdf)));
        Ok(count)
    }

    pub fn close(&self) {
        *self.current() = None;
    }

    /// A page as a data URL, at most `side` pixels wide and high.
    pub fn page(&self, path: &Path, page: usize, side: u32) -> Result<String, Stop> {
        let pdf = match &*self.current() {
            Some((open, pdf)) if open == path => pdf.clone(),
            _ => return Err(Stop::code("missing")),
        };
        let page = pdf.pages().get(page).ok_or(Stop::code("missing"))?;
        data_url(&pdf::draw(page, &RenderCache::new(), Scale::Side(side))?)
    }

    fn current(&self) -> std::sync::MutexGuard<'_, Option<(PathBuf, Arc<Pdf>)>> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        sheet::{tests::PLAIN, Orientation, Paper, Quality},
        store::testing::TempDir,
    };
    use image::{GenericImageView, Rgb, RgbImage};
    use lopdf::{dictionary, Document, Object, Stream};
    use std::{io::Cursor, sync::atomic::AtomicBool};

    const RED: [u8; 3] = [220, 20, 20];
    const GREEN: [u8; 3] = [20, 200, 20];
    const BLUE: [u8; 3] = [20, 20, 220];

    /// A PDF with a page of 100 × 200 points per colour. The size and the turn come from the page
    /// tree, the first page links to the last, and the file has a title and an unused object.
    fn sample(t: &TempDir, name: &str, colors: &[[u8; 3]]) -> PathBuf {
        let mut doc = Document::with_version("1.4");
        let parent = doc.new_object_id();
        let kids: Vec<_> = colors.iter().map(|_| doc.new_object_id()).collect();
        for (color, id) in colors.iter().zip(&kids) {
            let [r, g, b] = color.map(|c| f32::from(c) / 255.0);
            // The top half is filled.
            let draw = format!("{r} {g} {b} rg 0 100 100 100 re f");
            let content = doc.add_object(Stream::new(dictionary! {}, draw.into_bytes()));
            let link = doc.add_object(dictionary! {
                "Type" => "Annot", "Subtype" => "Link", "Rect" => vec![0.into(), 0.into(), 9.into(), 9.into()],
                "Dest" => vec![Object::from(*kids.last().unwrap()), "Fit".into()],
            });
            doc.set_object(
                *id,
                dictionary! {
                    "Type" => "Page", "Parent" => parent, "Contents" => content, "Annots" => vec![link.into()],
                },
            );
        }
        let (count, kids): (_, Vec<Object>) =
            (kids.len() as i64, kids.into_iter().map(Object::from).collect());
        doc.set_object(
            parent,
            dictionary! {
                "Type" => "Pages", "Kids" => kids, "Count" => count, "Resources" => dictionary! {},
                "MediaBox" => vec![0.into(), 0.into(), 100.into(), 200.into()],
            },
        );
        let root = doc.add_object(dictionary! { "Type" => "Catalog", "Pages" => parent });
        let info = doc.add_object(dictionary! { "Title" => Object::string_literal("Secret title") });
        doc.add_object(Object::string_literal("Unused object"));
        doc.trailer.set("Root", root);
        doc.trailer.set("Info", info);
        let path = t.path().join(name);
        doc.save(&path).unwrap();
        path
    }

    /// The encryption of PDF 1.4: no password to open, but limits.
    fn old_lock(t: &TempDir, path: &Path) -> PathBuf {
        let mut doc = Document::load(path).unwrap();
        let id = || Object::string_literal("0123456789abcdef");
        doc.trailer.set("ID", vec![id(), id()]);
        let version = lopdf::EncryptionVersion::V2 {
            document: &doc,
            owner_password: "owner",
            user_password: "",
            key_length: 128,
            permissions: lopdf::Permissions::PRINTABLE,
        };
        let state = lopdf::EncryptionState::try_from(version).unwrap();
        doc.encrypt(&state).unwrap();
        let locked = t.path().join("locked.pdf");
        doc.save(&locked).unwrap();
        locked
    }

    fn noise(w: u32, h: u32) -> RgbImage {
        RgbImage::from_fn(w, h, |x, y| {
            let n = (x.wrapping_mul(7919) ^ y.wrapping_mul(104_729)).wrapping_mul(2_654_435_761) >> 28;
            Rgb([(x * 200 / w) as u8 + n as u8, (y * 200 / h) as u8 + n as u8, 90 + n as u8])
        })
    }

    fn run(sources: &[&PathBuf], tool: Tool) -> JobResult {
        let mut task = PdfTask { sources: sources.iter().map(|p| p.to_path_buf()).collect(), tool };
        task.run(&JobContext::for_test(Path::new("."), &AtomicBool::new(false), &|_| {})).unwrap()
    }

    /// Each page as pixels, drawn by the other PDF library than the one that wrote it.
    fn pages(path: &Path) -> Vec<DynamicImage> {
        let pdf = pdf::open(path).unwrap();
        pdf.pages().iter().map(|p| pdf::draw(p, &RenderCache::new(), Scale::Dpi(72)).unwrap()).collect()
    }

    fn near(image: &DynamicImage, x: u32, y: u32, color: [u8; 3]) -> bool {
        let p = image.get_pixel(x, y);
        (0..3).all(|i| p[i].abs_diff(color[i]) < 12)
    }

    #[test]
    fn merges_in_order() {
        let t = TempDir::new();
        let (a, b) = (sample(&t, "a.pdf", &[RED, GREEN]), sample(&t, "b.pdf", &[BLUE]));
        let bad = t.file("bad.pdf", "no pdf");
        let result = run(&[&b, &bad, &a], Tool::Merge);
        assert_eq!(result.errors.len(), 1);
        assert_eq!(
            (result.errors[0].file.as_str(), result.errors[0].code.as_str()),
            ("bad.pdf", "pdf_unreadable")
        );
        assert_eq!(result.outputs, [t.path().join("b (merged).pdf")]);
        let made = pages(&result.outputs[0]);
        assert_eq!(made.len(), 3);
        for (page, color) in made.iter().zip([BLUE, RED, GREEN]) {
            assert_eq!(page.dimensions(), (100, 200));
            assert!(near(page, 50, 50, color) && near(page, 50, 150, [255; 3]));
        }
        assert!(run(&[&a, &bad], Tool::Merge).outputs.is_empty());
    }

    #[test]
    fn edits_pages_and_leaves_the_rest_behind() {
        let t = TempDir::new();
        let a = sample(&t, "a.pdf", &[RED, GREEN, BLUE]);
        let edits = vec![PageEdit { page: 1, rotation: 90 }, PageEdit { page: 0, rotation: 0 }];
        let result = run(&[&a], Tool::Pages(edits));
        assert_eq!(result.outputs, [t.path().join("a (edited).pdf")]);
        let made = pages(&result.outputs[0]);
        assert_eq!(made.len(), 2);
        assert_eq!(made[0].dimensions(), (200, 100));
        assert!(near(&made[0], 150, 50, GREEN) && near(&made[0], 50, 50, [255; 3]), "turned clockwise");
        assert!(near(&made[1], 50, 50, RED));

        let doc = Document::load(&result.outputs[0]).unwrap();
        assert!(!doc.trailer.has(b"Info"));
        let count = |kind: &[u8]| {
            doc.objects.values().filter(|o| o.as_dict().is_ok_and(|d| d.has_type(kind))).count()
        };
        // The link to the deleted page must not bring that page along.
        assert_eq!((count(b"Page"), count(b"Annot")), (2, 2));
    }

    #[test]
    fn splits_and_extracts() {
        let t = TempDir::new();
        let a = sample(&t, "a.pdf", &[RED, GREEN, BLUE]);
        let parts = run(&[&a], Tool::Split(Split::Every(2))).outputs;
        assert_eq!(parts, [t.path().join("a-part-1.pdf"), t.path().join("a-part-2.pdf")]);
        assert_eq!((pages(&parts[0]).len(), pages(&parts[1]).len()), (2, 1));
        assert!(near(&pages(&parts[1])[0], 50, 50, BLUE));

        let picked = run(&[&a], Tool::Split(Split::Extract(vec![2, 0]))).outputs;
        assert_eq!(picked, [t.path().join("a (extracted).pdf")]);
        let made = pages(&picked[0]);
        assert!(made.len() == 2 && near(&made[0], 50, 50, BLUE) && near(&made[1], 50, 50, RED));
        assert_eq!(numbered(7, 120), "007");
    }

    const FIT: Sheet = Sheet { paper: Paper::Fit, ..PLAIN };

    fn from_images(sheet: Sheet) -> Tool {
        Tool::FromImages { sheet, turns: Vec::new(), name: String::new() }
    }

    #[test]
    fn puts_several_images_on_a_sheet() {
        let t = TempDir::new();
        // Each has its colour on the left and white on the right.
        let paths = [("a.jpg", RED), ("b.png", GREEN), ("c.jpg", BLUE)].map(|(name, colour)| {
            let path = t.path().join(name);
            let image = RgbImage::from_fn(600, 400, |x, _| Rgb(if x < 300 { colour } else { [255; 3] }));
            image.save(&path).unwrap();
            path
        });
        let sources: Vec<&PathBuf> = paths.iter().collect();
        let sheet = Sheet { per_sheet: 2, columns: 1, orientation: Orientation::Portrait, ..PLAIN };
        let tool = Tool::FromImages { sheet, turns: vec![0, 2, 1], name: "My sheets".into() };
        let made = run(&sources, tool);
        assert!(made.errors.is_empty(), "{:?}", made.errors);
        assert_eq!(made.outputs, [t.path().join("My sheets.pdf")]);
        let sheets = pages(&made.outputs[0]);
        assert_eq!(sheets.len(), 2);
        assert_eq!(sheets[0].dimensions(), (595, 842));
        assert!(near(&sheets[0], 100, 210, RED) && near(&sheets[0], 500, 210, [255; 3]));
        assert!(near(&sheets[0], 100, 631, [255; 3]) && near(&sheets[0], 500, 631, GREEN), "upside down");
        // The third one is turned right, so its left side is at the top.
        assert!(near(&sheets[1], 297, 100, BLUE) && near(&sheets[1], 297, 320, [255; 3]));
        assert!(near(&sheets[1], 297, 631, [255; 3]), "the empty cell");
        assert!(near(&sheets[1], 50, 100, [255; 3]), "beside the image");

        let filled = run(&sources[..2], from_images(Sheet { fill: true, ..sheet }));
        let page = pages(&filled.outputs[0]).remove(0);
        assert!(near(&page, 5, 5, RED) && near(&page, 5, 416, RED), "no empty edge");
        assert!(near(&page, 5, 426, GREEN), "the first one does not cover its neighbour");
    }

    #[test]
    fn a_thousand_images_of_both_shapes() {
        let t = TempDir::new();
        let paths: Vec<PathBuf> = (0..1000)
            .map(|i| {
                let path = t.path().join(format!("{i}.jpg"));
                let (w, h) = if i % 3 == 0 { (20, 30) } else { (30, 20) };
                RgbImage::from_pixel(w, h, Rgb(BLUE)).save(&path).unwrap();
                path
            })
            .collect();
        let sources: Vec<&PathBuf> = paths.iter().collect();
        let made = run(&sources, from_images(Sheet { per_sheet: 6, margin: 10.0, gap: 5.0, ..PLAIN }));
        assert!(made.errors.is_empty(), "{:?}", made.errors);
        let doc = Document::load(&made.outputs[0]).unwrap();
        assert_eq!(doc.get_pages().len(), 167); // the last one has four images
    }

    #[test]
    fn quality_limits_the_pixels() {
        let t = TempDir::new();
        let (large, small) = (t.path().join("large.jpg"), t.path().join("small.jpg"));
        noise(3000, 2000).save(&large).unwrap();
        noise(300, 200).save(&small).unwrap();
        let widths = |quality| {
            let output = run(&[&large, &small], from_images(Sheet { quality, ..PLAIN })).outputs.remove(0);
            let doc = Document::load(output).unwrap();
            let images = doc.objects.values().filter_map(|o| o.as_stream().ok()?.dict.get(b"Width").ok());
            let mut widths: Vec<i64> = images.map(|w| w.as_i64().unwrap()).collect();
            widths.sort();
            widths
        };
        assert_eq!(widths(Quality::Original), [300, 3000]);
        assert_eq!(widths(Quality::Low), [300, 1404]); // 842 points at 120 dpi
    }

    #[test]
    fn a_broken_image_is_named() {
        let t = TempDir::new();
        let good = t.path().join("a.png");
        noise(20, 20).save(&good).unwrap();
        let bad = t.file("b.png", "no image");
        let result = run(&[&good, &bad], from_images(PLAIN));
        assert!(result.outputs.is_empty());
        let errors: Vec<_> = result.errors.iter().map(|e| (e.file.as_str(), e.code.as_str())).collect();
        assert_eq!(errors, [("b.png", "unreadable")]);
    }

    #[test]
    fn images_become_pages_and_pages_images() {
        let t = TempDir::new();
        let (jpg, png) = (t.path().join("a.jpg"), t.path().join("b.png"));
        RgbImage::from_pixel(300, 150, Rgb(RED)).save(&jpg).unwrap();
        image::RgbaImage::from_pixel(80, 160, image::Rgba([0, 0, 0, 0])).save(&png).unwrap();
        let result = run(&[&jpg, &png], from_images(FIT));
        assert!(result.errors.is_empty(), "{:?}", result.errors);
        assert_eq!(result.outputs, [t.path().join("a (images).pdf")]);
        let made = pages(&result.outputs[0]);
        assert_eq!((made[0].dimensions(), made[1].dimensions()), ((225, 113), (72, 120)));
        assert!(near(&made[0], 100, 50, RED), "the JPEG");
        assert!(near(&made[1], 36, 60, [255; 3]), "transparent areas are white");
        // lopdf can read what the small writer made.
        assert_eq!(Document::load(&result.outputs[0]).unwrap().get_pages().len(), 2);

        let tool = Tool::ToImages { dpi: 144, format: "png".into() };
        let images = run(&[&result.outputs[0]], tool).outputs;
        assert_eq!(images.len(), 2);
        assert_eq!(outputs::file_name(&images[0]), "a (images)-page-1.png");
        assert_eq!(image::image_dimensions(&images[0]).unwrap(), (450, 226));
    }

    #[test]
    fn a_photo_is_upright_and_loses_its_metadata() {
        use img_parts::{jpeg::Jpeg, Bytes, ImageEXIF};
        let t = TempDir::new();
        // Left red, right blue; "turn right to show" (6) puts red at the top.
        let image = RgbImage::from_fn(200, 100, |x, _| Rgb(if x < 100 { RED } else { BLUE }));
        let mut plain = Vec::new();
        image.write_to(&mut Cursor::new(&mut plain), image::ImageFormat::Jpeg).unwrap();
        let mut file = Jpeg::from_bytes(Bytes::from(plain)).unwrap();
        let exif = b"II*\0\x08\0\0\0\x01\0\x12\x01\x03\0\x01\0\0\0\x06\0\0\0\0\0\0\0Secret";
        file.set_exif(Some(Bytes::from_static(exif)));
        let path = t.path().join("a.jpg");
        fs::write(&path, file.encoder().bytes()).unwrap();

        let output = run(&[&path], from_images(FIT)).outputs.remove(0);
        assert_eq!(output, t.path().join("a.pdf"));
        let bytes = fs::read(&output).unwrap();
        assert!(!bytes.windows(6).any(|w| w == b"Secret"));
        let page = pages(&output).remove(0);
        assert_eq!(page.dimensions(), (75, 150));
        assert!(near(&page, 37, 30, RED) && near(&page, 37, 120, BLUE));
    }

    #[test]
    fn compresses_images_but_not_masks() {
        let t = TempDir::new();
        let a = sample(&t, "a.pdf", &[RED]);
        let mut doc = Document::load(&a).unwrap();
        let (w, h) = (1800, 900);
        let image = |space: &str, data: Vec<u8>| {
            let mut stream = Stream::new(
                dictionary! {
                    "Type" => "XObject", "Subtype" => "Image", "Width" => w, "Height" => h,
                    "ColorSpace" => space, "BitsPerComponent" => 8,
                },
                data,
            );
            stream.compress().unwrap();
            stream
        };
        let pixels = noise(w as u32, h as u32);
        let grey = DynamicImage::from(pixels.clone()).to_luma8().into_raw();
        let mask = doc.add_object(image("DeviceGray", grey));
        let mut masked = image("DeviceRGB", pixels.clone().into_raw());
        masked.dict.set("SMask", mask);
        let (masked, plain) = (doc.add_object(masked), doc.add_object(image("DeviceRGB", pixels.into_raw())));
        let page = doc.page_iter().next().unwrap();
        let content = doc.add_object(Stream::new(dictionary! {}, b"q 100 0 0 50 0 0 cm /P Do Q".to_vec()));
        let page = doc.get_dictionary_mut(page).unwrap();
        page.set("Contents", content);
        page.set("Resources", dictionary! { "XObject" => dictionary! { "P" => plain, "M" => masked } });
        let b = t.path().join("b.pdf");
        doc.save(&b).unwrap();

        let before = pages(&b).remove(0);
        let tool = |greyscale, keep_metadata| Tool::Compress {
            level: Level::Medium,
            greyscale,
            keep_metadata,
            trash: None,
        };
        let result = run(&[&b], tool(false, false));
        assert!(result.errors.is_empty(), "{:?}", result.errors);
        assert_eq!(result.outputs, [t.path().join("b (compressed).pdf")]);
        let after = pages(&result.outputs[0]).remove(0);
        for (x, y) in [(20, 160), (50, 175), (90, 190)] {
            let color = before.get_pixel(x, y);
            assert!(near(&after, x, y, [color[0], color[1], color[2]]), "the picture looks the same");
        }
        let small = Document::load(&result.outputs[0]).unwrap();
        assert!(!small.trailer.has(b"Info"));
        let mut kinds: Vec<_> = small
            .objects
            .values()
            .filter_map(|o| o.as_stream().ok().filter(|s| s.dict.has(b"ColorSpace")))
            .map(|s| (s.dict.get(b"Width").unwrap().as_i64().unwrap(), s.filters().unwrap()[0].to_vec()))
            .collect();
        kinds.sort();
        // The plain image is a smaller JPEG; the other one and its mask are as they were.
        assert_eq!(
            kinds,
            [(1600, b"DCTDecode".to_vec()), (1800, b"FlateDecode".to_vec()), (1800, b"FlateDecode".to_vec())]
        );

        let kept = Document::load(&run(&[&b], tool(true, true)).outputs[0]).unwrap();
        assert!(kept.trailer.has(b"Info"));
        let grey = kept.objects.values().filter_map(|o| o.as_stream().ok()).any(|s| {
            s.dict.get(b"ColorSpace").is_ok_and(|c| c.as_name().is_ok_and(|n| n == b"DeviceGray"))
                && s.filters().is_ok_and(|f| f[0] == b"DCTDecode")
        });
        assert!(grey);
    }

    #[test]
    fn says_when_a_pdf_cannot_get_smaller_or_is_locked() {
        let t = TempDir::new();
        let a = sample(&t, "a.pdf", &[RED; 30]);
        let tool =
            || Tool::Compress { level: Level::High, greyscale: false, keep_metadata: true, trash: None };
        let once = run(&[&a], tool()).outputs.remove(0);
        let again = run(&[&once], tool());
        assert!(again.outputs.is_empty() && again.errors[0].code == "not_smaller", "{:?}", again.errors);
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 2, "nothing is left behind");

        let locked = old_lock(&t, &a);
        assert_eq!(run(&[&locked], Tool::Split(Split::Every(1))).errors[0].code, "pdf_encrypted");
    }

    const ALL: Allow = Allow { print: true, copy: true, edit: true };

    fn protect(source: &PathBuf, open: &str, owner: &str, allow: Allow) -> JobResult {
        run(&[source], Tool::Protect { open: open.into(), owner: owner.into(), allow })
    }

    fn unlock(source: &PathBuf, password: &str) -> JobResult {
        run(&[source], Tool::Unlock { password: password.into() })
    }

    /// Opens a PDF with the other PDF library than the one that encrypted it.
    fn opens(path: &Path, password: &str) -> bool {
        Pdf::new_with_password(fs::read(path).unwrap(), password).is_ok()
    }

    #[test]
    fn protects_and_unlocks() {
        let t = TempDir::new();
        let a = sample(&t, "a.pdf", &[RED, GREEN]);
        let locked = protect(&a, "rahasia é", "", ALL).outputs.remove(0);
        assert_eq!(locked, t.path().join("a (protected).pdf"));
        assert!(opens(&locked, "rahasia é") && !opens(&locked, "") && !opens(&locked, "wrong"));
        let bytes = fs::read(&locked).unwrap();
        assert!(!bytes.windows(12).any(|w| w == b"Secret title") && !bytes.windows(4).any(|w| w == b" re "));

        assert_eq!(protect(&locked, "x", "", ALL).errors[0].code, "pdf_already_protected");
        assert_eq!(unlock(&locked, "wrong").errors[0].code, "pdf_wrong_password");
        assert_eq!(unlock(&a, "x").errors[0].code, "pdf_not_protected");
        let open = unlock(&locked, "rahasia é").outputs.remove(0);
        assert_eq!(open, t.path().join("a (protected) (unlocked).pdf"));
        assert_eq!(pages(&open), pages(&a));
        assert_eq!(pdf::info(&pdf::load(&open).unwrap()).0, [("Title".into(), "Secret title".into())]);
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 3, "nothing else is left behind");
    }

    #[test]
    fn limits_need_the_owner_password() {
        let t = TempDir::new();
        let a = sample(&t, "a.pdf", &[RED]);
        let allow = Allow { print: true, copy: false, edit: false };
        let limited = protect(&a, "", "owner", allow).outputs.remove(0);
        assert!(opens(&limited, ""), "anyone may read it");
        let state = Document::load(&limited).unwrap().encryption_state.unwrap();
        let allowed = state.permissions();
        assert!(
            allowed.contains(lopdf::Permissions::PRINTABLE | lopdf::Permissions::COPYABLE_FOR_ACCESSIBILITY)
        );
        assert!(!allowed.intersects(lopdf::Permissions::COPYABLE | lopdf::Permissions::FILLABLE));
        assert_eq!(unlock(&limited, "wrong").errors[0].code, "pdf_wrong_password");
        assert_eq!(unlock(&limited, "owner").outputs.len(), 1);

        // Both passwords work, and nobody knows an owner password that was not chosen.
        let both = protect(&a, "open", "owner", allow).outputs.remove(0);
        assert_eq!((unlock(&both, "open").outputs.len(), unlock(&both, "owner").outputs.len()), (1, 1));
        let nobody = protect(&a, "", "", allow).outputs.remove(0);
        assert_eq!(unlock(&nobody, "owner").errors[0].code, "pdf_wrong_password");
    }

    #[test]
    fn unlocks_the_older_encryption() {
        let t = TempDir::new();
        let a = sample(&t, "a.pdf", &[BLUE]);
        let locked = old_lock(&t, &a);
        assert_eq!(unlock(&locked, "wrong").errors[0].code, "pdf_wrong_password");
        assert_eq!(pages(&unlock(&locked, "owner").outputs[0]), pages(&a));
    }

    /// `sample` with a bookmark to its last page.
    fn with_bookmark(t: &TempDir, name: &str, colors: &[[u8; 3]]) -> PathBuf {
        let path = sample(t, name, colors);
        let mut doc = Document::load(&path).unwrap();
        let last = doc.page_iter().last().unwrap();
        let outlines = doc.new_object_id();
        let item = doc.add_object(dictionary! {
            "Title" => Object::string_literal("The end"), "Parent" => outlines,
            "Dest" => vec![last.into(), "Fit".into()],
        });
        doc.set_object(
            outlines,
            dictionary! { "Type" => "Outlines", "First" => item, "Last" => item, "Count" => 1 },
        );
        let root = doc.trailer.get(b"Root").unwrap().as_reference().unwrap();
        doc.get_dictionary_mut(root).unwrap().set("Outlines", outlines);
        doc.save(&path).unwrap();
        path
    }

    /// The text that each page shows with Tj.
    fn shown_text(path: &Path) -> Vec<Vec<String>> {
        let doc = Document::load(path).unwrap();
        doc.page_iter()
            .map(|page| {
                let content = doc.get_and_decode_page_content(page).unwrap();
                content
                    .operations
                    .iter()
                    .filter(|op| op.operator == "Tj")
                    .map(|op| String::from_utf8_lossy(op.operands[0].as_str().unwrap()).into_owned())
                    .collect()
            })
            .collect()
    }

    /// Everything but the drawing stays: each link goes to the last page, and so does the bookmark.
    fn same_structure(before: &Path, after: &Path) {
        let (a, b) = (Document::load(before).unwrap(), Document::load(after).unwrap());
        assert_eq!(a.get_pages().len(), b.get_pages().len());
        let last = b.page_iter().last().unwrap();
        for page in b.page_iter() {
            let annots = b.get_dictionary(page).unwrap().get(b"Annots").unwrap().as_array().unwrap();
            assert_eq!(annots.len(), 1);
            let link = b.dereference(&annots[0]).unwrap().1.as_dict().unwrap();
            let dest = link.get(b"Dest").unwrap().as_array().unwrap();
            assert_eq!(dest[0].as_reference().unwrap(), last);
        }
        let root = b.catalog().unwrap();
        let outlines = root.get_deref(b"Outlines", &b).unwrap().as_dict().unwrap();
        let item = outlines.get_deref(b"First", &b).unwrap().as_dict().unwrap();
        assert_eq!(item.get(b"Dest").unwrap().as_array().unwrap()[0].as_reference().unwrap(), last);
        assert_eq!(pdf::info(&b).0, [("Title".into(), "Secret title".into())]);
    }

    fn numbers(format: &str) -> stamp::Numbers {
        stamp::Numbers {
            vertical: stamp::Vertical::Bottom,
            horizontal: stamp::Horizontal::Centre,
            format: format.into(),
            start: 1,
            size: 12.0,
            margin: 20.0,
            skip_first: false,
        }
    }

    fn black(page: &DynamicImage, x: u32, y: u32) -> bool {
        page.get_pixel(x, y).0[..3].iter().all(|&c| c < 100)
    }

    fn dark_below(page: &DynamicImage, from: u32) -> bool {
        (from..page.height()).any(|y| (0..page.width()).any(|x| black(page, x, y)))
    }

    #[test]
    fn numbers_the_pages_and_keeps_the_rest() {
        let t = TempDir::new();
        let a = with_bookmark(&t, "a.pdf", &[RED, GREEN, BLUE]);
        let b = t.path().join("b.pdf");
        fs::copy(&a, &b).unwrap();
        let skip = stamp::Numbers { skip_first: true, start: 2, ..numbers("{n} / {total}") };
        let result = run(&[&a, &b], Tool::Stamp(Stamp::Numbers(skip)));
        assert!(result.errors.is_empty(), "{:?}", result.errors);
        assert_eq!(result.outputs, [t.path().join("a (numbered).pdf"), t.path().join("b (numbered).pdf")]);
        let made = &result.outputs[0];
        assert_eq!(shown_text(made), [vec![], vec!["2 / 3".to_string()], vec!["3 / 3".to_string()]]);
        same_structure(&a, made);

        let (before, after) = (pages(&a), pages(made));
        for ((old, new), color) in before.iter().zip(&after).zip([RED, GREEN, BLUE]) {
            assert_eq!(new.dimensions(), old.dimensions());
            assert!(near(new, 50, 50, color), "the page is still there");
            assert!(!dark_below(old, 160));
        }
        assert!(!dark_below(&after[0], 160), "the first page has no number");
        assert!(dark_below(&after[1], 160) && dark_below(&after[2], 160));

        let one = sample(&t, "one.pdf", &[RED]);
        let skipped =
            run(&[&one], Tool::Stamp(Stamp::Numbers(stamp::Numbers { skip_first: true, ..numbers("{n}") })));
        assert_eq!(skipped.errors[0].code, "stamp_no_pages");
        let locked = old_lock(&t, &one);
        assert_eq!(
            run(&[&locked], Tool::Stamp(Stamp::Numbers(numbers("{n}")))).errors[0].code,
            "pdf_encrypted"
        );
    }

    #[test]
    fn numbers_a_turned_page_upright() {
        let t = TempDir::new();
        let a = sample(&t, "a.pdf", &[RED]);
        let mut doc = Document::load(&a).unwrap();
        let page = doc.page_iter().next().unwrap();
        doc.get_dictionary_mut(page).unwrap().set("Rotate", 90);
        doc.save(&a).unwrap();
        let top = stamp::Numbers { vertical: stamp::Vertical::Top, ..numbers("{n}") };
        let made = run(&[&a], Tool::Stamp(Stamp::Numbers(top))).outputs.remove(0);
        let page = pages(&made).remove(0);
        assert_eq!(page.dimensions(), (200, 100));
        let dark = |mut ys: std::ops::Range<u32>| ys.any(|y| (90..110).any(|x| black(&page, x, y)));
        assert!(dark(10..25) && !dark(60..100), "at the top of what is seen");
    }

    #[test]
    fn watermarks_the_chosen_pages() {
        let t = TempDir::new();
        let a = with_bookmark(&t, "a.pdf", &[GREEN, GREEN, GREEN]);
        let watermark = stamp::Watermark {
            text: "DRAFT".into(),
            size: 40.0,
            opacity: 1.0,
            angle: 45.0,
            color: [255, 0, 0],
            pages: "2-9".into(),
        };
        let result = run(&[&a], Tool::Stamp(Stamp::Watermark(watermark.clone())));
        assert!(result.errors.is_empty(), "{:?}", result.errors);
        let made = &result.outputs[0];
        assert_eq!(made, &t.path().join("a (watermarked).pdf"));
        let draft = vec!["DRAFT".to_string()];
        assert_eq!(shown_text(made), [vec![], draft.clone(), draft]);
        same_structure(&a, made);
        let red = |page: &DynamicImage| {
            (0..page.height()).any(|y| {
                (0..page.width()).any(|x| {
                    let p = page.get_pixel(x, y);
                    p[0] > 200 && p[1] < 80 && p[2] < 80
                })
            })
        };
        let (before, after) = (pages(&a), pages(made));
        assert_eq!(after[0], before[0], "the first page is as it was");
        assert!(red(&after[1]) && red(&after[2]));

        let faint = stamp::Watermark { opacity: 0.2, pages: String::new(), ..watermark.clone() };
        let page = pages(&run(&[&a], Tool::Stamp(Stamp::Watermark(faint))).outputs[0]).remove(0);
        assert!(!red(&page), "only a light red");
        let bad =
            run(&[&a], Tool::Stamp(Stamp::Watermark(stamp::Watermark { pages: "x".into(), ..watermark })));
        assert_eq!(bad.errors[0].code, "stamp_bad_pages");
    }

    #[test]
    fn shows_pages_of_the_open_file() {
        let t = TempDir::new();
        let a = sample(&t, "a.pdf", &[RED, GREEN]);
        let preview = Preview::default();
        assert_eq!(preview.open(a.clone()).unwrap(), 2);
        assert!(preview.page(&a, 1, 64).unwrap().starts_with("data:image/jpeg;base64,/9j/"));
        assert!(preview.page(&a, 2, 64).is_err());
        preview.close();
        assert!(preview.page(&a, 0, 64).is_err());
    }

    /// A page of 600 × 800 points with text, a picture, a square and a form with text, and
    /// links over two of them.
    fn with_secrets(t: &TempDir) -> PathBuf {
        let mut doc = Document::with_version("1.7");
        let parent = doc.new_object_id();
        let page = doc.new_object_id();
        let font =
            doc.add_object(dictionary! { "Type" => "Font", "Subtype" => "Type1", "BaseFont" => "Helvetica" });
        let red: Vec<u8> = (0..100).flat_map(|_| [200u8, 0, 0]).collect();
        let mut picture = Stream::new(
            dictionary! {
                "Type" => "XObject", "Subtype" => "Image", "Width" => 10, "Height" => 10,
                "ColorSpace" => "DeviceRGB", "BitsPerComponent" => 8,
            },
            red,
        );
        picture.compress().unwrap();
        let picture = doc.add_object(picture);
        let form = doc.add_object(Stream::new(
            dictionary! {
                "Type" => "XObject", "Subtype" => "Form", "BBox" => vec![0.into(), 0.into(), 600.into(), 800.into()],
                "Resources" => dictionary! { "Font" => dictionary! { "F1" => font } },
            },
            b"BT /F1 12 Tf 50 300 Td (FormSecret) Tj ET".to_vec(),
        ));
        let draw = "BT /F1 20 Tf 50 700 Td (Public SECRET words) Tj ET\n\
            BT /F1 12 Tf 50 650 Td [(Keep) -250 (this)] TJ ET\n\
            q 100 0 0 100 50 400 cm /Im1 Do Q\n\
            0 0 1 rg 300 400 100 100 re f\n\
            q 1 0 0 1 0 0 cm /Fm1 Do Q\n";
        let content = doc.add_object(Stream::new(dictionary! {}, draw.as_bytes().to_vec()));
        let link = |rect: [i64; 4]| {
            dictionary! { "Type" => "Annot", "Subtype" => "Link", "Rect" => rect.map(Object::from).to_vec() }
        };
        let over = doc.add_object(link([110, 695, 200, 720]));
        let away = doc.add_object(link([500, 50, 550, 80]));
        doc.set_object(
            page,
            dictionary! {
                "Type" => "Page", "Parent" => parent, "Contents" => content, "Annots" => vec![over.into(), away.into()],
                "Resources" => dictionary! {
                    "Font" => dictionary! { "F1" => font },
                    "XObject" => dictionary! { "Im1" => picture, "Fm1" => form },
                },
            },
        );
        doc.set_object(
            parent,
            dictionary! {
                "Type" => "Pages", "Kids" => vec![page.into()], "Count" => 1,
                "MediaBox" => vec![0.into(), 0.into(), 600.into(), 800.into()],
            },
        );
        let root = doc.add_object(dictionary! { "Type" => "Catalog", "Pages" => parent });
        doc.trailer.set("Root", root);
        let path = t.path().join("secrets.pdf");
        doc.save(&path).unwrap();
        path
    }

    fn letters(path: &Path) -> String {
        let doc = Document::load(path).unwrap();
        let page = doc.page_iter().next().unwrap();
        redact::read_glyphs(&doc, page).unwrap().into_iter().map(|g| g.text).collect()
    }

    /// Every stream of the file, decoded.
    fn all_bytes(path: &Path) -> Vec<u8> {
        let doc = Document::load(path).unwrap();
        let mut out = Vec::new();
        for object in doc.objects.values() {
            if let Object::Stream(s) = object {
                out.extend(s.decompressed_content().unwrap_or_else(|_| s.content.clone()));
            }
        }
        out
    }

    fn holds(haystack: &[u8], needle: &[u8]) -> bool {
        haystack.windows(needle.len()).any(|w| w == needle)
    }

    #[test]
    fn redaction_takes_away_text_pictures_and_shapes() {
        let t = TempDir::new();
        let source = with_secrets(&t);
        assert!(letters(&source).contains("SECRET"));
        // The left half of the picture and all of the square, as parts of the page from its top.
        let boxes = vec![
            redact::Area {
                page: 1,
                x: 50.0 / 600.0,
                y: 300.0 / 800.0,
                width: 50.0 / 600.0,
                height: 100.0 / 800.0,
            },
            redact::Area {
                page: 0,
                x: 290.0 / 600.0,
                y: 290.0 / 800.0,
                width: 120.0 / 600.0,
                height: 120.0 / 800.0,
            },
        ];
        let redaction = Redaction { boxes, words: vec!["secret".into(), "formsecret".into()] };
        let result = run(&[&source], Tool::Redact(redaction));
        assert!(result.errors.is_empty(), "{:?}", result.errors);
        let made = &result.outputs[0];
        assert_eq!(made, &t.path().join("secrets (redacted).pdf"));

        let text = letters(made);
        assert_eq!(text, "Public  wordsKeepthis", "only the found words go");
        let bytes = all_bytes(made);
        assert!(!holds(&bytes, b"SECRET") && !holds(&bytes, b"FormSecret"), "nothing of the words is left");
        assert!(!holds(&bytes, b"300 400 100 100 re"), "the square is gone");

        let doc = Document::load(made).unwrap();
        let page = doc.page_iter().next().unwrap();
        let annots = doc.get_dictionary(page).unwrap().get(b"Annots").unwrap().as_array().unwrap().clone();
        assert_eq!(annots.len(), 1, "the link over a word went");
        // The picture: its left half is black now, the right half still red.
        let images: Vec<&Stream> = doc
            .objects
            .values()
            .filter_map(|o| o.as_stream().ok())
            .filter(|s| s.dict.get(b"Subtype").is_ok_and(|v| v.as_name().is_ok_and(|n| n == b"Image")))
            .collect();
        assert_eq!(images.len(), 1, "the old picture is not kept");
        let pixels = images[0].decompressed_content().unwrap_or_else(|_| images[0].content.clone());
        for y in 0..10 {
            for x in 0..10 {
                let p = &pixels[(y * 10 + x) * 3..][..3];
                assert_eq!(p, if x < 5 { [0, 0, 0] } else { [200, 0, 0] }, "pixel {x},{y}");
            }
        }
        // What is drawn: black boxes where things were.
        let drawn = &pages(made)[0];
        assert!(black(drawn, 75, 800 - 450));
        assert!(near(drawn, 125, 800 - 450, [200, 0, 0]), "the rest of the picture");
        assert!(black(drawn, 350, 800 - 450));
    }

    #[test]
    fn redaction_without_anything_found_makes_no_file() {
        let t = TempDir::new();
        let source = with_secrets(&t);
        let redaction = Redaction { boxes: vec![], words: vec!["nowhere".into()] };
        let result = run(&[&source], Tool::Redact(redaction));
        assert!(result.outputs.is_empty());
        assert_eq!(result.errors[0].code, "redact_nothing");
    }

    #[test]
    fn signs_the_last_page() {
        let t = TempDir::new();
        let source = with_bookmark(&t, "a.pdf", &[RED, GREEN]);
        let signature = stamp::Signature {
            strokes: vec![vec![[0.0, 0.0], [100.0, 50.0]], vec![[0.0, 50.0], [100.0, 0.0]]],
            vertical: stamp::Vertical::Bottom,
            horizontal: stamp::Horizontal::Right,
            width: 40.0,
            margin: 10.0,
            color: [0, 0, 0],
            pages: String::new(),
        };
        let result = run(&[&source], Tool::Stamp(Stamp::Signature(signature)));
        assert!(result.errors.is_empty(), "{:?}", result.errors);
        assert_eq!(result.outputs, [t.path().join("a (signed).pdf")]);
        let after = pages(&result.outputs[0]);
        let inked = |page: &DynamicImage, xs: std::ops::Range<u32>, ys: std::ops::Range<u32>| {
            ys.clone().any(|y| xs.clone().any(|x| page.get_pixel(x, y).0[..3].iter().all(|&c| c < 140)))
        };
        // A cross from (50, 10) to (90, 30) in points, with y going up.
        assert!(!inked(&after[0], 0..100, 100..200), "the first page has none");
        assert!(inked(&after[1], 50..91, 170..191), "the cross");
        assert!(!inked(&after[1], 0..45, 100..200), "at the right");
        assert!(!inked(&after[1], 0..100, 100..165), "at the bottom");
        same_structure(&source, &result.outputs[0]);
    }

    #[test]
    fn a_picture_watermark_is_in_the_middle() {
        let t = TempDir::new();
        let source = sample(&t, "a.pdf", &[RED]);
        let mut image = image::RgbaImage::from_pixel(20, 10, image::Rgba([0, 0, 255, 255]));
        image.put_pixel(0, 0, image::Rgba([0, 0, 0, 0]));
        let picture = stamp::Picture {
            image: std::sync::Arc::new(image),
            width: 0.5,
            opacity: 1.0,
            angle: 0.0,
            pages: String::new(),
        };
        let result = run(&[&source], Tool::Stamp(Stamp::Picture(picture)));
        assert!(result.errors.is_empty(), "{:?}", result.errors);
        assert_eq!(result.outputs, [t.path().join("a (watermarked).pdf")]);
        let page = &pages(&result.outputs[0])[0];
        // 50 × 25 points in the middle of 100 × 200.
        assert!(near(page, 50, 100, [0, 0, 255]));
        assert!(near(page, 50, 60, RED), "the page around it");
        assert!(!near(page, 20, 95, [0, 0, 255]));
    }
}
