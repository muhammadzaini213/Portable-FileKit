#[cfg(test)]
mod abuse;
mod archive;
mod archive_tools;
mod codes;
mod compress_tools;
mod formats;
mod frame_tools;
mod frames;
mod fs;
mod image_tools;
mod installed;
mod jobs;
mod media;
mod media_tools;
mod metadata;
mod nearby;
mod ocr;
mod office;
mod outputs;
mod pdf;
mod pdf_tools;
mod picture;
mod redact;
mod rename;
mod scan;
mod sheet;
mod stamp;
mod store;
mod system;
mod transfer;
mod trash;
mod viewer;

use archive::Format;
use archive_tools::ArchiveTask;
use compress_tools::CompressTask;
use frame_tools::{FramesTask, SlideshowTask};
use fs::{FileEntry, Listing, OpError};
use image_tools::{Compress, ImageTask, Tool};
use jobs::{ActiveView, JobEngine, JobRecord};
use media_tools::MediaTask;
use metadata::{Found, MetadataTask};
use nearby::{Job, Nearby};
use ocr::OcrTask;
use office::OfficeTask;
use pdf::Allow;
use pdf_tools::{PageEdit, PdfTask, Preview, Split};
use picture::{Edit, Level};
use redact::Redaction;
use serde::Serialize;
use sheet::Sheet;
use stamp::{Numbers, Picture, Signature, Stamp, Watermark};
use std::{
    path::PathBuf,
    sync::{Arc, Mutex},
};
use tauri::{Emitter, Manager, State, WindowEvent};
use trash::{Trash, TrashItem};
use viewer::{Links, Song, View};

struct App {
    /// Where FileKit keeps its lists, such as the codes that were read.
    data: PathBuf,
    jobs: JobEngine,
    trash: Arc<Mutex<Trash>>,
    preview: Preview,
    links: Links,
    nearby: Arc<Nearby>,
}

impl App {
    fn trash(&self) -> std::sync::MutexGuard<'_, Trash> {
        self.trash.lock().unwrap_or_else(std::sync::PoisonError::into_inner)
    }
}

// Commands are `async` so that a slow drive never freezes the window.

#[tauri::command(async)]
fn places(app: tauri::AppHandle) -> Vec<system::Place> {
    system::places(&app)
}

#[tauri::command(async)]
fn list_dir(path: PathBuf) -> Result<Listing, OpError> {
    fs::list(&path)
}

#[tauri::command(async)]
fn files_inside(paths: Vec<PathBuf>, subfolders: bool) -> fs::Found {
    const LIMIT: usize = 20_000;
    fs::files_inside(&paths, subfolders, LIMIT)
}

#[tauri::command(async)]
fn new_folder(parent: PathBuf, name: String) -> Result<PathBuf, OpError> {
    fs::new_folder(&parent, &name)
}

#[tauri::command(async)]
fn rename_item(path: PathBuf, name: String) -> Result<PathBuf, OpError> {
    fs::rename(&path, &name)
}

/// The new names of many files, in the order of their numbers, with what stops each one.
#[tauri::command(async)]
fn rename_plan(paths: Vec<PathBuf>, rule: rename::Rule) -> Result<Vec<rename::Planned>, OpError> {
    rename::plan(&paths, &rule)
}

/// Renames all of them or none; returns what was done, to undo it.
#[tauri::command(async)]
fn rename_many(paths: Vec<PathBuf>, rule: rename::Rule) -> Result<Vec<rename::Move>, OpError> {
    let moves = rename::plan(&paths, &rule)?
        .into_iter()
        .map(|p| rename::Move { to: p.path.with_file_name(&p.name), from: p.path })
        .collect::<Vec<_>>();
    rename::apply(&moves)
}

#[tauri::command(async)]
fn rename_undo(moves: Vec<rename::Move>) -> Result<Vec<rename::Move>, OpError> {
    rename::undo(&moves)
}

#[tauri::command(async)]
fn open_path(path: PathBuf) -> Result<(), OpError> {
    Ok(system::open(&path)?)
}

/// A link to a picture, audio or video for the window (spec/VIEWER.md).
#[tauri::command(async)]
fn view_file(app: State<App>, path: PathBuf) -> Result<View, OpError> {
    Ok(app.links.open(&path)?)
}

#[tauri::command(async)]
fn view_closed(app: State<App>) {
    app.links.close();
}

#[tauri::command(async)]
fn song_about(path: PathBuf) -> Song {
    viewer::song(&path)
}

#[tauri::command(async)]
fn reveal_path(path: PathBuf) -> Result<(), OpError> {
    Ok(system::reveal(&path)?)
}

/// Returns the items that could not be moved to the trash.
#[tauri::command(async)]
fn trash_items(app: State<App>, paths: Vec<PathBuf>) -> Vec<(PathBuf, OpError)> {
    app.trash().move_in(&paths)
}

#[derive(Serialize)]
struct TrashList {
    items: Vec<TrashItem>,
    days: u64,
}

#[tauri::command(async)]
fn trash_list(app: State<App>) -> TrashList {
    TrashList { items: app.trash().list(), days: trash::KEEP_DAYS }
}

#[tauri::command(async)]
fn trash_restore(app: State<App>, id: String) -> Result<PathBuf, OpError> {
    app.trash().restore(&id)
}

#[tauri::command(async)]
fn trash_delete(app: State<App>, id: String) -> Result<(), OpError> {
    app.trash().delete(&id)
}

#[tauri::command(async)]
fn trash_empty(app: State<App>) -> Result<(), OpError> {
    app.trash().empty()
}

#[tauri::command(async)]
fn transfer(app: State<App>, sources: Vec<PathBuf>, destination: PathBuf, move_items: bool) -> String {
    app.jobs.submit(Box::new(transfer::Transfer { sources, destination, move_items }))
}

#[tauri::command(async)]
fn convert_targets(paths: Vec<PathBuf>) -> Vec<image_tools::Target> {
    image_tools::targets(&paths)
}

#[tauri::command(async)]
fn convert_images(app: State<App>, sources: Vec<PathBuf>, to: String) -> String {
    app.jobs.submit(Box::new(ImageTask { sources, tool: Tool::Convert { to } }))
}

#[tauri::command(async)]
fn estimate_images(paths: Vec<PathBuf>) -> Option<[u64; 3]> {
    image_tools::estimates(&paths)
}

#[tauri::command(async)]
fn compress_images(
    app: State<App>,
    sources: Vec<PathBuf>,
    how: Compress,
    keep_metadata: bool,
    keep_original: bool,
) -> String {
    let trash = (!keep_original).then(|| app.trash.clone());
    app.jobs.submit(Box::new(ImageTask { sources, tool: Tool::Compress { how, keep_metadata, trash } }))
}

/// Images, PDFs, audio and video together, all at the same level.
#[tauri::command(async)]
fn compress_files(
    app: State<App>,
    sources: Vec<PathBuf>,
    level: Level,
    keep_metadata: bool,
    keep_original: bool,
) -> String {
    let trash = (!keep_original).then(|| app.trash.clone());
    app.jobs.submit(Box::new(CompressTask::new(sources, level, keep_metadata, trash)))
}

#[tauri::command(async)]
fn edit_images(app: State<App>, sources: Vec<PathBuf>, edit: Edit, keep_metadata: bool) -> String {
    app.jobs.submit(Box::new(ImageTask { sources, tool: Tool::Edit { edit, keep_metadata } }))
}

/// The width and height of images as they are shown, or nothing for one that cannot be read.
#[tauri::command(async)]
fn image_sizes(paths: Vec<PathBuf>) -> Vec<Option<(u32, u32)>> {
    paths.iter().map(|path| pdf_tools::image_size(path).ok()).collect()
}

/// A small picture for a dialog, with quarter turns to the right.
#[tauri::command(async)]
fn image_preview(path: PathBuf, turns: u32, side: u32) -> Result<String, OpError> {
    Ok(pdf_tools::image_preview(&path, turns, side)?)
}

/// The first pages of a PDF from images.
#[derive(Serialize)]
struct Plan {
    count: usize,
    pages: Vec<sheet::Page>,
}

/// `sizes` are the ones of `image_sizes`, already turned.
#[tauri::command(async)]
fn plan_sheets(sizes: Vec<(f64, f64)>, sheet: Sheet) -> Result<Plan, OpError> {
    const SHOWN: usize = 12;
    let mut pages = sheet::plan(&sizes, &sheet)?;
    let count = pages.len();
    pages.truncate(SHOWN);
    Ok(Plan { count, pages })
}

/// Opens a PDF for a dialog and returns the number of its pages.
#[tauri::command(async)]
fn pdf_open(app: State<App>, path: PathBuf) -> Result<usize, OpError> {
    Ok(app.preview.open(path)?)
}

#[tauri::command(async)]
fn pdf_page(app: State<App>, path: PathBuf, page: usize, side: u32) -> Result<String, OpError> {
    Ok(app.preview.page(&path, page, side)?)
}

#[tauri::command(async)]
fn pdf_close(app: State<App>) {
    app.preview.close();
}

#[tauri::command(async)]
fn images_to_pdf(
    app: State<App>,
    sources: Vec<PathBuf>,
    turns: Vec<u32>,
    sheet: Sheet,
    name: String,
) -> Result<String, OpError> {
    let name = name.trim().to_string();
    if !name.is_empty() && !fs::valid_name(&format!("{name}.pdf")) {
        return Err(OpError::new("invalid_name"));
    }
    let tool = pdf_tools::Tool::FromImages { sheet, turns, name };
    Ok(app.jobs.submit(Box::new(PdfTask { sources, tool })))
}

#[tauri::command(async)]
fn pdf_to_images(app: State<App>, sources: Vec<PathBuf>, dpi: u32, format: String) -> String {
    app.jobs.submit(Box::new(PdfTask { sources, tool: pdf_tools::Tool::ToImages { dpi, format } }))
}

#[tauri::command(async)]
fn merge_pdf(app: State<App>, sources: Vec<PathBuf>) -> String {
    app.jobs.submit(Box::new(PdfTask { sources, tool: pdf_tools::Tool::Merge }))
}

#[tauri::command(async)]
fn edit_pdf(app: State<App>, source: PathBuf, pages: Vec<PageEdit>) -> String {
    app.jobs.submit(Box::new(PdfTask { sources: vec![source], tool: pdf_tools::Tool::Pages(pages) }))
}

/// Splits after every `every` pages.
#[tauri::command(async)]
fn split_pdf(app: State<App>, source: PathBuf, every: usize) -> String {
    let tool = pdf_tools::Tool::Split(Split::Every(every));
    app.jobs.submit(Box::new(PdfTask { sources: vec![source], tool }))
}

/// One new PDF with `pages`, such as "1-3,5", of a PDF with `count` pages.
#[tauri::command(async)]
fn extract_pdf(app: State<App>, source: PathBuf, pages: String, count: usize) -> Result<String, OpError> {
    let pages = pdf::parse_pages(&pages, count);
    let pages = pages.ok_or(OpError { code: "pdf_bad_range", detail: count.to_string() })?;
    let tool = pdf_tools::Tool::Split(Split::Extract(pages));
    Ok(app.jobs.submit(Box::new(PdfTask { sources: vec![source], tool })))
}

#[tauri::command(async)]
fn compress_pdf(
    app: State<App>,
    sources: Vec<PathBuf>,
    level: Level,
    greyscale: bool,
    keep_metadata: bool,
    keep_original: bool,
) -> String {
    let trash = (!keep_original).then(|| app.trash.clone());
    let tool = pdf_tools::Tool::Compress { level, greyscale, keep_metadata, trash };
    app.jobs.submit(Box::new(PdfTask { sources, tool }))
}

/// `open` may be empty if `allow` is limited; `owner` lifts the limits.
#[tauri::command(async)]
fn protect_pdf(app: State<App>, sources: Vec<PathBuf>, open: String, owner: String, allow: Allow) -> String {
    let tool = pdf_tools::Tool::Protect { open, owner, allow };
    app.jobs.submit(Box::new(PdfTask { sources, tool }))
}

#[tauri::command(async)]
fn unlock_pdf(app: State<App>, sources: Vec<PathBuf>, password: String) -> String {
    app.jobs.submit(Box::new(PdfTask { sources, tool: pdf_tools::Tool::Unlock { password } }))
}

/// Page numbers on every page of each PDF.
#[tauri::command(async)]
fn number_pdf(app: State<App>, sources: Vec<PathBuf>, numbers: Numbers) -> String {
    app.jobs.submit(Box::new(PdfTask { sources, tool: pdf_tools::Tool::Stamp(Stamp::Numbers(numbers)) }))
}

/// A text across the pages of each PDF: all of them, or those in `watermark.pages`.
#[tauri::command(async)]
fn watermark_pdf(app: State<App>, sources: Vec<PathBuf>, watermark: Watermark) -> Result<String, OpError> {
    let pages = watermark.pages.trim();
    if !pages.is_empty() && stamp::chosen_pages(pages, 0).is_none() {
        return Err(OpError::new("stamp_bad_pages"));
    }
    if watermark.text.trim().is_empty() {
        return Err(OpError::new("stamp_no_text"));
    }
    let tool = pdf_tools::Tool::Stamp(Stamp::Watermark(watermark));
    Ok(app.jobs.submit(Box::new(PdfTask { sources, tool })))
}

/// How a picture goes on the pages as a watermark.
#[derive(serde::Deserialize)]
#[serde(rename_all = "camelCase")]
struct PictureOptions {
    width: f64,
    opacity: f64,
    angle: f64,
    pages: String,
}

/// A picture across the pages of each PDF.
#[tauri::command(async)]
fn picture_watermark_pdf(
    app: State<App>,
    sources: Vec<PathBuf>,
    image: PathBuf,
    picture: PictureOptions,
) -> Result<String, OpError> {
    check_pages(&picture.pages)?;
    let image = pdf_tools::stamp_picture(&image)?;
    let PictureOptions { width, opacity, angle, pages } = picture;
    let tool = pdf_tools::Tool::Stamp(Stamp::Picture(Picture { image, width, opacity, angle, pages }));
    Ok(app.jobs.submit(Box::new(PdfTask { sources, tool })))
}

/// A drawn signature on the last page of each PDF, or on the pages in `signature.pages`.
#[tauri::command(async)]
fn sign_pdf(app: State<App>, sources: Vec<PathBuf>, signature: Signature) -> Result<String, OpError> {
    check_pages(&signature.pages)?;
    if stamp::signature_bounds(&signature.strokes).is_none() {
        return Err(OpError::new("sign_empty"));
    }
    let tool = pdf_tools::Tool::Stamp(Stamp::Signature(signature));
    Ok(app.jobs.submit(Box::new(PdfTask { sources, tool })))
}

/// Takes away what is under the boxes and the words found, and blacks it out.
#[tauri::command(async)]
fn redact_pdf(app: State<App>, sources: Vec<PathBuf>, redaction: Redaction) -> Result<String, OpError> {
    if redaction.boxes.is_empty() && redaction.terms().is_empty() {
        return Err(OpError::new("redact_empty"));
    }
    Ok(app.jobs.submit(Box::new(PdfTask { sources, tool: pdf_tools::Tool::Redact(redaction) })))
}

fn check_pages(pages: &str) -> Result<(), OpError> {
    let pages = pages.trim();
    if !pages.is_empty() && stamp::chosen_pages(pages, 0).is_none() {
        return Err(OpError::new("stamp_bad_pages"));
    }
    Ok(())
}

/// What `clean_metadata` would remove from a file.
#[tauri::command(async)]
fn find_metadata(path: PathBuf) -> Result<Vec<Found>, OpError> {
    Ok(metadata::inspect(&path)?)
}

/// Files of other formats are left out.
#[tauri::command(async)]
fn clean_metadata(app: State<App>, mut sources: Vec<PathBuf>) -> String {
    sources.retain(|path| metadata::supported(path));
    app.jobs.submit(Box::new(MetadataTask { sources }))
}

/// Only ZIP and 7Z can have a password; an empty one means none.
#[tauri::command(async)]
fn create_archive(
    app: State<App>,
    sources: Vec<PathBuf>,
    format: Format,
    level: archive::Level,
    password: String,
) -> String {
    let tool = archive_tools::Tool::Create { format, level, password };
    app.jobs.submit(Box::new(ArchiveTask::new(sources, tool)))
}

#[tauri::command(async)]
fn extract_archives(app: State<App>, sources: Vec<PathBuf>, password: String) -> String {
    app.jobs.submit(Box::new(ArchiveTask::new(sources, archive_tools::Tool::Extract { password })))
}

#[tauri::command(async)]
fn convert_archives(app: State<App>, sources: Vec<PathBuf>, to: Format) -> String {
    app.jobs.submit(Box::new(ArchiveTask::new(sources, archive_tools::Tool::Convert { to })))
}

/// How long a video is, in seconds; 0 if that is not known.
#[tauri::command(async)]
fn media_length(path: PathBuf) -> f64 {
    media::Info::of(&path).map_or(0.0, |info| info.duration)
}

/// `kind` says what the sources are; the sound of a video is a tool for videos.
#[tauri::command(async)]
fn convert_media(
    app: State<App>,
    sources: Vec<PathBuf>,
    kind: media_tools::Kind,
    settings: media::Settings,
    keep_original: bool,
) -> String {
    let trash = (!keep_original).then(|| app.trash.clone());
    app.jobs.submit(Box::new(MediaTask { sources, kind, settings, shrink: false, trash }))
}

/// Pictures out of videos, each into a folder of its own (#41).
#[tauri::command(async)]
fn video_frames(app: State<App>, sources: Vec<PathBuf>, settings: frames::FrameSettings) -> String {
    app.jobs.submit(Box::new(FramesTask { sources, settings }))
}

/// One video of `sources` in their order, with the sound of `audio` if there is one.
#[tauri::command(async)]
fn slideshow(
    app: State<App>,
    sources: Vec<PathBuf>,
    audio: Option<PathBuf>,
    settings: frames::ShowSettings,
) -> String {
    app.jobs.submit(Box::new(SlideshowTask { sources, audio, settings }))
}

#[derive(Serialize)]
struct Engines {
    ffmpeg: installed::Engine,
    tesseract: installed::Engine,
    libreoffice: Option<PathBuf>,
}

/// What Settings shows about the programs FileKit works with, looked up every time.
#[tauri::command(async)]
fn engines() -> Engines {
    Engines { ffmpeg: media::engine(), tesseract: ocr::engine(), libreoffice: office::program() }
}

/// Where LibreOffice is; looked up every time, because it may have been installed just now.
#[tauri::command(async)]
fn find_libreoffice() -> Option<PathBuf> {
    office::program()
}

/// Opens the download page of LibreOffice in the browser. FileKit itself never goes online.
#[tauri::command(async)]
fn get_libreoffice() -> Result<(), OpError> {
    Ok(system::open_page("https://www.libreoffice.org/download/")?)
}

#[tauri::command(async)]
fn office_to_pdf(app: State<App>, sources: Vec<PathBuf>) -> String {
    app.jobs.submit(Box::new(OfficeTask { sources, to: "pdf".into() }))
}

#[tauri::command(async)]
fn office_targets(paths: Vec<PathBuf>) -> Vec<office::Target> {
    office::targets(&paths)
}

#[tauri::command(async)]
fn office_convert(app: State<App>, sources: Vec<PathBuf>, to: String) -> String {
    app.jobs.submit(Box::new(OfficeTask { sources, to }))
}

#[tauri::command(async)]
fn active_jobs(app: State<App>) -> Vec<ActiveView> {
    app.jobs.active()
}

#[tauri::command(async)]
fn cancel_job(app: State<App>, id: String) {
    app.jobs.cancel(&id);
}

#[tauri::command(async)]
fn history(app: State<App>) -> Vec<JobRecord> {
    app.jobs.history()
}

#[tauri::command(async)]
fn clear_history(app: State<App>) {
    app.jobs.clear_history();
}

#[tauri::command(async)]
fn recents(app: State<App>) -> Vec<FileEntry> {
    app.jobs.recents().iter().filter_map(|p| FileEntry::of(p)).collect()
}

/// What FileKit keeps about the user's files.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Usage {
    history: usize,
    recents: usize,
    trash: usize,
    trash_bytes: u64,
    temporary_bytes: u64,
    codes: usize,
}

#[tauri::command(async)]
fn data_usage(app: State<App>) -> Usage {
    let trash = app.trash().list();
    Usage {
        history: app.jobs.history().iter().filter(|r| r.state.finished()).count(),
        recents: app.jobs.recents().len(),
        trash: trash.len(),
        trash_bytes: trash.iter().map(|item| fs::size(&item.stored)).sum(),
        temporary_bytes: app.jobs.temporary().iter().map(|path| fs::size(path)).sum(),
        codes: codes::history(&app.data).len(),
    }
}

/// Clears the history, recent files, trash and temporary files. Language and theme stay.
#[tauri::command(async)]
fn clear_data(app: State<App>) -> Result<(), OpError> {
    if !app.jobs.clear_all() {
        return Err(OpError::new("busy"));
    }
    codes::forget(&app.data);
    app.trash().empty()
}

/// Cancels the jobs, waits until they have removed their partial files, then closes.
#[tauri::command(async)]
fn cancel_and_quit(handle: tauri::AppHandle, app: State<App>) {
    if !app.jobs.cancel_all_and_quit() {
        handle.exit(0);
    }
}

/// The codes in pictures; they are kept in the list of scanned codes.
#[tauri::command(async)]
fn codes_read(app: State<App>, paths: Vec<PathBuf>) -> Vec<codes::Found> {
    let mut found: Vec<codes::Found> = Vec::new();
    for path in &paths {
        for item in codes::read_file(path).unwrap_or_default() {
            if !found.contains(&item) {
                found.push(item);
            }
        }
    }
    codes::remember(&app.data, &found);
    found
}

#[tauri::command(async)]
fn codes_history(app: State<App>) -> Vec<codes::Scanned> {
    codes::history(&app.data)
}

#[tauri::command(async)]
fn codes_forget(app: State<App>) {
    codes::forget(&app.data);
}

/// A code as SVG for the dialog's preview, or why it cannot be made.
#[tauri::command(async)]
fn code_preview(content: String, style: codes::Style) -> Result<String, OpError> {
    let m = codes::modules(&content, style.format, style.ecc)
        .map_err(|p| OpError { code: p.code, detail: p.detail })?;
    let (dark, light) = style.colours();
    Ok(codes::svg(&m, 240, dark, light))
}

#[tauri::command(async)]
fn codes_create(
    app: State<App>,
    codes: Vec<(String, String)>,
    folder: PathBuf,
    style: codes::Style,
) -> Result<String, OpError> {
    if codes.is_empty() {
        return Err(OpError::new("code_empty"));
    }
    Ok(app.jobs.submit(Box::new(codes::CodesTask { codes, folder, style })))
}

/// The (name, content) of each code in a list, one a line or as CSV.
#[tauri::command(async)]
fn codes_list(text: String, csv: bool) -> Vec<(String, String)> {
    codes::list(&text, csv)
}

/// Whether readers may have trouble with these colours ("#rrggbb").
#[tauri::command(async)]
fn codes_hard_to_scan(dark: String, light: String) -> bool {
    match (codes::parse_colour(&dark), codes::parse_colour(&light)) {
        (Some(dark), Some(light)) => codes::hard_to_scan(dark, light),
        _ => false,
    }
}

/// Opens a link from a code in the browser; only web addresses, after the person saw it.
#[tauri::command(async)]
fn codes_open_link(url: String) -> Result<(), OpError> {
    let lower = url.to_lowercase();
    if !(lower.starts_with("http://") || lower.starts_with("https://")) {
        return Err(OpError::new("invalid"));
    }
    Ok(system::open_page(&url)?)
}

/// Sends `paths`, or receives into `folder`; what happens comes as "nearby" events with the number
/// this returns. With a `code` it calls the device that shows it, else it shows a code itself.
#[tauri::command(async)]
fn nearby_start(
    handle: tauri::AppHandle,
    app: State<App>,
    paths: Vec<PathBuf>,
    folder: Option<PathBuf>,
    code: Option<String>,
) -> u64 {
    let job = match folder {
        Some(folder) => Job::Receive(folder),
        None => Job::Send(paths),
    };
    let events = handle.clone();
    let tell = Arc::new(move |event: nearby::Event| drop(events.emit("nearby", event)));
    app.nearby.start(job, code, tell, move |results| {
        if let Some(app) = handle.try_state::<App>() {
            app.jobs.remember(results);
        }
    })
}

#[tauri::command(async)]
fn nearby_answer(app: State<App>, yes: bool) {
    app.nearby.answer(yes);
}

#[tauri::command(async)]
fn nearby_stop(app: State<App>) {
    app.nearby.stop();
}

/// A picture for the scanner's dialog, with the corners of the page found in it.
#[tauri::command(async)]
fn scan_find(path: PathBuf) -> Result<scan::Found, OpError> {
    Ok(scan::find(&path)?)
}

/// Pictures, each with its four corners, to one straightened PDF.
#[tauri::command(async)]
fn scan_pictures(
    app: State<App>,
    sources: Vec<PathBuf>,
    corners: Vec<Option<scan::Quad>>,
    colour: scan::Tone,
    paper: sheet::Paper,
) -> Result<String, OpError> {
    if sources.is_empty() || sources.len() != corners.len() {
        return Err(OpError::new("invalid"));
    }
    Ok(app.jobs.submit(Box::new(scan::ScanTask { sources, corners, colour, paper })))
}

/// Whether the bundled tesseract and its models are there.
#[tauri::command(async)]
fn ocr_available() -> bool {
    ocr::available()
}

#[tauri::command(async)]
fn ocr_files(app: State<App>, sources: Vec<PathBuf>, language: ocr::Language, text: bool) -> String {
    app.jobs.submit(Box::new(OcrTask { sources, language, text }))
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .register_asynchronous_uri_scheme_protocol(viewer::SCHEME, |context, request, responder| {
            let handle = context.app_handle().clone();
            std::thread::spawn(move || {
                let range = request.headers().get("range").map(|v| v.to_str().unwrap_or_default());
                let (path, query) = (request.uri().path(), request.uri().query());
                if let Some(app) = handle.try_state::<App>() {
                    responder.respond(app.links.answer(path, query, range));
                }
            });
        })
        .setup(|app| {
            let data = app.path().app_data_dir()?;
            if let Ok(resources) = app.path().resource_dir() {
                ocr::set_resources(resources);
            }
            let (events, quit) = (app.handle().clone(), app.handle().clone());
            let notify = Box::new(move |event| {
                let _ = events.emit("jobs", event);
            });
            app.manage(App {
                data: data.clone(),
                jobs: JobEngine::start(data.clone(), notify, move || quit.exit(0)),
                trash: Arc::new(Mutex::new(Trash::new(data))),
                preview: Preview::default(),
                links: Links::default(),
                nearby: Arc::default(),
            });
            Ok(())
        })
        .on_window_event(|window, event| {
            // Closing in the middle of a job would leave half a file: ask first.
            if let WindowEvent::CloseRequested { api, .. } = event {
                if window.try_state::<App>().is_some_and(|app| !app.jobs.is_idle()) {
                    api.prevent_close();
                    let _ = window.emit("close-blocked", ());
                } else if let Some(app) = window.try_state::<App>() {
                    app.nearby.stop();
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            places,
            list_dir,
            files_inside,
            new_folder,
            rename_item,
            rename_plan,
            rename_many,
            rename_undo,
            open_path,
            view_file,
            view_closed,
            song_about,
            reveal_path,
            trash_items,
            trash_list,
            trash_restore,
            trash_delete,
            trash_empty,
            transfer,
            convert_targets,
            convert_images,
            estimate_images,
            compress_images,
            compress_files,
            edit_images,
            pdf_open,
            pdf_page,
            pdf_close,
            image_sizes,
            image_preview,
            plan_sheets,
            images_to_pdf,
            pdf_to_images,
            merge_pdf,
            edit_pdf,
            split_pdf,
            extract_pdf,
            compress_pdf,
            protect_pdf,
            unlock_pdf,
            number_pdf,
            watermark_pdf,
            picture_watermark_pdf,
            sign_pdf,
            redact_pdf,
            find_metadata,
            clean_metadata,
            create_archive,
            extract_archives,
            convert_archives,
            media_length,
            convert_media,
            video_frames,
            slideshow,
            find_libreoffice,
            engines,
            get_libreoffice,
            office_to_pdf,
            office_targets,
            office_convert,
            ocr_available,
            scan_find,
            codes_read,
            codes_history,
            codes_forget,
            code_preview,
            codes_create,
            codes_list,
            codes_hard_to_scan,
            codes_open_link,
            nearby_start,
            nearby_answer,
            nearby_stop,
            scan_pictures,
            ocr_files,
            active_jobs,
            cancel_job,
            history,
            clear_history,
            recents,
            data_usage,
            clear_data,
            cancel_and_quit,
        ])
        .run(tauri::generate_context!())
        .expect("error while running FileKit");
}
