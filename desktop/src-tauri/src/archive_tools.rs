//! The archive tools as jobs: make an archive, extract archives, and convert them to another kind.
//! Everything is written to new files and folders next to the originals.

use crate::{
    archive::{Format, Level, Limits, Packing, Unpacking, LIMITS},
    formats::Registry,
    fs::{delete_tree, free_path},
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    outputs::{self, Stop},
};
use std::{
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
};

pub enum Tool {
    /// One archive with all sources.
    Create {
        format: Format,
        level: Level,
        password: String,
    },
    Extract {
        password: String,
    },
    Convert {
        to: Format,
    },
}

pub struct ArchiveTask {
    pub sources: Vec<PathBuf>,
    pub tool: Tool,
    limits: Limits,
}

/// A result, and how many links and special files are missing from it.
type Made = (PathBuf, usize);

impl Task for ArchiveTask {
    fn kind(&self) -> &'static str {
        match self.tool {
            Tool::Create { .. } => "archive_create",
            Tool::Extract { .. } => "archive_extract",
            Tool::Convert { .. } => "convert",
        }
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    /// The history shows these, so never the password.
    fn options(&self) -> BTreeMap<String, String> {
        BTreeMap::new()
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let count = if matches!(self.tool, Tool::Create { .. }) { 1 } else { self.sources.len() };
        for (index, source) in self.sources.iter().take(count).enumerate() {
            let name = outputs::file_name(source);
            let progress = |part: f64| -> Result<(), Stop> {
                ctx.check_cancelled()?;
                ctx.report(Progress {
                    file_index: index,
                    file_count: count,
                    file_name: name.clone(),
                    overall: (index as f64 + part) / count as f64,
                });
                Ok(())
            };
            // Packing knows which of its many files is the problem.
            let mut culprit = None;
            let made = match &self.tool {
                Tool::Create { format, level, password } => {
                    self.create(source, *format, *level, password, &progress, &mut culprit)
                }
                Tool::Extract { password } => self.extract(source, password, &progress),
                Tool::Convert { to } => self.convert(source, *to, ctx.workspace, &progress),
            };
            match made {
                Ok((output, left_out)) => {
                    result.outputs.push(output);
                    if left_out > 0 {
                        result.errors.push(JobError::new(name, "archive_left_out", left_out.to_string()));
                    }
                }
                Err(Stop::Problem(code, detail)) => {
                    result.errors.push(JobError::new(culprit.unwrap_or(name), code, detail));
                }
                Err(Stop::Cancelled) => {
                    result.outputs.iter().for_each(|o| drop(delete_tree(o)));
                    return Err(Cancelled);
                }
            }
        }
        Ok(result)
    }
}

impl ArchiveTask {
    pub fn new(sources: Vec<PathBuf>, tool: Tool) -> Self {
        Self { sources, tool, limits: LIMITS }
    }

    fn create(
        &self,
        first: &Path,
        format: Format,
        level: Level,
        password: &str,
        progress: &dyn Fn(f64) -> Result<(), Stop>,
        culprit: &mut Option<String>,
    ) -> Result<Made, Stop> {
        // "photo.jpg" gives "photo.zip", but a folder "v1.2" keeps its whole name.
        let base = if first.is_dir() { outputs::file_name(first) } else { outputs::stem(first) };
        let more = if self.sources.len() > 1 { " (archive)" } else { "" };
        let name = format!("{base}{more}.{}", format.id());
        let packing = Packing::new(progress);
        let made = packing.collect(&self.sources).and_then(|files| {
            let output =
                outputs::create(first, &name, |file| packing.pack(file, format, &files, level, password))?;
            Ok((output, files.left_out))
        });
        *culprit = packing.culprit.take();
        made
    }

    /// A folder with the content; GZ and BZ2 give one file.
    fn extract(
        &self,
        source: &Path,
        password: &str,
        progress: &dyn Fn(f64) -> Result<(), Stop>,
    ) -> Result<Made, Stop> {
        let (format, base) = identify(source)?;
        let unpacking = Unpacking::open(source, self.limits, progress)?;
        if format.holds_one_file() {
            let output = outputs::create(source, &base, |file| unpacking.expand(format, file))?;
            return Ok((output, 0));
        }
        let folder = free_path(source.parent().unwrap_or(Path::new(".")), &base);
        fs::create_dir(&folder)?;
        let unpacked = outputs::guarded("archive_unreadable", || unpacking.unpack(format, &folder, password));
        if let Err(stop) = unpacked {
            let _ = delete_tree(&folder);
            return Err(stop);
        }
        Ok((folder, unpacking.left_out.get()))
    }

    fn convert(
        &self,
        source: &Path,
        to: Format,
        workspace: &Path,
        progress: &dyn Fn(f64) -> Result<(), Stop>,
    ) -> Result<Made, Stop> {
        let content = workspace.join("content");
        fs::create_dir_all(&content)?;
        let made = outputs::guarded("archive_unreadable", || self.repack(source, to, &content, progress));
        let _ = delete_tree(&content);
        made
    }

    /// Unpacks into the empty folder `content` and packs that again.
    fn repack(
        &self,
        source: &Path,
        to: Format,
        content: &Path,
        progress: &dyn Fn(f64) -> Result<(), Stop>,
    ) -> Result<Made, Stop> {
        let (format, base) = identify(source)?;
        let first_half = |part: f64| progress(part / 2.0);
        let second_half = |part: f64| progress(0.5 + part / 2.0);
        let unpacking = Unpacking::open(source, self.limits, &first_half)?;
        if format.holds_one_file() {
            unpacking.expand(format, &mut fs::File::create_new(content.join(&base))?)?;
        } else {
            unpacking.unpack(format, content, "")?;
        }
        let children = fs::read_dir(content)?.collect::<Result<Vec<_>, _>>()?;
        let mut children: Vec<_> = children.iter().map(fs::DirEntry::path).collect();
        children.sort();
        let packing = Packing::new(&second_half);
        let files = packing.collect(&children)?;
        let name = format!("{base} (converted).{}", to.id());
        let output =
            outputs::create(source, &name, |file| packing.pack(file, to, &files, Level::Normal, ""))?;
        Ok((output, unpacking.left_out.get()))
    }
}

/// The kind of an archive, and its name without the extension.
fn identify(source: &Path) -> Result<(Format, String), Stop> {
    let name = outputs::file_name(source);
    let info = Registry::get().format_of(&name).filter(|f| f.kind == "archive");
    let (Some(info), Some(format)) = (info, info.and_then(|f| Format::of(&f.id))) else {
        return Err(Stop::code("not_archive"));
    };
    let lower = name.to_lowercase();
    let longest = info.extensions.iter().filter(|e| lower.ends_with(&format!(".{e}"))).map(String::len).max();
    let end = name.len().saturating_sub(longest.unwrap_or(0) + 1);
    let base = name.get(..end).filter(|b| !b.is_empty()).unwrap_or("extracted");
    Ok((format, base.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;
    use std::{
        io::{Cursor, Write},
        sync::atomic::AtomicBool,
        time::{Duration, UNIX_EPOCH},
    };

    const PASSWORD: &str = "kata sandi ü";

    fn run_task(t: &TempDir, mut task: ArchiveTask) -> JobResult {
        let (cancelled, workspace) = (AtomicBool::new(false), t.dir("workspace"));
        task.run(&JobContext::for_test(&workspace, &cancelled, &|_| {})).unwrap()
    }

    fn run(t: &TempDir, sources: &[&PathBuf], tool: Tool) -> JobResult {
        run_task(t, ArchiveTask::new(sources.iter().map(|p| p.to_path_buf()).collect(), tool))
    }

    /// Runs a tool that must work without a problem, and returns its only result.
    fn one(t: &TempDir, sources: &[&PathBuf], tool: Tool) -> PathBuf {
        let result = run(t, sources, tool);
        assert_eq!(result.errors, []);
        assert_eq!(result.outputs.len(), 1);
        result.outputs[0].clone()
    }

    fn create(format: Format, password: &str) -> Tool {
        Tool::Create { format, level: Level::Normal, password: password.into() }
    }

    fn extract(password: &str) -> Tool {
        Tool::Extract { password: password.into() }
    }

    fn codes(result: &JobResult) -> Vec<&str> {
        result.errors.iter().map(|e| e.code.as_str()).collect()
    }

    fn names(folder: &Path) -> Vec<String> {
        let mut names: Vec<_> =
            fs::read_dir(folder).unwrap().map(|e| outputs::file_name(&e.unwrap().path())).collect();
        names.sort();
        names
    }

    /// A folder with a subfolder, an empty folder, an empty file and a larger file.
    fn sample(t: &TempDir) -> (PathBuf, String) {
        let long = (0..60_000).map(|i| format!("line {i}\n")).collect::<String>();
        t.file("Trip 1.2/notes.txt", "Hello");
        t.file("Trip 1.2/inner/ünï 日本.txt", &long);
        t.file("Trip 1.2/inner/empty.txt", "");
        t.dir("Trip 1.2/nothing");
        (t.path().join("Trip 1.2"), long)
    }

    fn check_sample(folder: &Path, long: &str) {
        assert_eq!(names(folder), ["inner", "notes.txt", "nothing"]);
        assert_eq!(names(&folder.join("inner")).len(), 2);
        assert!(folder.join("nothing").is_dir());
        assert_eq!(fs::read_to_string(folder.join("notes.txt")).unwrap(), "Hello");
        assert_eq!(fs::read_to_string(folder.join("inner/empty.txt")).unwrap(), "");
        assert!(fs::read_to_string(folder.join("inner/ünï 日本.txt")).unwrap() == long);
    }

    fn round_trip(format: Format, password: &str) {
        let t = TempDir::new();
        let (folder, long) = sample(&t);
        let time = UNIX_EPOCH + Duration::from_secs(1_700_000_000);
        let notes = fs::File::options().write(true).open(folder.join("notes.txt")).unwrap();
        notes.set_modified(time).unwrap();
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            notes.set_permissions(fs::Permissions::from_mode(0o755)).unwrap();
        }
        drop(notes);

        let archive = one(&t, &[&folder], create(format, password));
        assert_eq!(outputs::file_name(&archive), format!("Trip 1.2.{}", format.id()));
        assert!(fs::metadata(&archive).unwrap().len() < long.len() as u64);
        let result = one(&t, &[&archive], extract(password));
        assert_eq!(outputs::file_name(&result), "Trip 1 (2).2", "next to the original folder");
        let result = result.join("Trip 1.2");
        check_sample(&result, &long);
        let meta = fs::metadata(result.join("notes.txt")).unwrap();
        assert_eq!(meta.modified().unwrap(), time);
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            assert_ne!(meta.permissions().mode() & 0o100, 0, "still a program");
            let other = fs::metadata(result.join("inner/empty.txt")).unwrap();
            assert_eq!(other.permissions().mode() & 0o111, 0);
        }
    }

    #[test]
    fn zip_round_trip() {
        round_trip(Format::Zip, "");
    }

    #[test]
    fn seven_z_round_trip() {
        round_trip(Format::SevenZ, "");
    }

    #[test]
    fn tar_gz_round_trip() {
        round_trip(Format::TarGz, "");
    }

    #[test]
    fn tar_xz_round_trip() {
        round_trip(Format::TarXz, "");
    }

    #[test]
    fn every_level_works() {
        let t = TempDir::new();
        let (folder, long) = sample(&t);
        for format in [Format::Zip, Format::SevenZ, Format::TarGz, Format::TarXz] {
            for level in [Level::Fastest, Level::Smallest] {
                let archive = one(&t, &[&folder], Tool::Create { format, level, password: String::new() });
                check_sample(&one(&t, &[&archive], extract("")).join("Trip 1.2"), &long);
            }
        }
    }

    fn password_needed(format: Format) {
        round_trip(format, PASSWORD);
        let t = TempDir::new();
        let secret = t.file("secret.txt", &"top secret ".repeat(50));
        let archive = one(&t, &[&secret], create(format, PASSWORD));
        assert!(!fs::read(&archive).unwrap().windows(10).any(|w| w == b"top secret"));
        for wrong in ["", "nope"] {
            let result = run(&t, &[&archive], extract(wrong));
            assert_eq!(codes(&result), ["archive_password"], "{wrong:?}");
            assert_eq!(result.outputs, [] as [PathBuf; 0]);
            assert!(!t.path().join("secret").exists(), "nothing is left behind");
        }
        assert_eq!(codes(&run(&t, &[&archive], Tool::Convert { to: Format::Tar })), ["archive_password"]);
    }

    #[test]
    fn zip_password() {
        password_needed(Format::Zip);
    }

    #[test]
    fn seven_z_password() {
        password_needed(Format::SevenZ);
    }

    #[test]
    fn a_password_for_an_open_archive_is_ignored() {
        let t = TempDir::new();
        let file = t.file("a.txt", "x");
        for format in [Format::Zip, Format::SevenZ, Format::TarGz] {
            let archive = one(&t, &[&file], create(format, ""));
            one(&t, &[&archive], extract("not needed"));
        }
    }

    #[test]
    fn several_files_make_one_archive() {
        let t = TempDir::new();
        let (a, b) = (t.file("a.txt", "A"), t.file("b.txt", "B"));
        let archive = one(&t, &[&a, &b], create(Format::Zip, ""));
        assert_eq!(outputs::file_name(&archive), "a (archive).zip");
        assert_eq!(names(&one(&t, &[&archive], extract(""))), ["a.txt", "b.txt"]);
    }

    #[test]
    fn converts_between_formats() {
        let t = TempDir::new();
        let (folder, long) = sample(&t);
        let mut archive = one(&t, &[&folder], create(Format::Zip, ""));
        for to in [Format::SevenZ, Format::Tar, Format::TarXz, Format::TarGz, Format::Zip] {
            archive = one(&t, &[&archive], Tool::Convert { to });
            assert!(outputs::file_name(&archive).ends_with(&format!(" (converted).{}", to.id())));
        }
        check_sample(&one(&t, &[&archive], extract("")).join("Trip 1.2"), &long);
        assert!(names(&t.path().join("workspace")).is_empty());
    }

    fn gz(data: &[u8]) -> Vec<u8> {
        let mut out = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
        out.write_all(data).unwrap();
        out.finish().unwrap()
    }

    fn bz2(data: &[u8]) -> Vec<u8> {
        let mut out = bzip2::write::BzEncoder::new(Vec::new(), bzip2::Compression::fast());
        out.write_all(data).unwrap();
        out.finish().unwrap()
    }

    fn put(t: &TempDir, name: &str, bytes: &[u8]) -> PathBuf {
        let path = t.path().join(name);
        fs::write(&path, bytes).unwrap();
        path
    }

    /// pbzip2 and bgzip write many small streams into one file.
    #[test]
    fn every_part_of_a_gz_or_bz2_is_read() {
        let t = TempDir::new();
        let a = put(&t, "a.txt.gz", &[gz(b"one "), gz(b"two")].concat());
        let b = put(&t, "b.txt.bz2", &[bz2(b"one "), bz2(b"two")].concat());
        for (archive, name) in [(&a, "a.txt"), (&b, "b.txt")] {
            let file = one(&t, &[archive], extract(""));
            assert_eq!(outputs::file_name(&file), name);
            assert_eq!(fs::read(file).unwrap(), b"one two");
        }
        let zip = one(&t, &[&a], Tool::Convert { to: Format::Zip });
        assert_eq!(outputs::file_name(&zip), "a.txt (converted).zip");
        assert_eq!(names(&one(&t, &[&zip], extract(""))), ["a.txt"]);
    }

    /// A TAR whose names are written as they are; the library would refuse the bad ones.
    fn tar_with(entries: &[(&str, tar::EntryType, &str)]) -> Vec<u8> {
        let mut out = tar::Builder::new(Vec::new());
        for (name, kind, data) in entries {
            let mut header = tar::Header::new_gnu();
            header.as_gnu_mut().unwrap().name[..name.len()].copy_from_slice(name.as_bytes());
            header.set_entry_type(*kind);
            header.set_mode(0o644);
            header.set_size(data.len() as u64);
            if kind.is_symlink() || kind.is_hard_link() {
                header.set_link_name_literal("/etc/passwd").unwrap();
            }
            header.set_cksum();
            out.append(&header, data.as_bytes()).unwrap();
        }
        out.into_inner().unwrap()
    }

    fn zip_with(names: &[&str]) -> Vec<u8> {
        let mut out = zip::ZipWriter::new(Cursor::new(Vec::new()));
        for name in names {
            out.start_file(*name, zip::write::SimpleFileOptions::default()).unwrap();
            out.write_all(b"evil").unwrap();
        }
        out.finish().unwrap().into_inner()
    }

    #[test]
    fn nothing_is_written_outside_the_folder() {
        use tar::EntryType;
        let t = TempDir::new();
        t.dir("in");
        for (index, bad) in ["../evil.txt", "a/../../evil.txt", "/tmp/evil.txt"].into_iter().enumerate() {
            let tar = tar_with(&[("ok.txt", EntryType::Regular, "ok"), (bad, EntryType::Regular, "evil")]);
            for archive in [
                put(&t, &format!("in/{index}.tar"), &tar),
                put(&t, &format!("in/{index}.zip"), &zip_with(&["ok.txt", bad])),
            ] {
                assert_eq!(codes(&run(&t, &[&archive], extract(""))), ["archive_unsafe"], "{bad}");
                assert!(!t.path().join(format!("in/{index}")).exists());
            }
        }
        assert!(!t.path().join("evil.txt").exists());
        assert!(!t.path().join("in/evil.txt").exists());
    }

    #[test]
    fn links_are_left_out_and_counted() {
        use tar::EntryType;
        let t = TempDir::new();
        let tar = tar_with(&[
            ("./", EntryType::Directory, ""), // what `tar -C folder .` starts with
            ("./ok.txt", EntryType::Regular, "ok"),
            ("soft", EntryType::Symlink, ""),
            ("hard", EntryType::Link, ""),
        ]);
        let result = run(&t, &[&put(&t, "links.tar", &tar)], extract(""));
        assert_eq!(names(&result.outputs[0]), ["ok.txt"]);
        assert_eq!(codes(&result), ["archive_left_out"]);
        assert_eq!(result.errors[0].detail, "2");
    }

    #[cfg(unix)]
    #[test]
    fn links_are_not_packed() {
        let t = TempDir::new();
        t.file("outside.txt", "outside");
        t.file("dir/a.txt", "A");
        std::os::unix::fs::symlink(t.path(), t.path().join("dir/loop")).unwrap();
        for format in [Format::Zip, Format::SevenZ, Format::TarGz] {
            let result = run(&t, &[&t.path().join("dir")], create(format, ""));
            assert_eq!(codes(&result), ["archive_left_out"]);
            let folder = one(&t, &[&result.outputs[0]], extract(""));
            assert_eq!(names(&folder.join("dir")), ["a.txt"]);
        }
    }

    #[test]
    fn a_name_used_twice_gives_two_files() {
        use tar::EntryType;
        let t = TempDir::new();
        let tar = tar_with(&[("a.txt", EntryType::Regular, "1"), ("a.txt", EntryType::Regular, "2")]);
        let folder = one(&t, &[&put(&t, "twice.tar", &tar)], extract(""));
        assert_eq!(names(&folder), ["a (2).txt", "a.txt"]);
    }

    #[test]
    fn stops_at_a_bomb() {
        let t = TempDir::new();
        let zeros = t.path().join("zeros.bin");
        fs::write(&zeros, vec![0u8; 8 << 20]).unwrap();
        let mut archives: Vec<PathBuf> = [Format::Zip, Format::SevenZ, Format::TarGz, Format::TarXz]
            .map(|format| one(&t, &[&zeros], create(format, "")))
            .into();
        archives.push(put(&t, "zeros.gz", &gz(&vec![0; 8 << 20])));
        archives.push(put(&t, "zeros.bz2", &bz2(&vec![0; 8 << 20])));
        fs::remove_file(&zeros).unwrap();
        for archive in &archives {
            let bomb = |limits| {
                let task = ArchiveTask { sources: vec![archive.clone()], tool: extract(""), limits };
                let result = run_task(&t, task);
                assert_eq!(codes(&result), ["archive_bomb"], "{archive:?}");
                assert!(!zeros.exists() && !t.path().join("zeros").exists(), "nothing is left behind");
            };
            bomb(Limits { free: 1 << 20, ..LIMITS });
            bomb(Limits { total: 1 << 20, ..LIMITS });
        }
        // Far below 1 GB nothing is suspicious.
        one(&t, &[&archives[0]], extract(""));
    }

    #[test]
    fn stops_at_too_many_files() {
        let t = TempDir::new();
        let zip = put(&t, "many.zip", &zip_with(&["1", "2", "3"]));
        let limits = Limits { entries: 2, ..LIMITS };
        let result = run_task(&t, ArchiveTask { sources: vec![zip], tool: extract(""), limits });
        assert_eq!(codes(&result), ["archive_bomb"]);
    }

    /// One bad file does not stop the others.
    #[test]
    fn damaged_archives_are_named() {
        let t = TempDir::new();
        let text = t.file("a.txt", &"some text ".repeat(500));
        let good = one(&t, &[&text], create(Format::TarGz, ""));
        let mut bad = vec![put(&t, "empty.zip", b""), t.file("note.txt", "not an archive")];
        for format in [Format::Zip, Format::SevenZ, Format::Tar, Format::TarGz, Format::TarXz] {
            bad.push(put(&t, &format!("noise.{}", format.id()), &[7; 3000]));
            if format != Format::Tar {
                let bytes = fs::read(one(&t, &[&text], create(format, ""))).unwrap();
                bad.push(put(&t, &format!("cut.{}", format.id()), &bytes[..bytes.len() / 2]));
            }
        }
        let before = names(t.path()).len();
        let mut sources: Vec<_> = bad.iter().collect();
        sources.push(&good);
        let result = run(&t, &sources, extract(""));
        assert_eq!(result.outputs.len(), 1);
        assert_eq!(names(t.path()).len(), before + 1, "nothing else is left behind");
        let mut expected = vec!["archive_unreadable"; bad.len()];
        expected[1] = "not_archive";
        assert_eq!(codes(&result), expected);
        assert_eq!(result.errors[0].file, "empty.zip");
    }

    #[test]
    fn a_missing_file_is_named_and_nothing_is_made() {
        let t = TempDir::new();
        let (a, gone) = (t.file("a.txt", "A"), t.path().join("gone.txt"));
        let result = run(&t, &[&a, &gone], create(Format::Zip, ""));
        assert_eq!(result.outputs, [] as [PathBuf; 0]);
        assert_eq!((result.errors[0].file.as_str(), result.errors[0].code.as_str()), ("gone.txt", "missing"));
        assert_eq!(names(t.path()), ["a.txt", "workspace"]);
    }

    #[test]
    fn cancel_removes_everything() {
        let t = TempDir::new();
        let (folder, _) = sample(&t);
        let archive = one(&t, &[&folder], create(Format::Zip, ""));
        let (before, workspace) = (names(t.path()), t.dir("workspace"));
        let tools = [
            (&folder, create(Format::Zip, "")),
            (&folder, create(Format::SevenZ, "")),
            (&folder, create(Format::TarGz, "")),
            (&folder, create(Format::TarXz, "")),
            (&archive, extract("")),
            (&archive, Tool::Convert { to: Format::TarXz }),
        ];
        for (source, tool) in tools {
            let cancelled = AtomicBool::new(false);
            let stop = |p: Progress| {
                if p.overall > 0.0 {
                    cancelled.store(true, std::sync::atomic::Ordering::Relaxed);
                }
            };
            let mut task = ArchiveTask::new(vec![source.clone()], tool);
            assert!(task.run(&JobContext::for_test(&workspace, &cancelled, &stop)).is_err());
            assert_eq!(names(t.path()), before);
            assert!(names(&workspace).is_empty());
        }
    }
}
