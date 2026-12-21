mod formats;
mod fs;
mod image_tools;
mod jobs;
mod picture;
mod store;
mod system;
mod transfer;
mod trash;

use fs::{FileEntry, Listing, OpError};
use image_tools::{Compress, ImageTask, Tool};
use jobs::{ActiveView, JobEngine, JobRecord};
use picture::Edit;
use serde::Serialize;
use std::{
    path::PathBuf,
    sync::{Arc, Mutex},
};
use tauri::{Emitter, Manager, State, WindowEvent};
use trash::{Trash, TrashItem};

struct App {
    jobs: JobEngine,
    trash: Arc<Mutex<Trash>>,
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
fn new_folder(parent: PathBuf, name: String) -> Result<PathBuf, OpError> {
    fs::new_folder(&parent, &name)
}

#[tauri::command(async)]
fn rename_item(path: PathBuf, name: String) -> Result<PathBuf, OpError> {
    fs::rename(&path, &name)
}

#[tauri::command(async)]
fn open_path(path: PathBuf) -> Result<(), OpError> {
    Ok(system::open(&path)?)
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

#[tauri::command(async)]
fn edit_images(app: State<App>, sources: Vec<PathBuf>, edit: Edit, keep_metadata: bool) -> String {
    app.jobs.submit(Box::new(ImageTask { sources, tool: Tool::Edit { edit, keep_metadata } }))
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

/// Cancels the jobs, waits until they have removed their partial files, then closes.
#[tauri::command(async)]
fn cancel_and_quit(handle: tauri::AppHandle, app: State<App>) {
    if !app.jobs.cancel_all_and_quit() {
        handle.exit(0);
    }
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .setup(|app| {
            let data = app.path().app_data_dir()?;
            let (events, quit) = (app.handle().clone(), app.handle().clone());
            let notify = Box::new(move |event| {
                let _ = events.emit("jobs", event);
            });
            app.manage(App {
                jobs: JobEngine::start(data.clone(), notify, move || quit.exit(0)),
                trash: Arc::new(Mutex::new(Trash::new(data))),
            });
            Ok(())
        })
        .on_window_event(|window, event| {
            // Closing in the middle of a job would leave half a file: ask first.
            if let WindowEvent::CloseRequested { api, .. } = event {
                if window.try_state::<App>().is_some_and(|app| !app.jobs.is_idle()) {
                    api.prevent_close();
                    let _ = window.emit("close-blocked", ());
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            places,
            list_dir,
            new_folder,
            rename_item,
            open_path,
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
            edit_images,
            active_jobs,
            cancel_job,
            history,
            clear_history,
            recents,
            cancel_and_quit,
        ])
        .run(tauri::generate_context!())
        .expect("error while running FileKit");
}
