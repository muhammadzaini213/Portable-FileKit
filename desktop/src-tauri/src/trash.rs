//! The FileKit trash. Deleting renames an item into a trash folder on the same drive, so it is
//! instant and needs no extra space, and records where it came from. Items older than
//! `KEEP_DAYS` are removed for good the next time the trash is read.

use crate::{
    fs::{delete_tree, free_path, taken, OpError},
    store,
};
use serde::{Deserialize, Serialize};
use std::{
    fs, io,
    path::{Path, PathBuf},
};

pub const KEEP_DAYS: u64 = 30;
/// Trash folder on drives other than the one with the app data.
const DRIVE_TRASH: &str = ".FileKit-trash";

#[derive(Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TrashItem {
    pub id: String,
    pub name: String,
    pub original: PathBuf,
    pub stored: PathBuf,
    pub deleted_at: u64,
    pub is_dir: bool,
}

pub struct Trash {
    data: PathBuf,
}

impl Trash {
    pub fn new(data: PathBuf) -> Self {
        Self { data }
    }

    fn index(&self) -> PathBuf {
        self.data.join("trash.json")
    }

    fn read(&self) -> Vec<TrashItem> {
        store::read(&self.index())
    }

    /// Moves `paths` to the trash; returns the ones that could not be moved.
    pub fn move_in(&self, paths: &[PathBuf]) -> Vec<(PathBuf, OpError)> {
        let mut items = self.read();
        let mut failed = Vec::new();
        for path in paths {
            let now = store::now_ms();
            let id = (0..)
                .map(|n| format!("{now}-{n}"))
                .find(|id| items.iter().all(|i| i.id != *id))
                .expect("a free id");
            match self.stash(path, &id) {
                Ok((stored, is_dir)) => {
                    items.push(TrashItem {
                        id,
                        name: path.file_name().unwrap_or_default().to_string_lossy().into_owned(),
                        original: path.clone(),
                        stored: stored.clone(),
                        deleted_at: now,
                        is_dir,
                    });
                    // Recorded one by one: without its record an item could not be restored.
                    if let Err(e) = store::write(&self.index(), &items) {
                        items.pop();
                        let _ = fs::rename(&stored, path);
                        failed.push((path.clone(), e.into()));
                    }
                }
                Err(e) => failed.push((path.clone(), e.into())),
            }
        }
        failed
    }

    /// Renames `path` into the first trash folder on its own drive that accepts it.
    fn stash(&self, path: &Path, id: &str) -> io::Result<(PathBuf, bool)> {
        let is_dir = fs::symlink_metadata(path)?.is_dir();
        if is_dir && self.data.starts_with(path) {
            return Err(io::Error::other("this folder holds FileKit's own data"));
        }
        let own = self.data.join("trash");
        fs::create_dir_all(&own)?;
        let first = match fs::rename(path, own.join(id)) {
            Ok(()) => return Ok((own.join(id), is_dir)),
            Err(e) if crosses_drives(&e, path, &own) => e,
            Err(e) => return Err(e),
        };
        // Another drive: its top-most folder that we may write to, like the system trash does.
        let parents: Vec<&Path> = path.ancestors().skip(1).collect();
        for dir in parents.into_iter().rev().filter(|d| !d.as_os_str().is_empty()) {
            let trash = dir.join(DRIVE_TRASH);
            let existed = trash.is_dir();
            if !existed && fs::create_dir(&trash).is_err() {
                continue;
            }
            if fs::rename(path, trash.join(id)).is_ok() {
                return Ok((trash.join(id), is_dir));
            }
            if !existed {
                let _ = fs::remove_dir(&trash);
            }
        }
        Err(first)
    }

    /// Newest first. Items on a drive that is not connected are left out, not forgotten.
    pub fn list(&self) -> Vec<TrashItem> {
        let limit = store::now_ms().saturating_sub(KEEP_DAYS * 24 * 60 * 60 * 1000);
        let items = self.read();
        let count = items.len();
        let mut keep: Vec<TrashItem> = items
            .into_iter()
            .filter(|i| i.deleted_at >= limit || (taken(&i.stored) && remove(&i.stored).is_err()))
            .collect();
        if keep.len() != count {
            let _ = store::write(&self.index(), &keep);
        }
        keep.retain(|i| taken(&i.stored));
        keep.reverse();
        keep.sort_by_key(|i| std::cmp::Reverse(i.deleted_at));
        keep
    }

    /// Puts an item back; if its old name is taken it becomes "name (2)".
    pub fn restore(&self, id: &str) -> Result<PathBuf, OpError> {
        let item = self.get(id)?;
        let parent = item.original.parent().ok_or(OpError::new("missing"))?;
        fs::create_dir_all(parent)?;
        let target = free_path(parent, &item.name);
        fs::rename(&item.stored, &target)?;
        self.forget(id)?;
        Ok(target)
    }

    pub fn delete(&self, id: &str) -> Result<(), OpError> {
        remove(&self.get(id)?.stored)?;
        self.forget(id)
    }

    /// Deletes everything the list shows; goes on after an item that fails.
    pub fn empty(&self) -> Result<(), OpError> {
        let mut result = Ok(());
        for item in self.list() {
            let deleted = self.delete(&item.id);
            result = result.and(deleted);
        }
        result
    }

    fn get(&self, id: &str) -> Result<TrashItem, OpError> {
        self.read().into_iter().find(|i| i.id == id).ok_or(OpError::new("missing"))
    }

    fn forget(&self, id: &str) -> Result<(), OpError> {
        let mut items = self.read();
        items.retain(|i| i.id != id);
        Ok(store::write(&self.index(), &items)?)
    }
}

/// Deletes a stored item, and the drive's trash folder once it is empty.
fn remove(stored: &Path) -> io::Result<()> {
    delete_tree(stored)?;
    if let Some(dir) = stored.parent().filter(|d| d.ends_with(DRIVE_TRASH)) {
        let _ = fs::remove_dir(dir); // fails while other items are inside
    }
    Ok(())
}

/// True if a rename failed because the two paths are on different drives.
pub fn crosses_drives(e: &io::Error, from: &Path, to: &Path) -> bool {
    let drive = |p: &Path| match p.components().next() {
        Some(std::path::Component::Prefix(x)) => Some(x.as_os_str().to_ascii_uppercase()),
        _ => None,
    };
    e.kind() == io::ErrorKind::CrossesDevices || drive(from) != drive(to)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;

    #[test]
    fn delete_and_restore() {
        let t = TempDir::new();
        let trash = Trash::new(t.dir("data"));
        let a = t.file("docs/a.txt", "one");
        assert!(trash.move_in(std::slice::from_ref(&a)).is_empty());
        assert!(!a.exists());
        t.file("docs/a.txt", "two");

        let items = trash.list();
        assert_eq!((items.len(), items[0].name.as_str()), (1, "a.txt"));
        let back = trash.restore(&items[0].id).unwrap();
        assert!(back.ends_with("a (2).txt"));
        assert_eq!(fs::read_to_string(back).unwrap(), "one");
        assert_eq!(fs::read_to_string(a).unwrap(), "two");
        assert!(trash.list().is_empty());
    }

    #[test]
    fn restores_into_a_folder_that_is_gone() {
        let t = TempDir::new();
        let trash = Trash::new(t.dir("data"));
        let a = t.file("docs/a.txt", "one");
        trash.move_in(std::slice::from_ref(&a));
        fs::remove_dir(t.path().join("docs")).unwrap();
        trash.restore(&trash.list()[0].id).unwrap();
        assert!(a.exists());
    }

    #[test]
    fn empties() {
        let t = TempDir::new();
        let trash = Trash::new(t.dir("data"));
        t.file("folder/in/a.txt", "x");
        let b = t.file("b.txt", "x");
        trash.move_in(&[t.path().join("folder"), b]);
        assert_eq!(trash.list().len(), 2);
        trash.empty().unwrap();
        assert!(trash.list().is_empty());
        assert_eq!(fs::read_dir(t.path().join("data/trash")).unwrap().count(), 0);
    }

    #[test]
    fn old_items_go_for_good() {
        let t = TempDir::new();
        let trash = Trash::new(t.dir("data"));
        trash.move_in(&[t.file("a.txt", "x"), t.file("b.txt", "x")]);
        let mut items = trash.read();
        items[0].deleted_at -= (KEEP_DAYS + 1) * 24 * 60 * 60 * 1000;
        let old = items[0].stored.clone();
        store::write(&trash.index(), &items).unwrap();
        assert_eq!(trash.list().len(), 1);
        assert!(!old.exists());
    }

    #[test]
    fn refuses_its_own_data_and_missing_files() {
        let t = TempDir::new();
        let trash = Trash::new(t.dir("app/data"));
        let failed = trash.move_in(&[t.path().join("app"), t.path().join("gone")]);
        assert_eq!(failed.len(), 2);
        assert_eq!(failed[1].1.code, "missing");
        assert!(t.path().join("app/data").exists());
    }

    /// CI runs this with FILEKIT_OTHER_DRIVE on a separate file system.
    #[test]
    fn another_drive_keeps_its_own_trash() {
        let Some(drive) = std::env::var_os("FILEKIT_OTHER_DRIVE").map(PathBuf::from) else {
            return;
        };
        let t = TempDir::new();
        let trash = Trash::new(t.dir("data"));
        let a = drive.join("deep/a.txt");
        fs::create_dir_all(a.parent().unwrap()).unwrap();
        fs::write(&a, "x").unwrap();
        assert!(trash.move_in(std::slice::from_ref(&a)).is_empty());
        let item = trash.list().remove(0);
        assert_eq!(item.stored.parent().unwrap(), drive.join(DRIVE_TRASH));
        trash.restore(&item.id).unwrap();
        assert!(a.exists());
        trash.move_in(&[a]);
        trash.empty().unwrap();
        assert!(!drive.join(DRIVE_TRASH).exists());
    }
}
