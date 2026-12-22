//! Programs installed on this computer, found on `PATH` and then in the usual folders: an app
//! started from the desktop often gets a short `PATH`, on macOS above all. FileKit brings its own
//! ffmpeg and tesseract and uses an installed one only when its own copy is missing.

use serde::Serialize;
use std::{
    env,
    path::{Path, PathBuf},
};

/// One engine for Settings: whether FileKit's own copy is there, and one found on the computer.
#[derive(Debug, Serialize)]
pub struct Engine {
    pub bundled: bool,
    pub installed: Option<PathBuf>,
}

/// `name` (".exe" is added on Windows) on `PATH` or in the usual folders.
pub fn find(name: &str) -> Option<PathBuf> {
    let path = env::var_os("PATH").unwrap_or_default();
    find_in(env::split_paths(&path).chain(usual()), name)
}

/// The first folder that has `name` as a file. Relative folders and those of Snap are left out:
/// a Snap program cannot read FileKit's working folder.
fn find_in(folders: impl IntoIterator<Item = PathBuf>, name: &str) -> Option<PathBuf> {
    let file = format!("{name}{}", env::consts::EXE_SUFFIX);
    folders
        .into_iter()
        .filter(|dir| dir.is_absolute() && !dir.starts_with("/snap") && !dir.starts_with("/var/lib/snapd"))
        .map(|dir| dir.join(&file))
        .find(|p| p.is_file())
}

fn home(rest: &str) -> Option<PathBuf> {
    env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" }).map(|h| Path::new(&h).join(rest))
}

#[cfg(target_os = "macos")]
fn usual() -> Vec<PathBuf> {
    // Homebrew on Apple and Intel Macs, MacPorts.
    let mut all: Vec<PathBuf> =
        ["/opt/homebrew/bin", "/usr/local/bin", "/opt/local/bin", "/usr/bin"].map(PathBuf::from).into();
    all.extend(home(".local/bin"));
    all
}

#[cfg(all(unix, not(target_os = "macos")))]
fn usual() -> Vec<PathBuf> {
    let mut all: Vec<PathBuf> =
        ["/usr/bin", "/usr/local/bin", "/home/linuxbrew/.linuxbrew/bin"].map(PathBuf::from).into();
    all.extend(home(".local/bin"));
    all
}

#[cfg(windows)]
fn usual() -> Vec<PathBuf> {
    let under = |var: &str, rest: &str| env::var_os(var).map(|dir| Path::new(&dir).join(rest));
    [
        under("ProgramFiles", r"ffmpeg\bin"),
        under("ProgramFiles", "Tesseract-OCR"),
        under("ProgramFiles(x86)", "Tesseract-OCR"),
        under("LOCALAPPDATA", r"Programs\Tesseract-OCR"),
        under("LOCALAPPDATA", r"Microsoft\WinGet\Links"),
        under("ProgramData", r"chocolatey\bin"),
        home(r"scoop\shims"),
        Some(PathBuf::from(r"C:\ffmpeg\bin")),
    ]
    .into_iter()
    .flatten()
    .collect()
}

/// The folders where an installed tesseract may keep its models, for `program` found at its path.
pub fn tessdata_folders(program: &Path) -> Vec<PathBuf> {
    let mut all = Vec::new();
    // TESSDATA_PREFIX is the models folder itself, or the folder above it.
    if let Some(prefix) = env::var_os("TESSDATA_PREFIX").map(PathBuf::from) {
        all.extend([prefix.join("tessdata"), prefix]);
    }
    if let Some(dir) = program.parent() {
        // Windows keeps them next to the program, Homebrew and others in share/ next to bin/.
        all.push(dir.join("tessdata"));
        all.extend(dir.parent().map(|up| up.join("share").join("tessdata")));
    }
    for base in
        ["/usr/share/tesseract-ocr/5", "/usr/share/tesseract-ocr/4.00", "/usr/share", "/usr/local/share"]
    {
        all.push(Path::new(base).join("tessdata"));
    }
    all
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;

    #[test]
    fn finds_the_first_program_in_the_folders() {
        let t = TempDir::new();
        let exe = |dir: &str| t.file(&format!("{dir}/ffmpeg{}", env::consts::EXE_SUFFIX), "");
        let (second, third) = (exe("b"), exe("c"));
        t.dir("a");
        t.dir(&format!("d/ffmpeg{}", env::consts::EXE_SUFFIX)); // a folder of that name is no program
        let folders = |names: &[&str]| names.iter().map(|n| t.path().join(n)).collect::<Vec<_>>();
        assert_eq!(find_in(folders(&["a", "b", "c"]), "ffmpeg"), Some(second));
        assert_eq!(find_in(folders(&["d", "c"]), "ffmpeg"), Some(third));
        assert_eq!(find_in(folders(&["a"]), "ffmpeg"), None);
        assert_eq!(find_in([PathBuf::from("b")], "ffmpeg"), None, "a relative folder");
        assert_eq!(find_in([PathBuf::from("/snap/bin")], "ffmpeg"), None);
    }

    #[test]
    fn looks_for_models_next_to_the_program() {
        let bin = Path::new("/opt/tools/bin/tesseract");
        let folders = tessdata_folders(bin);
        assert!(folders.contains(&PathBuf::from("/opt/tools/bin/tessdata")));
        assert!(folders.contains(&Path::new("/opt/tools/share").join("tessdata")));
        assert!(folders.contains(&Path::new("/usr/share/tesseract-ocr/5").join("tessdata")));
    }
}
