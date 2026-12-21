//! The audio and video tools as jobs. One failing file does not stop the batch, and nothing is
//! overwritten.

use crate::{
    formats::Registry,
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    media::{self, Info, Made, Settings, Target},
    outputs::{self, Stop},
    trash::Trash,
};
use serde::Deserialize;
use std::{
    collections::BTreeMap,
    fs,
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
};

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    Audio,
    Video,
}

pub struct MediaTask {
    pub sources: Vec<PathBuf>,
    /// What the sources are.
    pub kind: Kind,
    pub settings: Settings,
    /// Compress: a result that is not smaller is not kept.
    pub shrink: bool,
    /// Without it the original stays; with it, the original goes there and the result takes its name.
    pub trash: Option<Arc<Mutex<Trash>>>,
}

impl Task for MediaTask {
    fn kind(&self) -> &'static str {
        match self.kind {
            Kind::Audio => "audio",
            Kind::Video => "video",
        }
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    fn options(&self) -> BTreeMap<String, String> {
        BTreeMap::from([("to".into(), self.settings.to.extension().into())])
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let count = self.sources.len();
        for (index, source) in self.sources.iter().enumerate() {
            let name = outputs::file_name(source);
            let tick = |part: Option<f64>| {
                if let Some(part) = part {
                    ctx.report(Progress {
                        file_index: index,
                        file_count: count,
                        file_name: name.clone(),
                        overall: (index as f64 + part) / count as f64,
                    });
                }
                ctx.check_cancelled()
            };
            match tick(Some(0.0))
                .map_err(Stop::from)
                .and_then(|()| self.one(source, &name, ctx.workspace, &tick))
            {
                Ok((output, Made::Whole)) => result.outputs.push(output),
                Ok((output, Made::CutShort)) => {
                    result.outputs.push(output);
                    result.errors.push(JobError::new(name, "media_cut_short", ""));
                }
                Err(Stop::Problem(code, detail)) => result.errors.push(JobError::new(name, code, detail)),
                Err(Stop::Cancelled) => {
                    // Results of a cancelled job are not kept, unless the original is already gone.
                    if self.trash.is_none() {
                        result.outputs.iter().for_each(|o| drop(fs::remove_file(o)));
                    }
                    return Err(Cancelled);
                }
            }
        }
        Ok(result)
    }
}

impl MediaTask {
    fn one(
        &self,
        source: &Path,
        name: &str,
        workspace: &Path,
        tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
    ) -> Result<(PathBuf, Made), Stop> {
        let (kind, wrong) = match self.kind {
            Kind::Audio => ("audio", "not_audio"),
            Kind::Video => ("video", "not_video"),
        };
        let format = Registry::get().format_of(name).filter(|f| f.kind == kind).ok_or(Stop::code(wrong))?;
        let to = self.settings.to;
        let info = Info::of(source)?;
        let from_video = self.kind == Kind::Video && !to.is_video();
        // Only then can a result that is not smaller be called a failure.
        let codec = match self.kind {
            Kind::Audio => info.audio.as_ref().map(|a| a.codec.as_str()),
            Kind::Video => info.video.as_ref().map(|v| v.codec.as_str()),
        };
        let same_format = format.extensions.iter().any(|e| e == to.extension());
        let same = same_format && codec == Some(to.codec()) && !self.settings.trims();
        let suffix = match () {
            () if from_video => "audio",
            () if self.settings.trims() => "trimmed",
            () if self.shrink || same_format => "compressed",
            () => "converted",
        };
        let result = format!("{} ({suffix}).{}", outputs::stem(source), to.extension());
        let mut made = Made::Whole;
        let output = outputs::create_at(source, &result, |target| {
            made = media::convert(source, target, &info, &self.settings, from_video, workspace, tick)?;
            if self.shrink || same && !matches!(to, Target::Wav | Target::Flac) {
                let size = |path| fs::metadata(path).map(|m| m.len());
                if made == Made::Whole && size(target)? >= size(source)? {
                    return Err(Stop::code("not_smaller"));
                }
            }
            Ok(())
        })?;
        Ok(match &self.trash {
            // A file that could not be read to its end stays where it is.
            Some(trash) if made == Made::Whole => (outputs::replace(source, output, trash), made),
            _ => (output, made),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        media::testing::{film, talkie, tone},
        picture::Level,
        store::testing::TempDir,
    };
    use std::sync::atomic::{AtomicBool, Ordering};

    fn task(sources: &[&PathBuf], kind: Kind, to: Target) -> MediaTask {
        let settings = Settings { to, level: Level::Medium, mono: false, start: 0.0, end: 0.0 };
        MediaTask {
            sources: sources.iter().map(|p| p.to_path_buf()).collect(),
            kind,
            settings,
            shrink: false,
            trash: None,
        }
    }

    fn run(mut task: MediaTask) -> JobResult {
        task.run(&JobContext::for_test(Path::new("."), &AtomicBool::new(false), &|_| {})).unwrap()
    }

    fn codes(result: &JobResult) -> Vec<(&str, &str)> {
        result.errors.iter().map(|e| (e.file.as_str(), e.code.as_str())).collect()
    }

    #[test]
    fn goes_on_after_a_bad_file() {
        let t = TempDir::new();
        let (a, b) = (t.path().join("a.wav"), t.path().join("b.wav"));
        tone(&a, 1);
        tone(&b, 1);
        let (bad, text) = (t.file("bad.mp3", "no sound"), t.file("c.txt", "x"));
        let result = run(task(&[&a, &bad, &text, &b], Kind::Audio, Target::Mp3));
        assert_eq!(result.outputs, ["a (converted).mp3", "b (converted).mp3"].map(|n| t.path().join(n)));
        assert_eq!(codes(&result), [("bad.mp3", "media_unreadable"), ("c.txt", "not_audio")]);
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 6); // no half files

        // High would make a Medium file larger.
        let mut low = task(&[&result.outputs[0]], Kind::Audio, Target::Mp3);
        low.settings.level = Level::High;
        assert_eq!(codes(&run(low)), [("a (converted).mp3", "not_smaller")]);
    }

    #[test]
    fn names_the_result_after_what_was_done() {
        let t = TempDir::new();
        let film = talkie(t.path(), "a.mp4", 3);
        let sound = run(task(&[&film], Kind::Video, Target::M4a));
        assert_eq!(sound.outputs, [t.path().join("a (audio).m4a")]);
        let mut trim = task(&[&film], Kind::Video, Target::Mp4);
        trim.settings.start = 1.0;
        assert_eq!(run(trim).outputs, [t.path().join("a (trimmed).mp4")]);
        let mut small = task(&[&film], Kind::Video, Target::Mp4);
        small.settings.level = Level::Low;
        assert_eq!(run(small).outputs, [t.path().join("a (compressed).mp4")]);
        assert_eq!(
            run(task(&[&film], Kind::Video, Target::Webm)).outputs,
            [t.path().join("a (converted).webm")]
        );
    }

    #[test]
    fn takes_the_place_of_the_original() {
        let t = TempDir::new();
        let source = t.path().join("a.wav");
        tone(&source, 1);
        let trash = Arc::new(Mutex::new(Trash::new(t.dir("data"))));
        let task = MediaTask { trash: Some(trash.clone()), ..task(&[&source], Kind::Audio, Target::Flac) };
        assert_eq!(run(task).outputs, [t.path().join("a.flac")]);
        assert!(!source.exists());
        assert_eq!(trash.lock().unwrap().list().len(), 1);
    }

    #[test]
    fn a_cancelled_job_leaves_nothing() {
        let t = TempDir::new();
        let source = t.path().join("a.mkv");
        film(&source, (1280, 720), 30, 4);
        let cancelled = AtomicBool::new(false);
        // Stops as soon as it is under way.
        let report = |p: Progress| cancelled.store(p.overall > 0.0, Ordering::Relaxed);
        let mut task = task(&[&source], Kind::Video, Target::Mp4);
        assert!(task.run(&JobContext::for_test(Path::new("."), &cancelled, &report)).is_err());
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 1);
    }
}
