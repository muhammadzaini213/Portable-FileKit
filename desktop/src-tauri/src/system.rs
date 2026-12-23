//! Things the operating system does for us: common folders, drives, opening files.

use serde::Serialize;
use std::{
    io,
    path::{Path, PathBuf},
    process::{Command, Stdio},
};
use tauri::{AppHandle, Manager};

/// What another device shows as the name of this computer.
pub fn computer_name() -> String {
    let said = match std::env::consts::OS {
        "linux" => std::fs::read_to_string("/proc/sys/kernel/hostname").ok(),
        _ => std::env::var("COMPUTERNAME").ok(),
    };
    let name = said.map(|n| n.trim().to_string()).filter(|n| !n.is_empty());
    name.unwrap_or_else(|| if cfg!(target_os = "macos") { "Mac" } else { "Computer" }.into())
}

#[derive(Serialize)]
pub struct Place {
    /// "home", "desktop" … (translated by the UI) or "drive" (shown with its name).
    pub kind: &'static str,
    pub name: String,
    pub path: PathBuf,
}

/// The sidebar: the user's folders, then drives.
pub fn places(app: &AppHandle) -> Vec<Place> {
    let p = app.path();
    let home = p.home_dir().ok();
    let folders = [
        ("home", home.clone()),
        ("desktop", p.desktop_dir().ok()),
        ("documents", p.document_dir().ok()),
        ("downloads", p.download_dir().ok()),
        ("pictures", p.picture_dir().ok()),
        ("music", p.audio_dir().ok()),
        ("videos", p.video_dir().ok()),
    ];
    folders
        .into_iter()
        .filter_map(|(kind, path)| Some((kind, path?)))
        // Linux answers with the home folder for folders that are not set up.
        .filter(|(kind, path)| path.is_dir() && (*kind == "home" || Some(path) != home.as_ref()))
        .map(|(kind, path)| Place { kind, name: String::new(), path })
        .chain(drives().into_iter().map(|(name, path)| Place { kind: "drive", name, path }))
        .collect()
}

#[cfg(windows)]
fn drives() -> Vec<(String, PathBuf)> {
    ('A'..='Z')
        .map(|c| (format!("{c}:"), PathBuf::from(format!("{c}:\\"))))
        .filter(|(_, path)| path.is_dir())
        .collect()
}

#[cfg(not(windows))]
fn drives() -> Vec<(String, PathBuf)> {
    let user = std::env::var("USER").unwrap_or_default();
    let roots: Vec<PathBuf> = if cfg!(target_os = "macos") {
        vec!["/Volumes".into()]
    } else {
        let mut roots = vec![PathBuf::from("/mnt")];
        if !user.is_empty() {
            roots.push(Path::new("/media").join(&user));
            roots.push(Path::new("/run/media").join(&user));
        }
        roots
    };
    let mut drives = vec![("/".to_string(), PathBuf::from("/"))];
    for entry in roots.iter().filter_map(|r| std::fs::read_dir(r).ok()).flatten().flatten() {
        let link = entry.file_type().is_ok_and(|t| t.is_symlink()); // macOS links the system disk
        if !link && entry.path().is_dir() {
            drives.push((entry.file_name().to_string_lossy().into_owned(), entry.path()));
        }
    }
    drives
}

/// Opens a file with its default app.
pub fn open(path: &Path) -> io::Result<()> {
    require(path)?;
    #[cfg(windows)]
    let command = windows_explorer(path, false);
    #[cfg(target_os = "macos")]
    let command = with_args("open", &[path.as_os_str()]);
    #[cfg(all(unix, not(target_os = "macos")))]
    let command = with_args("xdg-open", &[path.as_os_str()]);
    spawn(command)
}

/// Shows a file in the system's file manager.
pub fn reveal(path: &Path) -> io::Result<()> {
    require(path)?;
    #[cfg(windows)]
    let command = windows_explorer(path, true);
    #[cfg(target_os = "macos")]
    let command = with_args("open", &["-R".as_ref(), path.as_os_str()]);
    #[cfg(all(unix, not(target_os = "macos")))]
    let command = with_args("xdg-open", &[path.parent().unwrap_or(path).as_os_str()]);
    spawn(command)
}

/// Opens a page in the browser. The address is part of FileKit, never of a file.
pub fn open_page(address: &str) -> io::Result<()> {
    #[cfg(windows)]
    let command = with_args("explorer.exe", &[address.as_ref()]);
    #[cfg(target_os = "macos")]
    let command = with_args("open", &[address.as_ref()]);
    #[cfg(all(unix, not(target_os = "macos")))]
    let command = with_args("xdg-open", &[address.as_ref()]);
    spawn(command)
}

/// Only a full path of something that exists: never an option or a web address.
fn require(path: &Path) -> io::Result<()> {
    if !path.is_absolute() {
        return Err(io::ErrorKind::InvalidInput.into());
    }
    std::fs::metadata(path).map(|_| ())
}

#[cfg(windows)]
fn windows_explorer(path: &Path, select: bool) -> Command {
    use std::os::windows::process::CommandExt;
    let mut command = Command::new("explorer.exe");
    // Explorer reads its own quoting; a Windows path cannot contain a quote.
    let option = if select { "/select," } else { "" };
    command.raw_arg(format!("{option}\"{}\"", path.display()));
    command
}

fn with_args(program: &str, args: &[&std::ffi::OsStr]) -> Command {
    let mut command = Command::new(program);
    command.args(args);
    separate(&mut command);
    command
}

/// Keeps what an AppImage sets for FileKit itself away from another program.
pub fn separate(command: &mut Command) {
    // Inside an AppImage these point into the image and would break the other app.
    if std::env::var_os("APPIMAGE").is_some() {
        for name in [
            "LD_LIBRARY_PATH",
            "GTK_PATH",
            "GTK_EXE_PREFIX",
            "GTK_DATA_PREFIX",
            "GTK_IM_MODULE_FILE",
            "GDK_PIXBUF_MODULE_FILE",
            "GDK_BACKEND",
            "GIO_MODULE_DIR",
            "GSETTINGS_SCHEMA_DIR",
            "PYTHONHOME",
            "PYTHONPATH",
            "XDG_DATA_DIRS",
            "QT_PLUGIN_PATH",
        ] {
            command.env_remove(name);
        }
    }
}

fn spawn(mut command: Command) -> io::Result<()> {
    let mut child = command.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null()).spawn()?;
    std::thread::spawn(move || child.wait()); // collects the process when it ends
    Ok(())
}
