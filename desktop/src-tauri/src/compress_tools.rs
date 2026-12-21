//! Compresses images, PDFs, audio and video of one selection in one job (spec/COMPRESSION.md).
//! The tool of each kind does its share.

use crate::{
    formats::Registry,
    image_tools::{self, Compress, ImageTask},
    jobs::{Cancelled, JobContext, JobResult, Progress, Task},
    media::{Settings, Target},
    media_tools::{Kind, MediaTask},
    outputs,
    pdf_tools::{self, PdfTask},
    picture::Level,
    trash::Trash,
};
use std::{
    collections::BTreeMap,
    fs,
    path::PathBuf,
    sync::{Arc, Mutex},
};

pub struct CompressTask {
    parts: Vec<Box<dyn Task>>,
    keep_original: bool,
}

impl CompressTask {
    /// Without `trash` the originals stay; with it, they go there and the results take their names.
    pub fn new(
        sources: Vec<PathBuf>,
        level: Level,
        keep_metadata: bool,
        trash: Option<Arc<Mutex<Trash>>>,
    ) -> Self {
        let (mut images, mut pdfs, mut audio, mut videos) = (vec![], vec![], vec![], vec![]);
        for source in sources {
            let format = Registry::get().format_of(&outputs::file_name(&source));
            match format.map(|f| (f.id.as_str(), f.kind.as_str())) {
                Some(("pdf", _)) => pdfs.push(source),
                Some((_, "audio")) => audio.push(source),
                Some((_, "video")) => videos.push(source),
                _ => images.push(source), // it names the ones it cannot use
            }
        }
        let keep_original = trash.is_none();
        let mut parts: Vec<Box<dyn Task>> = vec![];
        if !images.is_empty() {
            let how = Compress::Level(level);
            let tool = image_tools::Tool::Compress { how, keep_metadata, trash: trash.clone() };
            parts.push(Box::new(ImageTask { sources: images, tool }));
        }
        if !pdfs.is_empty() {
            let trash = trash.clone();
            let tool = pdf_tools::Tool::Compress { level, greyscale: false, keep_metadata, trash };
            parts.push(Box::new(PdfTask { sources: pdfs, tool }));
        }
        for (sources, kind, to) in [(audio, Kind::Audio, Target::M4a), (videos, Kind::Video, Target::Mp4)] {
            if !sources.is_empty() {
                let settings = Settings { to, level, mono: false, start: 0.0, end: 0.0 };
                let trash = trash.clone();
                parts.push(Box::new(MediaTask { sources, kind, settings, shrink: true, trash }));
            }
        }
        Self { parts, keep_original }
    }
}

impl Task for CompressTask {
    fn kind(&self) -> &'static str {
        "compress"
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.parts.iter().flat_map(|part| part.inputs()).collect()
    }

    fn options(&self) -> BTreeMap<String, String> {
        BTreeMap::new()
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let count = self.inputs().len();
        let mut before = 0;
        for part in &mut self.parts {
            let mine = part.inputs().len();
            let report = |p: Progress| {
                ctx.report(Progress {
                    file_index: before + p.file_index,
                    file_count: count,
                    file_name: p.file_name,
                    overall: (before as f64 + p.overall * mine as f64) / count as f64,
                });
            };
            match part.run(&ctx.part(&report)) {
                Ok(done) => {
                    result.outputs.extend(done.outputs);
                    result.errors.extend(done.errors);
                }
                Err(Cancelled) => {
                    // The part has removed its own results, unless the originals are already gone.
                    if self.keep_original {
                        result.outputs.iter().for_each(|o| drop(fs::remove_file(o)));
                    }
                    return Err(Cancelled);
                }
            }
            before += mine;
        }
        Ok(result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{media::testing::tone, store::testing::TempDir};
    use std::{
        cell::RefCell,
        sync::atomic::{AtomicBool, Ordering},
    };

    fn files(t: &TempDir) -> Vec<PathBuf> {
        let path = |name| t.path().join(name);
        tone(&path("song.wav"), 2);
        fs::write(path("broken.pdf"), "no PDF").unwrap();
        fs::write(path("notes.txt"), "text").unwrap();
        let photo = image::RgbImage::from_fn(300, 200, |x, y| {
            image::Rgb([(x % 256) as u8, (y % 256) as u8, (x * y % 251) as u8])
        });
        photo.save(path("photo.png")).unwrap();
        ["song.wav", "broken.pdf", "notes.txt", "photo.png"].map(path).to_vec()
    }

    #[test]
    fn compresses_every_kind_in_one_job() {
        let t = TempDir::new();
        let mut task = CompressTask::new(files(&t), Level::Low, false, None);
        assert_eq!(task.inputs().len(), 4);
        let seen = RefCell::new(vec![]);
        let report = |p: Progress| seen.borrow_mut().push((p.file_index, p.file_count, p.overall));
        let result = task.run(&JobContext::for_test(t.path(), &AtomicBool::new(false), &report)).unwrap();
        let names = ["photo (compressed).png", "song (compressed).m4a"].map(|n| t.path().join(n));
        assert_eq!(result.outputs, names);
        let bad: Vec<_> = result.errors.iter().map(|e| e.file.as_str()).collect();
        assert_eq!(bad, ["notes.txt", "broken.pdf"]);

        let seen = seen.into_inner();
        assert!(seen.iter().all(|&(_, count, overall)| count == 4 && (0.0..=1.0).contains(&overall)));
        assert!(seen.windows(2).all(|w| w[0].0 <= w[1].0 && w[0].2 <= w[1].2), "{seen:?}");
        assert_eq!(seen.last().unwrap().0, 3);
    }

    #[test]
    fn keeps_no_audio_that_got_larger() {
        let t = TempDir::new();
        let source = t.path().join("a.wav");
        tone(&source, 2);
        let run = |source: PathBuf, level| {
            let mut task = CompressTask::new(vec![source], level, false, None);
            task.run(&JobContext::for_test(t.path(), &AtomicBool::new(false), &|_| {})).unwrap()
        };
        let low = run(source, Level::Low).outputs.remove(0);
        let high = run(low, Level::High);
        assert_eq!(high.errors[0].code, "not_smaller");
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 2);
    }

    #[test]
    fn a_cancelled_job_leaves_nothing_behind() {
        let t = TempDir::new();
        let mut task = CompressTask::new(files(&t), Level::Low, false, None);
        let stop = AtomicBool::new(false);
        // The photo is done by the time the song starts.
        let report = |p: Progress| stop.store(p.file_name == "song.wav", Ordering::Relaxed);
        assert!(task.run(&JobContext::for_test(t.path(), &stop, &report)).is_err());
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 4);
    }
}
