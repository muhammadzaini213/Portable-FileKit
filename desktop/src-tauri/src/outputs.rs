//! What every tool does with its files: errors, and results that never overwrite anything.

use crate::{fs::free_path, jobs::Cancelled, picture::ImageError, trash::Trash};
use std::{
    fs::{self, File, OpenOptions},
    io::{self, Write},
    panic::{catch_unwind, AssertUnwindSafe},
    path::{Path, PathBuf},
    sync::{Mutex, PoisonError},
};

/// Why a file has no result: the job was cancelled, or a problem as (code, detail).
#[derive(Debug)]
pub enum Stop {
    Cancelled,
    Problem(&'static str, String),
}

impl Stop {
    pub fn code(code: &'static str) -> Self {
        Self::Problem(code, String::new())
    }
}

impl From<Cancelled> for Stop {
    fn from(_: Cancelled) -> Self {
        Self::Cancelled
    }
}

impl From<ImageError> for Stop {
    fn from(e: ImageError) -> Self {
        match e {
            ImageError::Unreadable(detail) => Self::Problem("unreadable", detail),
            ImageError::TooLarge => Self::code("too_large"),
            ImageError::Failed(detail) => Self::Problem("failed", detail),
        }
    }
}

impl From<io::Error> for Stop {
    fn from(e: io::Error) -> Self {
        let code = match e.kind() {
            io::ErrorKind::PermissionDenied => "denied",
            io::ErrorKind::StorageFull | io::ErrorKind::QuotaExceeded => "disk_full",
            io::ErrorKind::NotFound => "missing",
            _ => "io",
        };
        Self::Problem(code, e.to_string())
    }
}

pub fn file_name(path: &Path) -> String {
    path.file_name().unwrap_or_default().to_string_lossy().into_owned()
}

/// The name without its extension.
pub fn stem(path: &Path) -> String {
    path.file_stem().unwrap_or_default().to_string_lossy().into_owned()
}

/// A damaged file can make a library panic; that must not end the whole job.
pub fn guarded<T>(code: &'static str, work: impl FnOnce() -> Result<T, Stop>) -> Result<T, Stop> {
    catch_unwind(AssertUnwindSafe(work)).unwrap_or_else(|_| Err(Stop::Problem(code, "internal error".into())))
}

/// Creates a new file called `name`, or "name (1)" …, next to `source`. If `write` fails, nothing
/// is left behind.
pub fn create(
    source: &Path,
    name: &str,
    write: impl FnOnce(&mut File) -> Result<(), Stop>,
) -> Result<PathBuf, Stop> {
    let target = free_path(source.parent().unwrap_or(Path::new(".")), name);
    let mut file = File::create_new(&target)?;
    let written = guarded("failed", || write(&mut file)).and_then(|()| Ok(file.sync_all()?));
    drop(file);
    if let Err(stop) = written {
        let _ = fs::remove_file(&target);
        return Err(stop);
    }
    Ok(target)
}

/// Like `create`, for a program that writes the file itself. The empty file keeps the name.
pub fn create_at(
    source: &Path,
    name: &str,
    write: impl FnOnce(&Path) -> Result<(), Stop>,
) -> Result<PathBuf, Stop> {
    let target = free_path(source.parent().unwrap_or(Path::new(".")), name);
    drop(File::create_new(&target)?);
    let written = guarded("failed", || write(&target))
        .and_then(|()| Ok(OpenOptions::new().write(true).open(&target)?.sync_all()?));
    if let Err(stop) = written {
        let _ = fs::remove_file(&target);
        return Err(stop);
    }
    Ok(target)
}

pub fn save(source: &Path, name: &str, bytes: &[u8]) -> Result<PathBuf, Stop> {
    create(source, name, |file| Ok(file.write_all(bytes)?))
}

/// Moves `source` to the trash and gives `result` its name; the result keeps its own extension.
/// An original that cannot go to the trash stays, next to the result. Returns where the result is.
pub fn replace(source: &Path, result: PathBuf, trash: &Mutex<Trash>) -> PathBuf {
    let trash = trash.lock().unwrap_or_else(PoisonError::into_inner);
    if !trash.move_in(&[source.to_path_buf()]).is_empty() {
        return result;
    }
    let extension = |path: &Path| path.extension().unwrap_or_default().to_ascii_lowercase();
    let target = if extension(source) == extension(&result) {
        source.to_path_buf()
    } else {
        let name = format!("{}.{}", stem(source), extension(&result).to_string_lossy());
        free_path(source.parent().unwrap_or(Path::new(".")), &name)
    };
    if fs::rename(&result, &target).is_ok() {
        target
    } else {
        result
    }
}
