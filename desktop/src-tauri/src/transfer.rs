//! Copy or move files and folders into a folder. Never overwrites: a taken name becomes
//! "name (2)". A move on the same drive is a rename; otherwise it is a copy, and the source is
//! deleted once its copy is complete.
//!
//! Cancel: a copy removes everything it wrote; a move removes only the item it was in the
//! middle of. One failing item does not stop the others.

use crate::{
    fs::{delete_tree, free_path, taken},
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    trash::crosses_drives,
};
use std::{
    collections::BTreeMap,
    fs::{self, File},
    io::{self, Read, Write},
    path::{Path, PathBuf},
};

const BUFFER: usize = 256 * 1024;

pub struct Transfer {
    pub sources: Vec<PathBuf>,
    pub destination: PathBuf,
    pub move_items: bool,
}

enum Stop {
    Cancelled,
    Io(io::Error),
}

impl From<io::Error> for Stop {
    fn from(e: io::Error) -> Self {
        Self::Io(e)
    }
}

impl From<Cancelled> for Stop {
    fn from(_: Cancelled) -> Self {
        Self::Cancelled
    }
}

impl Task for Transfer {
    fn kind(&self) -> &'static str {
        if self.move_items {
            "move"
        } else {
            "copy"
        }
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    fn options(&self) -> BTreeMap<String, String> {
        BTreeMap::from([("destination".into(), self.destination.to_string_lossy().into_owned())])
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut sizes = Vec::new();
        for source in &self.sources {
            sizes.push(size_of(source, ctx)?);
        }
        let total = sizes.iter().sum::<u64>().max(1) as f64;
        let mut finished = 0u64;
        let mut result = JobResult::default();

        for (index, source) in self.sources.iter().enumerate() {
            let name = source.file_name().unwrap_or_default().to_string_lossy().into_owned();
            let report = |done: u64| {
                ctx.report(Progress {
                    file_index: index,
                    file_count: self.sources.len(),
                    file_name: name.clone(),
                    overall: (done as f64 / total).min(1.0),
                });
            };
            report(finished);
            match self.transfer(source, &name, ctx, &mut |bytes| report(finished + bytes)) {
                Ok((target, problem)) => {
                    result.outputs.push(target);
                    result.errors.extend(problem);
                }
                Err(Stop::Cancelled) => {
                    if !self.move_items {
                        for output in &result.outputs {
                            let _ = delete_tree(output);
                        }
                    }
                    return Err(Cancelled);
                }
                Err(Stop::Io(e)) => result.errors.push(problem(&name, e)),
            }
            finished += sizes[index];
        }
        Ok(result)
    }
}

/// An error that `check` found before anything was written.
#[derive(Debug)]
struct Refused(&'static str);

impl std::fmt::Display for Refused {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        f.write_str(self.0)
    }
}

impl std::error::Error for Refused {}

fn problem(name: &str, e: io::Error) -> JobError {
    if let Some(r) = e.get_ref().and_then(|r| r.downcast_ref::<Refused>()) {
        return JobError::new(name, r.0, "");
    }
    let code = match e.kind() {
        io::ErrorKind::PermissionDenied => "denied",
        io::ErrorKind::StorageFull | io::ErrorKind::QuotaExceeded => "disk_full",
        _ => "io",
    };
    JobError::new(name, code, e.to_string())
}

impl Transfer {
    fn check(&self, source: &Path) -> io::Result<()> {
        let refuse = |code| Err(io::Error::other(Refused(code)));
        let Ok(meta) = fs::symlink_metadata(source) else {
            return refuse("missing");
        };
        let destination = fs::canonicalize(&self.destination)?;
        if meta.is_dir() && destination.starts_with(fs::canonicalize(source)?) {
            return refuse("into_itself");
        }
        let parent = source.parent().and_then(|p| fs::canonicalize(p).ok());
        if self.move_items && parent == Some(destination) {
            return refuse("same_folder");
        }
        Ok(())
    }

    fn transfer(
        &self,
        source: &Path,
        name: &str,
        ctx: &JobContext,
        on_bytes: &mut dyn FnMut(u64),
    ) -> Result<(PathBuf, Option<JobError>), Stop> {
        ctx.check_cancelled()?;
        self.check(source)?;
        let target = free_path(&self.destination, name);
        if self.move_items {
            match fs::rename(source, &target) {
                Ok(()) => return Ok((target, None)),
                Err(e) if crosses_drives(&e, source, &target) => {}
                Err(e) => return Err(e.into()),
            }
        }
        let mut copied = 0;
        let mut count = |n: u64| {
            copied += n;
            on_bytes(copied);
        };
        if let Err(stop) = copy_tree(source, &target, self.move_items, ctx, &mut count) {
            if taken(&target) {
                let _ = delete_tree(&target);
            }
            return Err(stop);
        }
        let kept = self
            .move_items
            .then(|| delete_tree(source).err())
            .flatten()
            .map(|e| JobError::new(name, "source_kept", e.to_string()));
        Ok((target, kept))
    }
}

fn copy_tree(
    source: &Path,
    target: &Path,
    sync: bool,
    ctx: &JobContext,
    on_bytes: &mut dyn FnMut(u64),
) -> Result<(), Stop> {
    ctx.check_cancelled()?;
    let meta = fs::symlink_metadata(source)?;
    if meta.is_symlink() {
        // Copied as a link: following it could loop or copy far more than was selected.
        return Ok(copy_link(source, target)?);
    }
    if meta.is_dir() {
        fs::create_dir(target)?;
        for entry in fs::read_dir(source)? {
            let entry = entry?;
            copy_tree(&entry.path(), &target.join(entry.file_name()), sync, ctx, on_bytes)?;
        }
        // Last: a read-only folder could not be filled.
        return Ok(fs::set_permissions(target, meta.permissions())?);
    }
    if !meta.is_file() {
        return Err(io::Error::other("not a regular file").into()); // reading a pipe never ends
    }
    let mut input = File::open(source)?;
    let mut output = File::create_new(target)?;
    let mut buffer = vec![0; BUFFER];
    loop {
        ctx.check_cancelled()?;
        let n = input.read(&mut buffer)?;
        if n == 0 {
            break;
        }
        output.write_all(&buffer[..n])?;
        on_bytes(n as u64);
    }
    if let Ok(time) = meta.modified() {
        let _ = output.set_modified(time); // some network drives cannot do this
    }
    if sync {
        output.sync_all()?; // the source is deleted next
    }
    drop(output);
    let _ = fs::set_permissions(target, meta.permissions());
    Ok(())
}

#[cfg(unix)]
fn copy_link(source: &Path, target: &Path) -> io::Result<()> {
    std::os::unix::fs::symlink(fs::read_link(source)?, target)
}

#[cfg(windows)]
fn copy_link(source: &Path, target: &Path) -> io::Result<()> {
    let to = fs::read_link(source)?;
    if fs::metadata(source).is_ok_and(|m| m.is_dir()) {
        std::os::windows::fs::symlink_dir(to, target)
    } else {
        std::os::windows::fs::symlink_file(to, target)
    }
}

fn size_of(path: &Path, ctx: &JobContext) -> Result<u64, Cancelled> {
    ctx.check_cancelled()?;
    let Ok(meta) = fs::symlink_metadata(path) else {
        return Ok(0);
    };
    if !meta.is_dir() {
        return Ok(if meta.is_file() { meta.len() } else { 0 });
    }
    let mut sum = 0;
    for entry in fs::read_dir(path).into_iter().flatten().flatten() {
        sum += size_of(&entry.path(), ctx)?;
    }
    Ok(sum)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;
    use std::sync::atomic::{AtomicBool, Ordering};

    fn run(sources: &[&Path], to: &Path, move_items: bool) -> JobResult {
        let mut task = Transfer {
            sources: sources.iter().map(|p| p.to_path_buf()).collect(),
            destination: to.to_path_buf(),
            move_items,
        };
        let flag = AtomicBool::new(false);
        task.run(&JobContext::for_test(to, &flag, &|_| {})).unwrap()
    }

    #[test]
    fn copies_a_tree_without_overwriting() {
        let t = TempDir::new();
        t.file("src/sub/a.txt", "deep");
        t.file("src/b.txt", "b");
        let to = t.dir("to");
        let src = t.path().join("src");
        run(&[&src], &to, false);
        let second = run(&[&src], &to, false);
        assert!(second.outputs[0].ends_with("src (2)"));
        assert_eq!(fs::read_to_string(to.join("src/sub/a.txt")).unwrap(), "deep");
        assert_eq!(fs::read_to_string(to.join("src (2)/b.txt")).unwrap(), "b");
        assert!(src.join("b.txt").exists());
    }

    #[test]
    fn moves_and_reports_what_cannot_move() {
        let t = TempDir::new();
        let a = t.file("a.txt", "a");
        let dir = t.dir("dir");
        let inner = t.dir("dir/inner");
        let result = run(&[&a, &t.path().join("gone")], &dir, true);
        assert_eq!(result.outputs, [dir.join("a.txt")]);
        assert_eq!(result.errors[0].code, "missing");
        assert!(!a.exists());
        assert_eq!(run(&[&dir], &inner, true).errors[0].code, "into_itself");
        assert_eq!(run(&[&dir.join("a.txt")], &dir, true).errors[0].code, "same_folder");
    }

    #[test]
    fn cancel_removes_the_copy() {
        let t = TempDir::new();
        let a = t.file("a.bin", &"x".repeat(BUFFER * 4));
        let b = t.file("b.bin", &"x".repeat(BUFFER * 4));
        let to = t.dir("to");
        let flag = AtomicBool::new(false);
        let mut task = Transfer { sources: vec![a, b], destination: to.clone(), move_items: false };
        // Cancelled in the middle of the second file.
        let report = |p: Progress| flag.store(p.overall > 0.7, Ordering::Relaxed);
        assert!(task.run(&JobContext::for_test(&to, &flag, &report)).is_err());
        assert_eq!(fs::read_dir(&to).unwrap().count(), 0);
    }

    #[cfg(unix)]
    #[test]
    fn links_stay_links() {
        let t = TempDir::new();
        t.dir("src");
        std::os::unix::fs::symlink("..", t.path().join("src/loop")).unwrap();
        let to = t.dir("to");
        run(&[&t.path().join("src")], &to, false);
        assert_eq!(fs::read_link(to.join("src/loop")).unwrap(), Path::new(".."));
    }

    /// CI runs this with FILEKIT_OTHER_DRIVE on a separate file system.
    #[test]
    fn moves_to_another_drive() {
        let Some(drive) = std::env::var_os("FILEKIT_OTHER_DRIVE").map(PathBuf::from) else {
            return;
        };
        let t = TempDir::new();
        t.file("src/sub/a.txt", "deep");
        let to = drive.join("moved");
        fs::create_dir_all(&to).unwrap();
        let src = t.path().join("src");
        let result = run(&[&src], &to, true);
        assert!(result.errors.is_empty(), "{:?}", result.errors);
        assert_eq!(fs::read_to_string(to.join("src/sub/a.txt")).unwrap(), "deep");
        assert!(!src.exists());
        fs::remove_dir_all(to).unwrap();
    }
}
