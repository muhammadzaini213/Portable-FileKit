//! Archives (spec/CONVERSIONS.md#hubs, `tree`): packs files and folders, and unpacks them again.
//!
//! Unpacking treats the archive as hostile: names cannot leave the target folder, links are left
//! out, and it stops when the content grows far beyond the archive or needs too much memory.

use crate::{
    fs::{free_path, valid_name},
    outputs::{file_name, Stop},
};
use bzip2::read::MultiBzDecoder;
use chrono::{Datelike, Local, NaiveDate, Timelike};
use flate2::{read::MultiGzDecoder, write::GzEncoder, Compression};
use lzma_rust2::{XzOptions, XzReader, XzWriter, XzWriterMt};
use serde::Deserialize;
use sevenz_rust2::{
    encoder_options::{AesEncoderOptions, Lzma2Options},
    ArchiveEntry, ArchiveReader, ArchiveWriter, EncoderConfiguration, EntryDecision, Password, SourceReader,
};
use std::{
    cell::{Cell, RefCell},
    fs::{self, File},
    io::{self, BufReader, BufWriter, Read, Seek, Write},
    num::NonZeroU64,
    path::{Path, PathBuf},
    thread,
    time::{Duration, SystemTime, UNIX_EPOCH},
};
use zip::{
    result::ZipError, write::FileOptions, AesMode, CompressionMethod, ZipArchive, ZipReadOptions, ZipWriter,
};

const BUFFER: usize = 256 * 1024;

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
pub enum Format {
    #[serde(rename = "zip")]
    Zip,
    #[serde(rename = "7z")]
    SevenZ,
    #[serde(rename = "tar")]
    Tar,
    #[serde(rename = "tar.gz")]
    TarGz,
    #[serde(rename = "tar.xz")]
    TarXz,
    #[serde(rename = "gz")]
    Gz,
    #[serde(rename = "bz2")]
    Bz2,
}

impl Format {
    /// By the id in `formats.json`, which is also the extension of new files.
    pub fn of(id: &str) -> Option<Self> {
        use Format::*;
        [Zip, SevenZ, Tar, TarGz, TarXz, Gz, Bz2].into_iter().find(|f| f.id() == id)
    }

    pub fn id(self) -> &'static str {
        match self {
            Self::Zip => "zip",
            Self::SevenZ => "7z",
            Self::Tar => "tar",
            Self::TarGz => "tar.gz",
            Self::TarXz => "tar.xz",
            Self::Gz => "gz",
            Self::Bz2 => "bz2",
        }
    }

    /// GZ and BZ2 hold the data of one file, without a name.
    pub fn holds_one_file(self) -> bool {
        matches!(self, Self::Gz | Self::Bz2)
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Level {
    Fastest,
    Normal,
    Smallest,
}

/// Reports how much is done, 0..1, and stops the work once the job is cancelled.
type Report<'a> = &'a dyn Fn(f64) -> Result<(), Stop>;

// --- Packing ------------------------------------------------------------------------

/// ZIP and GZ, spec/COMPRESSION.md#archives.
fn deflate_level(level: Level) -> u32 {
    match level {
        Level::Fastest => 1,
        Level::Normal => 6,
        Level::Smallest => 9,
    }
}

/// 7Z and XZ, spec/COMPRESSION.md#archives.
fn lzma_preset(level: Level) -> u32 {
    match level {
        Level::Fastest => 1,
        Level::Normal => 5,
        Level::Smallest => 9,
    }
}

/// Packing needs about 11 times this. Preset 9 alone would take 64 MB, so 700 MB of memory.
const MAX_DICTIONARY: u32 = 32 << 20;

/// What each thread packs on its own.
const CHUNK: u64 = 32 << 20;

/// Parts packed side by side come out a little larger, so the smallest file takes one thread. Half
/// of the processor stays free for the rest of the computer.
fn threads(level: Level) -> u32 {
    let cores = thread::available_parallelism().map_or(1, usize::from);
    if level == Level::Smallest {
        1
    } else {
        (cores / 2).clamp(1, 4) as u32
    }
}

/// 2^19 rounds to turn a password into a key, as 7-Zip does. The library alone would do 2^8, which
/// makes guessing passwords 2000 times faster.
const KEY_ROUNDS_POWER: u8 = 19;

pub struct Item {
    pub path: PathBuf,
    /// Inside the archive, with `/` between folders.
    pub name: String,
    dir: bool,
    size: u64,
    mode: Option<u32>,
    modified: Option<SystemTime>,
}

/// What goes into an archive, folders before their content.
#[derive(Default)]
pub struct Files {
    pub items: Vec<Item>,
    /// Links and special files, which are not packed.
    pub left_out: usize,
}

pub struct Packing<'a> {
    report: Report<'a>,
    total: Cell<u64>,
    done: Cell<u64>,
    /// A `Read` cannot return a `Stop`, so the real reason waits here.
    stop: RefCell<Option<Stop>>,
    /// The file that could not be read.
    pub culprit: RefCell<Option<String>>,
}

impl<'a> Packing<'a> {
    pub fn new(report: Report<'a>) -> Self {
        Self {
            report,
            total: Cell::default(),
            done: Cell::default(),
            stop: RefCell::default(),
            culprit: RefCell::default(),
        }
    }

    fn blame(&self, path: &Path, e: io::Error) -> Stop {
        *self.culprit.borrow_mut() = Some(file_name(path));
        e.into()
    }

    /// Everything in `sources`. A source that is a link stands for what it points to.
    pub fn collect(&self, sources: &[PathBuf]) -> Result<Files, Stop> {
        let mut files = Files::default();
        for source in sources {
            let meta = fs::metadata(source).map_err(|e| self.blame(source, e))?;
            self.add(source, file_name(source), &meta, &mut files)?;
        }
        Ok(files)
    }

    fn add(&self, path: &Path, name: String, meta: &fs::Metadata, files: &mut Files) -> Result<(), Stop> {
        (self.report)(0.0)?;
        if !meta.is_dir() && !meta.is_file() {
            files.left_out += 1;
            return Ok(());
        }
        let size = if meta.is_file() { meta.len() } else { 0 };
        self.total.set(self.total.get() + size);
        files.items.push(Item {
            path: path.to_path_buf(),
            name: name.clone(),
            dir: meta.is_dir(),
            size,
            mode: mode_of(meta),
            modified: meta.modified().ok(),
        });
        if meta.is_dir() {
            let children = fs::read_dir(path).and_then(Iterator::collect::<io::Result<Vec<_>>>);
            let mut children = children.map_err(|e| self.blame(path, e))?;
            children.sort_by_cached_key(|c| c.file_name().to_string_lossy().to_lowercase());
            for child in children {
                let path = child.path();
                let meta = fs::symlink_metadata(&path).map_err(|e| self.blame(&path, e))?;
                self.add(&path, format!("{name}/{}", file_name(&path)), &meta, files)?;
            }
        }
        Ok(())
    }

    /// Writes the archive to `out`. Only ZIP and 7Z can have a password; an empty one means none.
    pub fn pack(
        &self,
        out: &mut File,
        format: Format,
        files: &Files,
        level: Level,
        password: &str,
    ) -> Result<(), Stop> {
        let items = &files.items;
        if items.is_empty() {
            return Err(Stop::code("archive_nothing"));
        }
        let done = match format {
            Format::Zip => self.zip(out, items, level, password),
            Format::SevenZ => self.seven_z(out, items, level, password),
            Format::Tar => self.tar(BufWriter::new(out), items).and_then(|mut out| Ok(out.flush()?)),
            Format::TarGz => self.tar_gz(out, items, level),
            Format::TarXz => self.tar_xz(out, items, level),
            Format::Gz | Format::Bz2 => Err(Stop::code("no_route")),
        };
        self.stop.take().map_or(done, Err)
    }

    fn source<'b>(&'b self, item: &'b Item) -> Source<'b> {
        Source { packing: self, path: &item.path, file: None, left: item.size }
    }

    fn zip(&self, out: &mut File, items: &[Item], level: Level, password: &str) -> Result<(), Stop> {
        let mut zip = ZipWriter::new(BufWriter::new(out));
        for item in items {
            let mut options: FileOptions<'_, '_, ()> = FileOptions::default()
                .compression_method(CompressionMethod::Deflated)
                .compression_level(Some(deflate_level(level).into()))
                // Data that does not compress grows a little.
                .large_file(item.size > 0xF000_0000);
            if let Some(time) = item.modified.and_then(to_dos_time) {
                options = options.last_modified_time(time);
            }
            if let Some(mode) = item.mode {
                options = options.unix_permissions(mode);
            }
            if item.dir {
                zip.add_directory(item.name.as_str(), options)?;
                continue;
            }
            if !password.is_empty() {
                options = options.with_aes_encryption(AesMode::Aes256, password);
            }
            zip.start_file(item.name.as_str(), options)?;
            copy(&mut self.source(item), &mut zip)?;
        }
        Ok(zip.finish()?.flush()?)
    }

    fn seven_z(&self, out: &mut File, items: &[Item], level: Level, password: &str) -> Result<(), Stop> {
        let mut lzma = Lzma2Options::from_level_mt(lzma_preset(level), threads(level), CHUNK);
        if level == Level::Smallest {
            lzma = Lzma2Options::from_level(lzma_preset(level));
            lzma.set_dictionary_size(MAX_DICTIONARY);
        }
        let mut methods: Vec<EncoderConfiguration> = Vec::new();
        if !password.is_empty() {
            let mut aes = AesEncoderOptions::new(Password::from(password));
            aes.num_cycles_power = KEY_ROUNDS_POWER;
            methods.push(aes.into());
        }
        methods.push(lzma.into());

        let mut archive = ArchiveWriter::new(BufWriter::new(out))?;
        archive.set_content_methods(methods);
        // All data in one block: small files that look alike pack much better together.
        let (mut entries, mut sources) = (Vec::new(), Vec::new());
        for item in items {
            let entry = ArchiveEntry::from_path(&item.path, item.name.clone());
            if item.dir || item.size == 0 {
                archive.push_archive_entry::<&[u8]>(entry, None)?;
            } else {
                entries.push(entry);
                sources.push(SourceReader::new(self.source(item)));
            }
        }
        if !entries.is_empty() {
            archive.push_archive_entries(entries, sources)?;
        }
        Ok(archive.finish()?.flush()?)
    }

    fn tar<W: Write>(&self, out: W, items: &[Item]) -> Result<W, Stop> {
        let mut tar = tar::Builder::new(out);
        for item in items {
            let mut header = tar::Header::new_gnu();
            header.set_size(item.size);
            header.set_mode(item.mode.unwrap_or(if item.dir { 0o755 } else { 0o644 }) & 0o777);
            let modified = item.modified.and_then(|t| t.duration_since(UNIX_EPOCH).ok());
            header.set_mtime(modified.map_or(0, |d| d.as_secs()));
            if item.dir {
                header.set_entry_type(tar::EntryType::Directory);
                tar.append_data(&mut header, format!("{}/", item.name), io::empty())?;
            } else {
                tar.append_data(&mut header, &item.name, self.source(item))?;
            }
        }
        Ok(tar.into_inner()?)
    }

    fn tar_gz(&self, out: &mut File, items: &[Item], level: Level) -> Result<(), Stop> {
        let gz = GzEncoder::new(BufWriter::new(out), Compression::new(deflate_level(level)));
        Ok(self.tar(BufWriter::with_capacity(BUFFER, gz), items)?.into_inner()?.finish()?.flush()?)
    }

    fn tar_xz(&self, out: &mut File, items: &[Item], level: Level) -> Result<(), Stop> {
        let mut options = XzOptions::with_preset(lzma_preset(level));
        options.lzma_options.dict_size = options.lzma_options.dict_size.min(MAX_DICTIONARY);
        let out = BufWriter::new(out);
        let mut out = if threads(level) == 1 {
            let xz = XzWriter::new(out, options)?;
            self.tar(BufWriter::with_capacity(BUFFER, xz), items)?.into_inner()?.finish()?
        } else {
            options.set_block_size(NonZeroU64::new(CHUNK));
            let xz = XzWriterMt::new(out, options, threads(level))?;
            self.tar(BufWriter::with_capacity(BUFFER, xz), items)?.into_inner()?.finish()?
        };
        Ok(out.flush()?)
    }
}

/// The data of one file: as many bytes as the archive was told, opened only when it is needed.
struct Source<'a> {
    packing: &'a Packing<'a>,
    path: &'a Path,
    file: Option<File>,
    left: u64,
}

impl Source<'_> {
    fn fill(&mut self, buffer: &mut [u8]) -> Result<usize, Stop> {
        let (packing, path) = (self.packing, self.path);
        let blame = |e| packing.blame(path, e);
        if self.file.is_none() {
            self.file = Some(File::open(path).map_err(blame)?);
        }
        let file = self.file.as_mut().expect("opened above");
        let n = file.read(buffer).map_err(blame)?;
        if n == 0 {
            return Err(blame(io::Error::other("the file changed while it was read")));
        }
        self.left -= n as u64;
        if self.left == 0 {
            self.file = None;
        }
        packing.done.set(packing.done.get() + n as u64);
        (packing.report)(packing.done.get() as f64 / packing.total.get().max(1) as f64)?;
        Ok(n)
    }
}

impl Read for Source<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let most = usize::try_from(self.left).map_or(buffer.len(), |left| left.min(buffer.len()));
        if most == 0 {
            return Ok(0);
        }
        self.fill(&mut buffer[..most]).map_err(|stop| {
            *self.packing.stop.borrow_mut() = Some(stop);
            io::Error::other("stopped")
        })
    }
}

fn copy(from: &mut dyn Read, to: &mut dyn Write) -> io::Result<()> {
    let mut buffer = vec![0; BUFFER];
    loop {
        match from.read(&mut buffer)? {
            0 => return Ok(()),
            n => to.write_all(&buffer[..n])?,
        }
    }
}

#[cfg(unix)]
fn mode_of(meta: &fs::Metadata) -> Option<u32> {
    use std::os::unix::fs::PermissionsExt;
    Some(meta.permissions().mode() & 0o777)
}

#[cfg(not(unix))]
fn mode_of(_: &fs::Metadata) -> Option<u32> {
    None
}

/// ZIP files keep local time.
fn to_dos_time(time: SystemTime) -> Option<zip::DateTime> {
    let t = chrono::DateTime::<Local>::from(time);
    let year = t.year().try_into().ok()?;
    zip::DateTime::from_date_and_time(
        year,
        t.month() as u8,
        t.day() as u8,
        t.hour() as u8,
        t.minute() as u8,
        t.second() as u8,
    )
    .ok()
}

fn from_dos_time(t: zip::DateTime) -> Option<SystemTime> {
    NaiveDate::from_ymd_opt(t.year().into(), t.month().into(), t.day().into())?
        .and_hms_opt(t.hour().into(), t.minute().into(), t.second().into())?
        .and_local_timezone(Local)
        .earliest()
        .map(SystemTime::from)
}

impl From<ZipError> for Stop {
    fn from(e: ZipError) -> Self {
        match e {
            ZipError::Io(e) => e.into(),
            e => Self::Problem("failed", e.to_string()),
        }
    }
}

impl From<sevenz_rust2::Error> for Stop {
    fn from(e: sevenz_rust2::Error) -> Self {
        match e {
            sevenz_rust2::Error::Io(e, _) => e.into(),
            e => Self::Problem("failed", e.to_string()),
        }
    }
}

impl<W> From<io::IntoInnerError<W>> for Stop {
    fn from(e: io::IntoInnerError<W>) -> Self {
        e.into_error().into()
    }
}

// --- Unpacking ----------------------------------------------------------------------

/// The dictionary of a 7Z or XZ file says how much memory unpacking takes, up to 4 GB.
const MAX_MEMORY_KB: u32 = 1 << 20;

/// When the content of an archive is too much to be honest.
#[derive(Clone, Copy)]
pub struct Limits {
    /// Up to here nothing is suspicious.
    pub free: u64,
    /// Beyond that, the content may be this many times as large as the archive…
    pub ratio: u64,
    /// …but never larger than this.
    pub total: u64,
    /// Millions of empty files fill a drive too.
    pub entries: usize,
}

pub const LIMITS: Limits = Limits { free: 1 << 30, ratio: 100, total: 1 << 40, entries: 1_000_000 };

pub struct Unpacking<'a> {
    report: Report<'a>,
    limits: Limits,
    file: File,
    size: u64,
    /// Out of the decompressor of a TAR, headers included.
    read: Cell<u64>,
    written: Cell<u64>,
    entries: Cell<usize>,
    stop: RefCell<Option<Stop>>,
    /// Links and special files, which are not unpacked.
    pub left_out: Cell<usize>,
}

/// What an archive knows about a file besides its name and data.
#[derive(Default)]
struct Details {
    #[cfg_attr(not(unix), allow(dead_code))] // only Unix marks programs
    mode: Option<u32>,
    modified: Option<SystemTime>,
}

impl<'a> Unpacking<'a> {
    pub fn open(path: &Path, limits: Limits, report: Report<'a>) -> Result<Self, Stop> {
        let file = File::open(path)?;
        let size = file.metadata()?.len();
        if size == 0 {
            return Err(Stop::Problem("archive_unreadable", "empty file".into()));
        }
        Ok(Self {
            report,
            limits,
            file,
            size,
            read: Cell::default(),
            written: Cell::default(),
            entries: Cell::default(),
            stop: RefCell::default(),
            left_out: Cell::default(),
        })
    }

    /// Unpacks into `folder`, which is new and empty.
    pub fn unpack(&self, format: Format, folder: &Path, password: &str) -> Result<(), Stop> {
        match format {
            Format::Zip => self.zip(folder, password),
            Format::SevenZ => self.seven_z(folder, password),
            Format::Tar => self.tar(self.input()?, folder),
            Format::TarGz => self.tar(MultiGzDecoder::new(self.input()?), folder),
            Format::TarXz => self.tar(XzReader::new_mem_limit(self.input()?, true, MAX_MEMORY_KB), folder),
            Format::Gz | Format::Bz2 => Err(Stop::code("no_route")),
        }
    }

    /// Writes the one file in a GZ or BZ2 to `out`.
    pub fn expand(&self, format: Format, out: &mut File) -> Result<(), Stop> {
        let broken = |e| self.broken(e);
        match format {
            Format::Gz => self.copy(&mut MultiGzDecoder::new(self.input()?), out, &broken),
            Format::Bz2 => self.copy(&mut MultiBzDecoder::new(self.input()?), out, &broken),
            _ => Err(Stop::code("no_route")),
        }
    }

    /// The copy of the handle shares its position with `file`, which gives the progress.
    fn input(&self) -> io::Result<BufReader<File>> {
        Ok(BufReader::with_capacity(BUFFER, self.file.try_clone()?))
    }

    fn entry(&self) -> Result<(), Stop> {
        self.entries.set(self.entries.get() + 1);
        if self.entries.get() > self.limits.entries {
            return Err(Stop::code("archive_bomb"));
        }
        self.grow(&self.written, 0)
    }

    fn leave_out(&self) {
        self.left_out.set(self.left_out.get() + 1);
    }

    fn grow(&self, count: &Cell<u64>, n: usize) -> Result<(), Stop> {
        let total = count.get() + n as u64;
        count.set(total);
        let Limits { free, ratio, total: most, .. } = self.limits;
        if total > most || (total > free && total / self.size > ratio) {
            return Err(Stop::code("archive_bomb"));
        }
        let position = (&self.file).stream_position()?;
        (self.report)((position as f64 / self.size as f64).min(1.0))
    }

    /// Why reading the archive failed.
    fn broken(&self, e: io::Error) -> Stop {
        use sevenz_rust2::Error::MaxMemLimited;
        if let Some(stop) = self.stop.take() {
            return stop;
        }
        let limited = e.get_ref().and_then(|e| e.downcast_ref::<sevenz_rust2::Error>());
        if e.kind() == io::ErrorKind::OutOfMemory || matches!(limited, Some(MaxMemLimited { .. })) {
            return Stop::code("archive_too_large");
        }
        Stop::Problem("archive_unreadable", e.to_string())
    }

    fn copy(
        &self,
        from: &mut dyn Read,
        to: &mut File,
        broken: &dyn Fn(io::Error) -> Stop,
    ) -> Result<(), Stop> {
        let mut buffer = vec![0; BUFFER];
        loop {
            let n = match from.read(&mut buffer) {
                Ok(0) => return Ok(()),
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(broken(e)),
            };
            self.grow(&self.written, n)?;
            to.write_all(&buffer[..n])?;
        }
    }

    /// Two entries with one name both stay: the second becomes "name (2)".
    fn write(
        &self,
        folder: &Path,
        name: &str,
        data: &mut dyn Read,
        details: &Details,
        broken: &dyn Fn(io::Error) -> Stop,
    ) -> Result<(), Stop> {
        let path = folder.join(name);
        let parent = path.parent().unwrap_or(folder);
        fs::create_dir_all(parent)?;
        let mut file = File::create_new(free_path(parent, &file_name(&path)))?;
        self.copy(data, &mut file, broken)?;
        // Not every drive can keep these.
        #[cfg(unix)]
        if details.mode.is_some_and(|mode| mode & 0o111 != 0) {
            use std::os::unix::fs::PermissionsExt;
            let mode = file.metadata()?.permissions().mode();
            // Whoever may read the program may run it.
            let _ = file.set_permissions(fs::Permissions::from_mode(mode | ((mode & 0o444) >> 2)));
        }
        if let Some(time) = details.modified {
            let _ = file.set_modified(time);
        }
        Ok(())
    }

    fn zip(&self, folder: &Path, password: &str) -> Result<(), Stop> {
        let unreadable = |e: ZipError| match e {
            ZipError::InvalidPassword | ZipError::UnsupportedArchive(ZipError::PASSWORD_REQUIRED) => {
                Stop::code("archive_password")
            }
            ZipError::Io(e) => self.broken(e),
            e => Stop::Problem("archive_unreadable", e.to_string()),
        };
        let mut zip = ZipArchive::new(self.input()?).map_err(unreadable)?;
        for index in 0..zip.len() {
            self.entry()?;
            let entry = zip.by_index_data(index).map_err(unreadable)?;
            let raw = entry.name().map_err(unreadable)?.into_owned();
            let (is_dir, encrypted) = (entry.is_dir(), entry.encrypted());
            let details =
                Details { mode: entry.unix_mode(), modified: entry.last_modified().and_then(from_dos_time) };
            if entry.is_symlink() {
                self.leave_out();
                continue;
            }
            let Some(name) = safe_name(&raw)? else { continue };
            if is_dir {
                fs::create_dir_all(folder.join(name))?;
                continue;
            }
            if encrypted && password.is_empty() {
                return Err(Stop::code("archive_password"));
            }
            drop(entry);
            let options = ZipReadOptions::new().password(Some(password.as_bytes()));
            let mut data = zip.by_index_with_options(index, options).map_err(unreadable)?;
            // The old ZIP encryption lets one wrong password in 256 through; then the data is wrong.
            let broken = |e| if encrypted { Stop::code("archive_password") } else { self.broken(e) };
            self.write(folder, &name, &mut data, &details, &broken)?;
        }
        Ok(())
    }

    fn seven_z(&self, folder: &Path, password: &str) -> Result<(), Stop> {
        use sevenz_rust2::Error;
        let open = |password: &str| -> Result<_, Error> {
            let memory = MAX_MEMORY_KB as usize;
            (&self.file).rewind()?;
            ArchiveReader::new_with_memory_limit(self.file.try_clone()?, Password::from(password), memory)
        };
        let unreadable = |e: Error, locked: bool| match e {
            Error::MaxMemLimited { .. } => Stop::code("archive_too_large"),
            Error::PasswordRequired | Error::MaybeBadPassword(_) => Stop::code("archive_password"),
            _ if locked => Stop::code("archive_password"),
            Error::Io(e, _) => self.broken(e),
            e => Stop::Problem("archive_unreadable", e.to_string()),
        };

        // Without a password first: that tells a locked archive from a damaged one.
        let mut opened = open("");
        let locked = match &opened {
            Ok(reader) => {
                let archive = reader.archive();
                (0..archive.files.len()).any(|i| archive.is_file_encrypted(i))
            }
            Err(e) => matches!(e, Error::PasswordRequired),
        };
        if locked {
            if password.is_empty() {
                return Err(Stop::code("archive_password"));
            }
            opened = open(password);
        }
        let mut reader = opened.map_err(|e| unreadable(e, locked))?;

        let broken = |e| if locked { Stop::code("archive_password") } else { self.broken(e) };
        let mut stop = None;
        let done = reader.for_each_entries_with_decision(|entry, data| {
            match self.seven_z_entry(entry, data, folder, &broken) {
                Ok(()) => Ok(EntryDecision::Continue),
                Err(why) => {
                    stop = Some(why);
                    Ok(EntryDecision::Stop)
                }
            }
        });
        match stop {
            Some(stop) => Err(stop),
            None => done.map_err(|e| unreadable(e, locked)),
        }
    }

    fn seven_z_entry(
        &self,
        entry: &ArchiveEntry,
        data: &mut dyn Read,
        folder: &Path,
        broken: &dyn Fn(io::Error) -> Stop,
    ) -> Result<(), Stop> {
        const UNIX: u32 = 0x8000;
        const REPARSE_POINT: u32 = 0x400;
        self.entry()?;
        let attributes = entry.windows_attributes();
        let mode = (attributes & UNIX != 0).then_some(attributes >> 16);
        let is_link = attributes & REPARSE_POINT != 0 || mode.is_some_and(|m| m & 0o170_000 == 0o120_000);
        if is_link {
            self.leave_out();
            return Ok(());
        }
        if entry.is_anti_item() {
            return Ok(());
        }
        let Some(name) = safe_name(entry.name())? else { return Ok(()) };
        if entry.is_directory() {
            return Ok(fs::create_dir_all(folder.join(name))?);
        }
        let modified = entry.last_modified_date();
        let modified = (u64::from(modified) > 0).then(|| SystemTime::from(modified));
        self.write(folder, &name, data, &Details { mode, modified }, broken)
    }

    fn tar(&self, input: impl Read, folder: &Path) -> Result<(), Stop> {
        let broken = |e| self.broken(e);
        let mut archive = tar::Archive::new(Metered { input, unpacking: self });
        for entry in archive.entries().map_err(broken)? {
            let mut entry = entry.map_err(broken)?;
            self.entry()?;
            let raw = String::from_utf8_lossy(&entry.path_bytes()).into_owned();
            let kind = entry.header().entry_type();
            let seconds = entry.header().mtime().unwrap_or(0);
            let details = Details {
                mode: entry.header().mode().ok(),
                modified: UNIX_EPOCH.checked_add(Duration::from_secs(seconds)).filter(|_| seconds > 0),
            };
            if kind.is_pax_global_extensions() {
                continue;
            }
            let is_dir = kind.is_dir() || (kind.is_file() && raw.ends_with('/'));
            if !is_dir && !kind.is_file() && !kind.is_contiguous() && !kind.is_gnu_sparse() {
                self.leave_out();
                continue;
            }
            let Some(name) = safe_name(&raw)? else { continue };
            if is_dir {
                fs::create_dir_all(folder.join(name))?;
            } else {
                self.write(folder, &name, &mut entry, &details, &broken)?;
            }
        }
        Ok(())
    }
}

/// Counts what comes out of the decompressor. The names in a TAR go into memory, so a header can
/// be a bomb as well.
struct Metered<'a, R> {
    input: R,
    unpacking: &'a Unpacking<'a>,
}

impl<R: Read> Read for Metered<'_, R> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let n = self.input.read(buffer)?;
        self.unpacking.grow(&self.unpacking.read, n).map_err(|stop| {
            *self.unpacking.stop.borrow_mut() = Some(stop);
            io::Error::other("stopped")
        })?;
        Ok(n)
    }
}

/// The path of an entry inside the target folder; nothing if it is that folder itself. Names that
/// this system cannot have, or gives a second meaning such as "file:stream" on Windows, are changed.
pub fn safe_name(raw: &str) -> Result<Option<String>, Stop> {
    let refuse = |why: &str| Err(Stop::Problem("archive_unsafe", why.into()));
    let name = raw.replace('\\', "/");
    let mut start = name.chars();
    let drive = start.next().is_some_and(|c| c.is_ascii_alphabetic()) && start.as_str().starts_with(":/");
    if name.starts_with('/') || drive {
        return refuse(raw);
    }
    if name.contains('\0') {
        return refuse("\\0");
    }
    let mut parts = Vec::new();
    for part in name.split('/') {
        match part {
            "" | "." => {}
            ".." => return refuse(raw),
            part if !valid_name(part) => {
                let mut part = part.replace(|c: char| c.is_control() || "\\:*?\"<>|".contains(c), "_");
                let end = part.trim_end_matches(['.', ' ']).len();
                part.replace_range(end.., &"_".repeat(part.len() - end));
                // What is still wrong now is a reserved name such as "con.txt".
                parts.push(if valid_name(&part) { part } else { format!("_{part}") });
            }
            part => parts.push(part.to_string()),
        }
    }
    Ok((!parts.is_empty()).then(|| parts.join("/")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_stay_inside_the_folder() {
        let safe = |raw| safe_name(raw).unwrap();
        assert_eq!(safe("a/b.txt").as_deref(), Some("a/b.txt"));
        assert_eq!(safe("./a//b.txt").as_deref(), Some("a/b.txt"));
        assert_eq!(safe("a\\b.txt").as_deref(), Some("a/b.txt"));
        assert_eq!(safe("..a/b..c").as_deref(), Some("..a/b..c"));
        for raw in ["", ".", "./"] {
            assert_eq!(safe(raw), None, "{raw}");
        }
        for raw in
            ["../a", "a/../../b", "a\\..\\..\\b", "/etc/passwd", "\\\\server\\x", "C:\\a", "c:/a", "a\0b"]
        {
            assert!(matches!(safe_name(raw), Err(Stop::Problem("archive_unsafe", _))), "{raw:?}");
        }
    }

    #[cfg(windows)]
    #[test]
    fn names_fit_windows() {
        let safe = |raw| safe_name(raw).unwrap().unwrap();
        assert_eq!(safe("dir/con.txt"), "dir/_con.txt");
        assert_eq!(safe("report.txt:hidden"), "report.txt_hidden");
        assert_eq!(safe("what?/a*.txt"), "what_/a_.txt");
        assert_eq!(safe("end. /x.."), "end__/x__");
    }

    #[test]
    fn times_of_zip_entries_survive() {
        let time = UNIX_EPOCH + Duration::from_secs(1_700_000_000);
        assert_eq!(from_dos_time(to_dos_time(time).unwrap()), Some(time));
        assert!(to_dos_time(UNIX_EPOCH).is_none(), "before 1980");
    }
}
