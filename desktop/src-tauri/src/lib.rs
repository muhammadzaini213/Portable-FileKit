mod fs;

use tauri::Manager;

/// Starting folder for the browser.
#[tauri::command]
fn home_dir(app: tauri::AppHandle) -> Result<String, String> {
    app.path()
        .home_dir()
        .map(|p| p.to_string_lossy().into_owned())
        .map_err(|e| e.to_string())
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .invoke_handler(tauri::generate_handler![home_dir, fs::list_dir])
        .run(tauri::generate_context!())
        .expect("error while running FileKit");
}
