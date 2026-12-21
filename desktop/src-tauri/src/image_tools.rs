//! The image tools as jobs: convert, compress and edit. One failing file does not stop the batch,
//! and nothing is overwritten.

use crate::{
    formats::{Format, Registry},
    fs::free_path,
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    picture::{decode, encode, estimate, fit_target, preset, Edit, ImageError, Level, Settings},
    trash::Trash,
};
use serde::{Deserialize, Serialize};
use std::{
    collections::BTreeMap,
    fs::{self, File},
    io::Write,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, PoisonError},
};

const CONVERT_QUALITY: u8 = 90;
const EDIT_QUALITY: u8 = 92;
/// Formats an edited image keeps; the others (SVG, HEIC, AVIF) become JPEG or PNG.
const WRITABLE: &[&str] = &["jpg", "png", "webp", "bmp", "ico", "gif", "tiff"];
const COMPRESSIBLE: &[&str] = &["jpg", "png", "webp"];

pub enum Tool {
    Convert {
        to: String,
    },
    /// Without `trash` the original stays; with it, the original goes there and the result takes its name.
    Compress {
        how: Compress,
        keep_metadata: bool,
        trash: Option<Arc<Mutex<Trash>>>,
    },
    Edit {
        edit: Edit,
        keep_metadata: bool,
    },
}

#[derive(Clone, Copy, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub enum Compress {
    Level(Level),
    Target(u64),
    Custom(Settings),
}

pub struct ImageTask {
    pub sources: Vec<PathBuf>,
    pub tool: Tool,
}

enum Stop {
    Cancelled,
    Problem(&'static str, String),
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
            ImageError::TooLarge => Self::Problem("too_large", String::new()),
            ImageError::Failed(detail) => Self::Problem("failed", detail),
        }
    }
}

impl From<std::io::Error> for Stop {
    fn from(e: std::io::Error) -> Self {
        let code = match e.kind() {
            std::io::ErrorKind::PermissionDenied => "denied",
            std::io::ErrorKind::StorageFull | std::io::ErrorKind::QuotaExceeded => "disk_full",
            _ => "io",
        };
        Self::Problem(code, e.to_string())
    }
}

impl Task for ImageTask {
    fn kind(&self) -> &'static str {
        match self.tool {
            Tool::Convert { .. } => "convert",
            Tool::Compress { .. } => "compress",
            Tool::Edit { .. } => "image_edit",
        }
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    fn options(&self) -> BTreeMap<String, String> {
        match &self.tool {
            Tool::Convert { to } => BTreeMap::from([("to".into(), to.clone())]),
            _ => BTreeMap::new(),
        }
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let count = self.sources.len();
        for (index, source) in self.sources.iter().enumerate() {
            let name = source.file_name().unwrap_or_default().to_string_lossy().into_owned();
            ctx.report(Progress {
                file_index: index,
                file_count: count,
                file_name: name.clone(),
                overall: index as f64 / count as f64,
            });
            match self.one(source, &name, ctx, &mut result.errors) {
                Ok(output) => result.outputs.push(output),
                Err(Stop::Problem(code, detail)) => result.errors.push(JobError::new(name, code, detail)),
                Err(Stop::Cancelled) => {
                    // Results of a cancelled job are not kept, unless the original is already gone.
                    if !matches!(self.tool, Tool::Compress { trash: Some(_), .. }) {
                        result.outputs.iter().for_each(|o| drop(fs::remove_file(o)));
                    }
                    return Err(Cancelled);
                }
            }
        }
        Ok(result)
    }
}

impl ImageTask {
    fn one(
        &self,
        source: &Path,
        name: &str,
        ctx: &JobContext,
        notes: &mut Vec<JobError>,
    ) -> Result<PathBuf, Stop> {
        ctx.check_cancelled()?;
        let registry = Registry::get();
        let from = registry.format_of(name).filter(|f| f.kind == "image");
        let from = from.ok_or(Stop::Problem("not_an_image", String::new()))?;
        let (bytes, format, suffix) = match &self.tool {
            Tool::Convert { to } => {
                let route =
                    registry.routes_from(&from.id).into_iter().find(|r| r.to == *to && r.plugin().is_none());
                let target = route.and_then(|_| registry.format(to));
                let target = target.ok_or(Stop::Problem("no_route", String::new()))?;
                let picture = decode(source, &from.id)?;
                ctx.check_cancelled()?;
                let settings = Settings { quality: CONVERT_QUALITY, longest_side: 0, colors: 0 };
                (picture.finish(encode(&picture.image, to, settings)?, false), target, "converted")
            }
            Tool::Compress { how, keep_metadata, .. } => {
                (compress(source, name, from, *how, *keep_metadata, ctx, notes)?, from, "compressed")
            }
            Tool::Edit { edit, keep_metadata } => {
                let mut picture = decode(source, &from.id)?;
                picture.image = edit.apply(picture.image);
                ctx.check_cancelled()?;
                let id = match from.id.as_str() {
                    id if WRITABLE.contains(&id) => id,
                    "svg" => "png",
                    _ => "jpg",
                };
                let target = registry.format(id).ok_or(Stop::Problem("no_route", String::new()))?;
                let settings = Settings { quality: EDIT_QUALITY, longest_side: 0, colors: 0 };
                (picture.finish(encode(&picture.image, id, settings)?, *keep_metadata), target, "edited")
            }
        };
        ctx.check_cancelled()?;

        let extension = Path::new(name).extension().unwrap_or_default().to_string_lossy().into_owned();
        let extension = if format.id == from.id { extension } else { format.extensions[0].clone() };
        let base = Path::new(name).file_stem().unwrap_or_default().to_string_lossy().into_owned();
        let folder = source.parent().unwrap_or(Path::new("."));
        let target = free_path(folder, &format!("{base} ({suffix}).{extension}"));
        let mut file = File::create_new(&target)?;
        if let Err(e) = file.write_all(&bytes).and_then(|()| file.sync_all()) {
            drop(file);
            let _ = fs::remove_file(&target); // no half files
            return Err(e.into());
        }
        drop(file);
        if let Tool::Compress { trash: Some(trash), .. } = &self.tool {
            let trash = trash.lock().unwrap_or_else(PoisonError::into_inner);
            // An original that cannot go to the trash stays, next to the result.
            if trash.move_in(&[source.to_path_buf()]).is_empty() && fs::rename(&target, source).is_ok() {
                return Ok(source.to_path_buf());
            }
        }
        Ok(target)
    }
}

fn compress(
    source: &Path,
    name: &str,
    format: &Format,
    how: Compress,
    keep_metadata: bool,
    ctx: &JobContext,
    notes: &mut Vec<JobError>,
) -> Result<Vec<u8>, Stop> {
    let id = format.id.as_str();
    if !COMPRESSIBLE.contains(&id) {
        return Err(Stop::Problem("compress_unsupported", String::new()));
    }
    let size = fs::metadata(source)?.len();
    if matches!(how, Compress::Target(target) if size <= target) {
        return Err(Stop::Problem("already_under_target", String::new()));
    }
    let picture = decode(source, id)?;
    let image = &picture.image;
    ctx.check_cancelled()?;
    let (bytes, fits) = match how {
        Compress::Level(level) => (encode(image, id, preset(level, id))?, true),
        Compress::Custom(settings) => (encode(image, id, settings)?, true),
        Compress::Target(target) => {
            fit_target(image, id, target.saturating_sub(picture.extra_bytes(keep_metadata)))?
        }
    };
    let bytes = picture.finish(bytes, keep_metadata);
    if bytes.len() as u64 >= size {
        return Err(Stop::Problem("not_smaller", String::new()));
    }
    if !fits {
        notes.push(JobError::new(name, "target_missed", bytes.len().to_string()));
    }
    Ok(bytes)
}

/// A format the selected files can be converted to.
#[derive(Debug, Serialize)]
pub struct Target {
    id: String,
    name: String,
    lossy: bool,
    warnings: Vec<&'static str>,
}

/// What every one of `paths` can become; empty if one of them is not an image FileKit reads.
pub fn targets(paths: &[PathBuf]) -> Vec<Target> {
    let registry = Registry::get();
    let format =
        |p: &PathBuf| registry.format_of(&p.file_name()?.to_string_lossy()).filter(|f| f.kind == "image");
    let Some(sources) = paths.iter().map(format).collect::<Option<Vec<_>>>() else {
        return Vec::new();
    };
    let common = registry.common_targets(&sources).into_iter();
    // Plugins come to desktop later; until then their formats are not offered.
    common
        .filter(|(f, routes)| f.kind == "image" && routes.iter().all(|r| r.plugin().is_none()))
        .map(|(target, routes)| {
            let from: Vec<_> = routes.iter().filter_map(|r| registry.format(&r.from)).collect();
            let lossy = routes.iter().any(|r| r.lossy());
            let mut warnings = Vec::new();
            if !target.lossy() && from.iter().any(|f| f.lossy()) {
                warnings.push("no_gain");
            } else if lossy {
                warnings.push("lossy");
            }
            if target.id == "jpg" && from.iter().any(|f| f.id != "jpg") {
                warnings.push("transparency");
            }
            if from.iter().any(|f| f.id == "gif") {
                warnings.push("animation");
            }
            Target { id: target.id.clone(), name: target.name.clone(), lossy, warnings }
        })
        .collect()
}

/// About how large all files become, for High, Medium and Low. At most three files are looked at.
pub fn estimates(paths: &[PathBuf]) -> Option<[u64; 3]> {
    let files: Vec<(&PathBuf, u64, &str)> = paths
        .iter()
        .filter_map(|p| {
            let format = Registry::get().format_of(&p.file_name()?.to_string_lossy())?;
            let id = COMPRESSIBLE.iter().find(|id| **id == format.id)?;
            Some((p, fs::metadata(p).ok()?.len(), *id))
        })
        .collect();
    let mut picks = vec![0, files.len() / 2, files.len().saturating_sub(1)];
    picks.dedup();
    let total: u64 = files.iter().map(|f| f.1).sum();
    let levels = [Level::High, Level::Medium, Level::Low];
    let (mut sums, mut count) = ([0.0; 3], 0.0);
    for (path, size, id) in picks.into_iter().filter_map(|i| files.get(i)) {
        let Ok(picture) = decode(path, id) else { continue };
        for (sum, level) in sums.iter_mut().zip(levels) {
            let bytes = estimate(&picture.image, id, preset(level, id)).ok()?;
            *sum += (bytes as f64 / (*size).max(1) as f64).min(1.0);
        }
        count += 1.0;
    }
    (count > 0.0).then(|| sums.map(|sum| (total as f64 * sum / count) as u64))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;
    use std::sync::atomic::AtomicBool;

    fn photo(t: &TempDir, name: &str) -> PathBuf {
        let image = image::RgbImage::from_fn(300, 200, |x, y| {
            image::Rgb([(x % 256) as u8, (y % 256) as u8, (x * y % 251) as u8])
        });
        let path = t.path().join(name);
        image.save(&path).unwrap();
        path
    }

    fn run(sources: &[&PathBuf], tool: Tool) -> JobResult {
        let mut task = ImageTask { sources: sources.iter().map(|p| p.to_path_buf()).collect(), tool };
        task.run(&JobContext::for_test(Path::new("."), &AtomicBool::new(false), &|_| {})).unwrap()
    }

    #[test]
    fn converts_a_batch_and_goes_on_after_a_bad_file() {
        let t = TempDir::new();
        let (a, b) = (photo(&t, "a.png"), photo(&t, "b.bmp"));
        let bad = t.file("bad.png", "no image");
        let result = run(&[&a, &bad, &b], Tool::Convert { to: "webp".into() });
        assert_eq!(
            result.outputs,
            [t.path().join("a (converted).webp"), t.path().join("b (converted).webp")]
        );
        assert_eq!(
            (result.errors[0].file.as_str(), result.errors[0].code.as_str()),
            ("bad.png", "unreadable")
        );
        // A second run does not overwrite.
        let again = run(&[&a], Tool::Convert { to: "webp".into() });
        assert!(!result.outputs.contains(&again.outputs[0]));
    }

    #[test]
    fn compresses_next_to_the_original_or_in_its_place() {
        let t = TempDir::new();
        let a = photo(&t, "a.png");
        let before = fs::metadata(&a).unwrap().len();
        let how = Compress::Level(Level::Medium);
        let kept = run(&[&a], Tool::Compress { how, keep_metadata: false, trash: None });
        assert!(kept.errors.is_empty(), "{:?}", kept.errors);
        assert_eq!(kept.outputs, [t.path().join("a (compressed).png")]);
        assert_eq!(fs::metadata(&a).unwrap().len(), before);

        let trash = Arc::new(Mutex::new(Trash::new(t.dir("data"))));
        let replaced = run(&[&a], Tool::Compress { how, keep_metadata: false, trash: Some(trash.clone()) });
        assert_eq!(replaced.outputs, std::slice::from_ref(&a));
        assert!(fs::metadata(&a).unwrap().len() < before);
        assert_eq!(trash.lock().unwrap().list().len(), 1);
    }

    #[test]
    fn says_why_nothing_was_compressed() {
        let t = TempDir::new();
        let (a, b) = (photo(&t, "a.png"), photo(&t, "b.bmp"));
        let how = Compress::Target(1 << 30);
        let result = run(&[&a, &b], Tool::Compress { how, keep_metadata: false, trash: None });
        let codes: Vec<_> = result.errors.iter().map(|e| e.code.as_str()).collect();
        assert_eq!(codes, ["already_under_target", "compress_unsupported"]);
        assert!(result.outputs.is_empty());
    }

    #[test]
    fn edits_and_keeps_the_format() {
        let t = TempDir::new();
        let a = photo(&t, "a.png");
        let edit = Edit { rotate: 90, percent: 50, ..Edit::default() };
        let result = run(&[&a], Tool::Edit { edit, keep_metadata: false });
        assert_eq!(result.outputs, [t.path().join("a (edited).png")]);
        assert_eq!(image::image_dimensions(&result.outputs[0]).unwrap(), (100, 150));
    }

    #[test]
    fn warns_before_converting() {
        let find = |name: &str, id: &str| {
            targets(&[PathBuf::from(name)]).into_iter().find(|t| t.id == id).unwrap().warnings
        };
        assert_eq!(find("a.png", "jpg"), ["lossy", "transparency"]);
        assert_eq!(find("a.jpg", "png"), ["no_gain"]);
        assert_eq!(find("a.gif", "png"), ["no_gain", "animation"]);
        assert!(targets(&[PathBuf::from("a.png"), PathBuf::from("b.txt")]).is_empty());
    }

    #[test]
    fn estimates_shrink_with_the_level() {
        let t = TempDir::new();
        let [high, medium, low] = estimates(&[photo(&t, "a.png")]).unwrap();
        assert!(high >= medium && medium >= low && low > 0);
        assert!(estimates(&[t.file("a.txt", "x")]).is_none());
    }
}
