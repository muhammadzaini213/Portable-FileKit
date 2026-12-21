//! Broken and hostile files for every tool that reads one. A clear error is fine; what fails is a
//! crash, a hang, running out of memory, or a half file that is left behind.

use crate::{
    archive::{self, Format},
    archive_tools::{self, ArchiveTask},
    image_tools::{self, ImageTask},
    jobs::{JobContext, JobResult, Task},
    media::testing::tagged,
    metadata::{self, MetadataTask},
    pdf::Allow,
    pdf_tools::{self, PdfTask, Split},
    picture::Level,
    sheet::{tests::PLAIN, Quality, Sheet},
    store::testing::TempDir,
};
use flate2::{write::ZlibEncoder, Compression};
use image::{ImageFormat, Rgb, RgbImage};
use lopdf::{dictionary, Document, Object, Stream};
use std::{
    fs,
    io::{Cursor, Write},
    path::{Path, PathBuf},
    sync::{atomic::AtomicBool, mpsc},
    thread,
    time::{Duration, Instant},
};

/// For one tool and one file. CI machines are slow, and tests are not optimised.
const LIMIT: Duration = Duration::from_secs(60);
/// How long one kind of file is tried.
const BUDGET: Duration = Duration::from_secs(8);
const MOST: usize = 400;

type Tool = fn(PathBuf) -> Box<dyn Task>;

/// Runs the tool on a thread like the one of the job engine, in the folder of the file. Whatever
/// it does not name as a result has to be gone afterwards.
fn attempt(label: &str, file: &Path, tool: Tool) -> JobResult {
    let folder = file.parent().unwrap();
    let before = fs::read_dir(folder).unwrap().count();
    let (send, done) = mpsc::channel();
    let (source, workspace) = (file.to_path_buf(), folder.with_extension("work"));
    // The name is all that is said when the stack is full.
    let job = thread::Builder::new().name(label.into()).spawn(move || {
        fs::create_dir_all(&workspace).unwrap();
        let result = tool(source).run(&JobContext::for_test(&workspace, &AtomicBool::new(false), &|_| {}));
        let _ = fs::remove_dir_all(&workspace);
        let _ = send.send(result.unwrap());
    });
    let job = job.unwrap();
    let result = match done.recv_timeout(LIMIT) {
        Ok(result) => result,
        Err(mpsc::RecvTimeoutError::Timeout) => panic!("{label}: it takes longer than {LIMIT:?}"),
        Err(_) => panic!("{label}: it crashed: {:?}", job.join().err().map(|e| e.downcast::<String>())),
    };
    assert!(!result.outputs.is_empty() || !result.errors.is_empty(), "{label}: nothing was said");
    for output in &result.outputs {
        let _ = fs::remove_dir_all(output).or_else(|_| fs::remove_file(output));
    }
    assert_eq!(fs::read_dir(folder).unwrap().count(), before, "{label}: something is left behind");
    result
}

/// Always the same numbers for the same seed.
struct Dice(u64);

impl Dice {
    fn below(&mut self, end: usize) -> usize {
        self.0 ^= self.0 << 13;
        self.0 ^= self.0 >> 7;
        self.0 ^= self.0 << 17;
        (self.0 % end.max(1) as u64) as usize
    }
}

fn damage(intact: &[u8], dice: &mut Dice) -> Vec<u8> {
    const EXTREMES: [u32; 6] = [u32::MAX, 0, 0x7FFF_FFFF, 0x8000_0000, 0x1000_0000, 0x00FF_FFFF];
    let mut bytes = intact.to_vec();
    let at = dice.below(bytes.len());
    let end = at + dice.below((bytes.len() - at).min(400));
    match dice.below(6) {
        0 => bytes.truncate(at),
        1 => {
            for _ in 0..=dice.below(8) {
                let at = dice.below(bytes.len());
                bytes[at] = dice.below(256) as u8;
            }
        }
        2 => {
            let number = EXTREMES[dice.below(EXTREMES.len())].to_be_bytes();
            bytes.iter_mut().skip(at).zip(number).for_each(|(byte, new)| *byte = new);
        }
        3 => drop(bytes.splice(at..at, intact[at..end].iter().copied())),
        4 => drop(bytes.drain(at..end)),
        // Other digits: the numbers of text formats.
        _ => {
            let digits: Vec<usize> = (0..bytes.len()).filter(|i| bytes[*i].is_ascii_digit()).collect();
            for _ in 0..3.min(digits.len()) {
                bytes[digits[dice.below(digits.len())]] = b'0' + dice.below(10) as u8;
            }
        }
    }
    bytes
}

/// Uses the tools on the intact file, and then on many damaged copies of it.
fn fuzz(name: &str, intact: &[u8], tools: &[(&str, Tool)]) {
    let t = TempDir::new();
    let file = t.dir("files").join(name);
    let mut dice = Dice(name.bytes().fold(0x9E37_79B9, |sum, b| sum.wrapping_mul(31).wrapping_add(b.into())));
    let started = Instant::now();
    let (mut count, mut worked) = (0, 0);
    while count == 0 || count < MOST && started.elapsed() < BUDGET {
        fs::write(&file, if count == 0 { intact.to_vec() } else { damage(intact, &mut dice) }).unwrap();
        for (tool, make) in tools {
            let result = attempt(&format!("{name} #{count}, {tool}"), &file, *make);
            if count == 0 {
                assert_eq!(result.errors, [], "{name}, {tool}: the intact file");
            }
            worked += usize::from(!result.outputs.is_empty());
        }
        count += 1;
    }
    println!("{name}: {count} files, {worked} results");
}

fn deflated(bytes: &[u8]) -> Vec<u8> {
    let mut encoder = ZlibEncoder::new(Vec::new(), Compression::best());
    encoder.write_all(bytes).unwrap();
    encoder.finish().unwrap()
}

// --- PDF ------------------------------------------------------------------------------

fn pdf_task(source: PathBuf, tool: pdf_tools::Tool) -> Box<dyn Task> {
    Box::new(PdfTask { sources: vec![source], tool })
}

const PDF_TOOLS: [(&str, Tool); 5] = [
    ("split", |p| pdf_task(p, pdf_tools::Tool::Split(Split::Every(1)))),
    ("images", |p| pdf_task(p, pdf_tools::Tool::ToImages { dpi: 36, format: "jpg".into() })),
    ("compress", |p| {
        let tool = pdf_tools::Tool::Compress {
            level: Level::Low,
            greyscale: true,
            keep_metadata: false,
            trash: None,
        };
        pdf_task(p, tool)
    }),
    ("protect", |p| {
        let allow = Allow { print: false, copy: true, edit: true };
        pdf_task(p, pdf_tools::Tool::Protect { open: "a".into(), owner: "b".into(), allow })
    }),
    ("metadata", |p| Box::new(MetadataTask { sources: vec![p] })),
];

/// Two pages with text, a large image and document info.
fn pdf() -> Document {
    let mut doc = Document::with_version("1.5");
    let parent = doc.new_object_id();
    let pixels: Vec<u8> = (0..90_000_u32).map(|i| (i.wrapping_mul(2_654_435_761) >> 24) as u8).collect();
    let image = doc.add_object(Stream::new(
        dictionary! {
            "Type" => "XObject", "Subtype" => "Image", "Width" => 200, "Height" => 150,
            "ColorSpace" => "DeviceRGB", "BitsPerComponent" => 8,
        },
        pixels,
    ));
    let font = doc.add_object(dictionary! {
        "Type" => "Font", "Subtype" => "Type1", "BaseFont" => "Helvetica",
    });
    let kids: Vec<Object> = (0..2)
        .map(|_| {
            let draw = b"q 100 0 0 80 10 10 cm /I Do Q BT /F 12 Tf 10 150 Td (Hello) Tj ET".to_vec();
            let content = doc.add_object(Stream::new(dictionary! {}, draw));
            let resources = dictionary! {
                "XObject" => dictionary! { "I" => image }, "Font" => dictionary! { "F" => font },
            };
            let page = dictionary! {
                "Type" => "Page", "Parent" => parent, "Contents" => content, "Resources" => resources,
                "MediaBox" => vec![0.into(), 0.into(), 200.into(), 200.into()],
            };
            doc.add_object(page).into()
        })
        .collect();
    doc.set_object(parent, dictionary! { "Type" => "Pages", "Kids" => kids, "Count" => 2 });
    let root = doc.add_object(dictionary! { "Type" => "Catalog", "Pages" => parent });
    let info = doc.add_object(dictionary! { "Title" => Object::string_literal("Title") });
    doc.trailer.set("Root", root);
    doc.trailer.set("Info", info);
    doc.compress();
    doc
}

#[test]
fn damaged_pdfs() {
    let (mut classic, mut packed) = (Vec::new(), Vec::new());
    pdf().save_to(&mut classic).unwrap();
    pdf().save_modern(&mut packed).unwrap();
    fuzz("classic.pdf", &classic, &PDF_TOOLS);
    fuzz("packed.pdf", &packed, &PDF_TOOLS);
}

#[test]
fn damaged_protected_pdfs() {
    let (mut doc, mut locked) = (pdf(), Vec::new());
    crate::pdf::protect(&mut doc, "a", "b", Allow { print: false, copy: true, edit: true }).unwrap();
    crate::pdf::write(&mut doc, &mut locked).unwrap();
    let unlock: Tool = |p| pdf_task(p, pdf_tools::Tool::Unlock { password: "a".into() });
    fuzz("locked.pdf", &locked, &[("unlock", unlock)]);
}

/// "n 0 obj" with these contents and a correct table; the first is the catalog.
fn raw_pdf(objects: &[Vec<u8>]) -> Vec<u8> {
    let (mut out, mut table) = (b"%PDF-1.7\n".to_vec(), String::new());
    for (i, object) in objects.iter().enumerate() {
        table += &format!("{:010} 00000 n \n", out.len());
        out.extend_from_slice(format!("{} 0 obj\n", i + 1).as_bytes());
        out.extend_from_slice(object);
        out.extend_from_slice(b"\nendobj\n");
    }
    let (at, count) = (out.len(), objects.len() + 1);
    let end = format!(
        "xref\n0 {count}\n0000000000 65535 f \n{table}trailer\n<< /Size {count} /Root 1 0 R >>\nstartxref\n{at}\n%%EOF\n"
    );
    out.extend_from_slice(end.as_bytes());
    out
}

fn stream(dict: &str, data: &[u8]) -> Vec<u8> {
    let head = format!("<< {dict} /Length {} >>\nstream\n", data.len());
    [head.as_bytes(), data, b"\nendstream"].concat()
}

/// One page of 200 × 200 with more entries, and more objects from number 4 on.
fn page_with(entries: &str, more: &[Vec<u8>]) -> Vec<u8> {
    let page = format!("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] {entries} >>");
    let start = ["<< /Type /Catalog /Pages 2 0 R >>", "<< /Type /Pages /Kids [3 0 R] /Count 1 >>", &page];
    raw_pdf(&start.iter().map(|s| s.as_bytes().to_vec()).chain(more.iter().cloned()).collect::<Vec<_>>())
}

#[test]
fn hostile_pdfs() {
    let deep = |open: &str, close: &str| open.repeat(200_000) + &close.repeat(200_000);
    let tree = |kids: &str| {
        let pages = format!("<< /Type /Pages /Kids {kids} /Count 9 /Parent 2 0 R >>");
        raw_pdf(&[b"<< /Type /Catalog /Pages 2 0 R >>".to_vec(), pages.into_bytes()])
    };
    let zeros = deflated(&vec![0; 100 << 20]);
    let chain: Vec<Vec<u8>> = (4..60_000).map(|i| format!("[{} 0 R]", i + 1).into_bytes()).collect();
    let form = "/Type /XObject /Subtype /Form /BBox [0 0 200 200] /Resources << /XObject << /F 5 0 R >> >>";
    let use_form = "/Contents 4 0 R /Resources << /XObject << /F 5 0 R >> >>";
    let image = "/Type /XObject /Subtype /Image /Width 60000 /Height 60000 /ColorSpace /DeviceRGB \
                 /BitsPerComponent 8 /Filter /FlateDecode";
    let files = [
        ("deep arrays", page_with(&format!("/A {}", deep("[", "]")), &[])),
        ("deep dictionaries", page_with(&format!("/A {}", deep("<</A ", ">>")), &[])),
        ("a page tree that contains itself", tree("[2 0 R 2 0 R]")),
        ("a page tree without pages", tree("[]")),
        ("a long chain of objects", page_with("/A 4 0 R", &chain)),
        ("a huge page", page_with("/MediaBox [0 0 1e9 1e9]", &[])),
        ("a page without a size", page_with("/MediaBox [0 0 0 0]", &[])),
        ("a page inside out", page_with("/MediaBox [1e38 1e38 -1e38 -1e38]", &[])),
        (
            "a form that draws itself",
            page_with(use_form, &[stream("", b"/F Do"), stream(form, b"/F Do /F Do")]),
        ),
        ("deep drawing", page_with("/Contents 4 0 R", &[stream("", deep("q ", "Q ").as_bytes())])),
        ("a content bomb", page_with("/Contents 4 0 R", &[stream("/Filter /FlateDecode", &zeros)])),
        ("a huge image", page_with(use_form, &[stream("", b"/F Do"), stream(image, &deflated(&[0; 1000]))])),
        ("filters without end", {
            let filters = format!("/Filter [{}]", "/FlateDecode ".repeat(10_000));
            page_with("/Contents 4 0 R", &[stream(&filters, &deflated(&[0; 1000]))])
        }),
    ];
    let t = TempDir::new();
    let file = t.dir("files").join("hostile.pdf");
    for (what, bytes) in files {
        fs::write(&file, bytes).unwrap();
        for (tool, make) in PDF_TOOLS {
            let started = Instant::now();
            let result = attempt(&format!("{what}, {tool}"), &file, make);
            println!("{what}, {tool}: {:?} after {:?}", result.errors, started.elapsed());
        }
    }
}

// --- Images ---------------------------------------------------------------------------

fn to_png(source: PathBuf) -> Box<dyn Task> {
    Box::new(ImageTask { sources: vec![source], tool: image_tools::Tool::Convert { to: "png".into() } })
}

fn to_jpg(source: PathBuf) -> Box<dyn Task> {
    Box::new(ImageTask { sources: vec![source], tool: image_tools::Tool::Convert { to: "jpg".into() } })
}

fn to_pdf(source: PathBuf) -> Box<dyn Task> {
    let sheet = Sheet { per_sheet: 2, quality: Quality::Low, ..PLAIN };
    pdf_task(source, pdf_tools::Tool::FromImages { sheet, turns: vec![1], name: String::new() })
}

fn clean(source: PathBuf) -> Box<dyn Task> {
    Box::new(MetadataTask { sources: vec![source] })
}

fn picture(format: ImageFormat) -> Vec<u8> {
    let mut bytes = Cursor::new(Vec::new());
    let image = RgbImage::from_fn(40, 30, |x, y| Rgb([(x * 6) as u8, (y * 8) as u8, (x * y) as u8]));
    let image = image::DynamicImage::from(image);
    // An icon has to have transparency.
    let image = if format == ImageFormat::Ico { image.to_rgba8().into() } else { image };
    image.write_to(&mut bytes, format).unwrap();
    bytes.into_inner()
}

#[test]
fn damaged_images() {
    for (name, format) in [("a.jpg", ImageFormat::Jpeg), ("a.webp", ImageFormat::WebP)] {
        fuzz(name, &picture(format), &[("convert", to_png), ("PDF", to_pdf), ("metadata", clean)]);
    }
    fuzz("a.png", &picture(ImageFormat::Png), &[("convert", to_jpg), ("PDF", to_pdf), ("metadata", clean)]);
    for (name, format) in [
        ("a.gif", ImageFormat::Gif),
        ("a.bmp", ImageFormat::Bmp),
        ("a.tiff", ImageFormat::Tiff),
        ("a.ico", ImageFormat::Ico),
    ] {
        fuzz(name, &picture(format), &[("convert", to_png)]);
    }
}

#[test]
fn hostile_images() {
    let mut png = picture(ImageFormat::Png);
    png[16..24].copy_from_slice(&[0, 0, 0xEA, 0x60, 0, 0, 0xEA, 0x60]); // 60,000 × 60,000
    let mut sum = flate2::Crc::new();
    sum.update(&png[12..29]);
    png[29..33].copy_from_slice(&sum.sum().to_be_bytes());
    let mut gif = picture(ImageFormat::Gif);
    gif[6..10].copy_from_slice(&[0x60, 0xEA, 0x60, 0xEA]);
    let mut bmp = picture(ImageFormat::Bmp);
    bmp[18..26].copy_from_slice(&[0x60, 0xEA, 0, 0, 0x60, 0xEA, 0, 0]);
    let t = TempDir::new();
    let folder = t.dir("files");
    for (name, bytes, make) in
        [("a.png", png, to_jpg as Tool), ("a.gif", gif, to_png), ("a.bmp", bmp, to_png)]
    {
        let file = folder.join(name);
        fs::write(&file, bytes).unwrap();
        let result = attempt(&format!("a huge {name}"), &file, make);
        assert_eq!(result.errors.first().map(|e| e.code.as_str()), Some("too_large"), "{name}");
    }

    let svg = |content: &str| {
        let space = r#"xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink""#;
        format!(r#"<svg {space} width="10" height="10">{content}</svg>"#)
    };
    let laughs: String =
        (1..10).map(|i| format!("<!ENTITY a{i} \"{}\">", format!("&a{};", i - 1).repeat(10))).collect();
    let laughs = format!("<!DOCTYPE svg [<!ENTITY a0 \"ha\">{laughs}]>{}", svg("<text>&a9;</text>"));
    let file = folder.join("a.svg");
    // The second one has more elements than are read at all.
    for (what, depth) in [("deep groups", 100_000), ("deeper groups", 600_000)] {
        fs::write(&file, svg(&("<g>".repeat(depth) + &"</g>".repeat(depth)))).unwrap();
        let result = attempt(what, &file, to_png);
        assert_eq!(result.errors.first().map(|e| e.code.as_str()), Some("too_large"), "{what}");
    }
    for (what, content) in [
        ("a group that uses itself", svg(r##"<g id="a"><use xlink:href="#a"/><use xlink:href="#a"/></g>"##)),
        ("a billion laughs", laughs),
    ] {
        fs::write(&file, content).unwrap();
        println!("{what}: {:?}", attempt(what, &file, to_png).errors);
    }
}

// --- Archives -------------------------------------------------------------------------

#[test]
fn damaged_archives() {
    let extract: Tool = |p| {
        let tool = archive_tools::Tool::Extract { password: "pw".into() };
        Box::new(ArchiveTask::new(vec![p], tool))
    };
    let t = TempDir::new();
    let folder = t.dir("content");
    fs::write(folder.join("one.txt"), "some text ".repeat(300)).unwrap();
    fs::write(folder.join("two.bin"), (0..2000_u32).map(|i| (i * i) as u8).collect::<Vec<_>>()).unwrap();
    for (format, password) in [
        (Format::Zip, ""),
        (Format::Zip, "pw"),
        (Format::SevenZ, ""),
        (Format::Tar, ""),
        (Format::TarGz, ""),
        (Format::TarXz, ""),
    ] {
        let tool =
            archive_tools::Tool::Create { format, level: archive::Level::Normal, password: password.into() };
        let mut task = ArchiveTask::new(vec![folder.clone()], tool);
        let made = task
            .run(&JobContext::for_test(t.path(), &AtomicBool::new(false), &|_| {}))
            .unwrap()
            .outputs
            .remove(0);
        let bytes = fs::read(&made).unwrap();
        fs::remove_file(made).unwrap();
        fuzz(&format!("a{password}.{}", format.id()), &bytes, &[("extract", extract)]);
    }
}

// --- Sound ----------------------------------------------------------------------------

#[test]
fn damaged_sound() {
    let t = TempDir::new();
    for (name, format) in [("a.mp3", "mp3"), ("a.m4a", "ipod"), ("a.flac", "flac")] {
        let bytes = fs::read(tagged(t.path(), name, format)).unwrap();
        fuzz(name, &bytes, &[("metadata", clean)]);
    }
}

// --- Many files -----------------------------------------------------------------------

#[test]
fn a_thousand_files() {
    let t = TempDir::new();
    let folder = t.dir("files");
    let bytes = picture(ImageFormat::Png);
    let sources: Vec<PathBuf> = (0..1000)
        .map(|i| {
            let path = folder.join(format!("{i:03}.png"));
            // Every tenth is broken.
            fs::write(&path, if i % 10 == 0 { &bytes[..60] } else { &bytes }).unwrap();
            path
        })
        .collect();
    let run = |mut task: Box<dyn Task>| {
        let result = task.run(&JobContext::for_test(t.path(), &AtomicBool::new(false), &|_| {})).unwrap();
        (result.outputs.len(), result.errors.len())
    };
    let tool = image_tools::Tool::Convert { to: "jpg".into() };
    assert_eq!(run(Box::new(ImageTask { sources: sources.clone(), tool })), (900, 100));
    assert_eq!(run(Box::new(MetadataTask { sources: sources.clone() })), (900, 100));
    assert!(sources.iter().filter(|p| metadata::inspect(p).is_ok()).count() == 900);
    let tool = archive_tools::Tool::Create {
        format: Format::Zip,
        level: archive::Level::Fastest,
        password: "".into(),
    };
    assert_eq!(run(Box::new(ArchiveTask::new(sources, tool))), (1, 0));
    assert_eq!(fs::read_dir(&folder).unwrap().count(), 1000 + 900 + 900 + 1);
}
