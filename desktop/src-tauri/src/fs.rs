//! Listing folders and quick operations inside one folder. Copy and move can take long, so
//! they run as jobs (`transfer.rs`).

use serde::Serialize;
use std::{
    fs, io,
    path::{Path, PathBuf},
};

/// Why an operation failed; the UI has a sentence for each `code`.
#[derive(Debug, Serialize, PartialEq)]
pub struct OpError {
    pub code: &'static str,
    pub detail: String,
}

impl OpError {
    pub fn new(code: &'static str) -> Self {
        Self { code, detail: String::new() }
    }
}

impl From<io::Error> for OpError {
    fn from(e: io::Error) -> Self {
        let code = match e.kind() {
            io::ErrorKind::PermissionDenied => "denied",
            io::ErrorKind::NotFound => "missing",
            _ => "failed",
        };
        Self { code, detail: e.to_string() }
    }
}

#[derive(Serialize)]
pub struct FileEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub is_link: bool,
    pub size: u64,
    /// Seconds since the Unix epoch, if the platform reports it.
    pub modified: Option<u64>,
}

impl FileEntry {
    pub fn of(path: &Path) -> Option<Self> {
        let own = fs::symlink_metadata(path).ok()?;
        // Follow links, so a link to a folder is a folder; a broken link shows as itself.
        let meta = fs::metadata(path).unwrap_or_else(|_| own.clone());
        Some(Self {
            name: path.file_name()?.to_string_lossy().into_owned(),
            path: path.to_string_lossy().into_owned(),
            is_dir: meta.is_dir(),
            is_link: own.file_type().is_symlink(),
            size: if meta.is_dir() { 0 } else { meta.len() },
            modified: meta
                .modified()
                .ok()
                .and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok())
                .map(|d| d.as_secs()),
        })
    }
}

#[derive(Serialize)]
pub struct Listing {
    pub path: String,
    pub parent: Option<String>,
    pub entries: Vec<FileEntry>,
}

/// Lists `path`, folders first, then by name (case-insensitive). Hidden files are skipped.
pub fn list(dir: &Path) -> Result<Listing, OpError> {
    let mut entries: Vec<FileEntry> = fs::read_dir(dir)?
        .filter_map(Result::ok)
        .filter(|e| !is_hidden(e))
        .filter_map(|e| FileEntry::of(&e.path()))
        .collect();
    entries.sort_by_cached_key(|e| (!e.is_dir, e.name.to_lowercase()));
    Ok(Listing {
        path: dir.to_string_lossy().into_owned(),
        parent: dir.parent().map(|p| p.to_string_lossy().into_owned()),
        entries,
    })
}

fn is_hidden(entry: &fs::DirEntry) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        const HIDDEN: u32 = 0x2;
        if entry.metadata().is_ok_and(|m| m.file_attributes() & HIDDEN != 0) {
            return true;
        }
    }
    entry.file_name().to_string_lossy().starts_with('.')
}

/// True if something has this path, a broken link included.
pub fn taken(path: &Path) -> bool {
    fs::symlink_metadata(path).is_ok()
}

/// The strictest rules of the three systems: names stay valid on a USB stick or a share.
pub fn valid_name(name: &str) -> bool {
    const RESERVED: [&str; 4] = ["CON", "PRN", "AUX", "NUL"];
    let stem = name.split('.').next().unwrap_or("").trim_end().to_ascii_uppercase();
    let port = (stem.starts_with("COM") || stem.starts_with("LPT"))
        && stem.len() == 4
        && stem.ends_with(|c: char| c.is_ascii_digit() && c != '0');
    let windows_ok = !name.contains(['\\', ':', '*', '?', '"', '<', '>', '|'])
        && !name.ends_with(['.', ' '])
        && !RESERVED.contains(&stem.as_str())
        && !port;
    !name.trim_matches(['.', ' ']).is_empty()
        && !name.contains('/')
        && !name.chars().any(char::is_control)
        && name.len() <= 255
        && (windows_ok || !cfg!(windows))
}

pub fn new_folder(parent: &Path, name: &str) -> Result<PathBuf, OpError> {
    let name = name.trim();
    if !valid_name(name) {
        return Err(OpError::new("invalid_name"));
    }
    let dir = parent.join(name);
    if taken(&dir) {
        return Err(OpError::new("exists"));
    }
    fs::create_dir(&dir)?;
    Ok(dir)
}

pub fn rename(path: &Path, name: &str) -> Result<PathBuf, OpError> {
    let name = name.trim();
    if !valid_name(name) {
        return Err(OpError::new("invalid_name"));
    }
    let target = path.with_file_name(name);
    if target == path {
        return Ok(target);
    }
    // On Windows and macOS "a" and "A" are one file: changing only the case is allowed.
    if taken(&target) && !same_name_other_case(path, &target) {
        return Err(OpError::new("exists"));
    }
    fs::rename(path, &target)?;
    Ok(target)
}

fn same_name_other_case(a: &Path, b: &Path) -> bool {
    let lower = |p: &Path| p.file_name().map(|n| n.to_string_lossy().to_lowercase());
    lower(a) == lower(b) && matches!((fs::canonicalize(a), fs::canonicalize(b)), (Ok(x), Ok(y)) if x == y)
}

/// "name.ext" → "name (2).ext", the first one that is free in `dir`.
pub fn free_path(dir: &Path, name: &str) -> PathBuf {
    let first = dir.join(name);
    if !taken(&first) {
        return first;
    }
    let dot = name.rfind('.').filter(|&i| i > 0).unwrap_or(name.len());
    // "a.tar (2).gz" would be another kind of file than "a (2).tar.gz".
    let dot = name[..dot].strip_suffix(".tar").filter(|base| !base.is_empty()).map_or(dot, str::len);
    let (base, ext) = name.split_at(dot);
    (2u32..).map(|n| dir.join(format!("{base} ({n}){ext}"))).find(|p| !taken(p)).expect("a free name")
}

/// Deletes a file, a link (not what it points to) or a folder with everything in it.
pub fn delete_tree(path: &Path) -> io::Result<()> {
    let kind = fs::symlink_metadata(path)?.file_type();
    if kind.is_dir() {
        fs::remove_dir_all(path)
    } else if cfg!(windows) && kind.is_symlink() {
        // Windows removes a link to a folder like a folder.
        fs::remove_file(path).or_else(|_| fs::remove_dir(path))
    } else {
        fs::remove_file(path)
    }
}

/// How many bytes a file, or a folder with everything in it, takes. Links are not followed.
pub fn size(path: &Path) -> u64 {
    match fs::symlink_metadata(path) {
        Ok(meta) if meta.is_dir() => {
            fs::read_dir(path).map_or(0, |entries| entries.flatten().map(|e| size(&e.path())).sum())
        }
        Ok(meta) => meta.len(),
        Err(_) => 0,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;

    #[test]
    fn lists_folders_first_and_skips_hidden() {
        let t = TempDir::new();
        t.file("b.txt", "12345");
        t.file("A.txt", "");
        t.file(".hidden", "");
        t.dir("zoo");
        let list = list(t.path()).unwrap();
        let names: Vec<_> = list.entries.iter().map(|e| e.name.as_str()).collect();
        assert_eq!(names, ["zoo", "A.txt", "b.txt"]);
        assert_eq!(list.entries[2].size, 5);
        assert!(list.parent.is_some());
    }

    #[cfg(unix)]
    #[test]
    fn a_link_to_a_folder_is_a_folder() {
        let t = TempDir::new();
        let real = t.dir("real");
        std::os::unix::fs::symlink(&real, t.path().join("link")).unwrap();
        std::os::unix::fs::symlink("nowhere", t.path().join("broken")).unwrap();
        let entries = list(t.path()).unwrap().entries;
        let get = |n: &str| entries.iter().find(|e| e.name == n).unwrap();
        assert!(get("link").is_dir && get("link").is_link);
        assert!(!get("broken").is_dir && get("broken").is_link);
        delete_tree(&t.path().join("link")).unwrap();
        assert!(real.exists());
    }

    #[test]
    fn names() {
        for bad in ["", "  ", ".", "..", "a/b", "a\0b", "...", &"x".repeat(256)] {
            assert!(!valid_name(bad), "{bad:?}");
        }
        for good in ["a", ".config", "Laporan akhir.pdf", "común", "console.txt"] {
            assert!(valid_name(good), "{good:?}");
        }
        for windows in ["CON", "nul.txt", "COM1", "a:b", "a?", "end."] {
            assert_eq!(valid_name(windows), !cfg!(windows), "{windows:?}");
        }
    }

    #[test]
    fn new_folder_and_rename_never_overwrite() {
        let t = TempDir::new();
        let a = t.file("a.txt", "a");
        t.file("b.txt", "b");
        assert_eq!(rename(&a, "b.txt").unwrap_err().code, "exists");
        assert_eq!(new_folder(t.path(), "b.txt").unwrap_err().code, "exists");
        assert_eq!(rename(&a, "../x").unwrap_err().code, "invalid_name");
        let upper = rename(&a, "A.txt").unwrap();
        assert_eq!(fs::read_to_string(upper).unwrap(), "a");
        assert!(new_folder(t.path(), " new ").unwrap().ends_with("new"));
    }

    #[test]
    fn free_names() {
        let t = TempDir::new();
        t.file("a.tar.gz", "");
        t.file("a (2).tar.gz", "");
        t.file(".env", "");
        assert!(free_path(t.path(), "a.tar.gz").ends_with("a (3).tar.gz"));
        assert!(free_path(t.path(), ".env").ends_with(".env (2)"));
        assert!(free_path(t.path(), "new").ends_with("new"));
    }
}
