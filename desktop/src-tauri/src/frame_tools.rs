//! Export frames and Slideshow as jobs. One failing video does not stop the batch, and nothing is
//! overwritten.

use crate::{
    formats::Registry,
    frames::{self, FrameSettings, ShowSettings, Slide},
    jobs::{Cancelled, JobContext, JobError, JobResult, Progress, Task},
    media::Info,
    outputs::{self, Stop},
};
use std::{collections::BTreeMap, fs, path::PathBuf};

/// Pictures from every video into a folder of their own next to it.
pub struct FramesTask {
    pub sources: Vec<PathBuf>,
    pub settings: FrameSettings,
}

impl Task for FramesTask {
    fn kind(&self) -> &'static str {
        "frames"
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.clone()
    }

    fn options(&self) -> BTreeMap<String, String> {
        let pick = match self.settings.pick {
            frames::Pick::Every => "every",
            frames::Pick::Count => "count",
            frames::Pick::Range => "range",
        };
        BTreeMap::from([("pick".into(), pick.into()), ("to".into(), self.settings.to.extension().into())])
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
            let one = || -> Result<PathBuf, Stop> {
                tick(Some(0.0))?;
                Registry::get()
                    .format_of(&name)
                    .filter(|f| f.kind == "video")
                    .ok_or(Stop::code("not_video"))?;
                frames::export_frames(source, &Info::of(source)?, &self.settings, &tick)
            };
            match one() {
                Ok(folder) => result.outputs.push(folder),
                Err(Stop::Problem(code, detail)) => result.errors.push(JobError::new(name, code, detail)),
                Err(Stop::Cancelled) => {
                    // The folders of a cancelled job are not kept.
                    result.outputs.iter().for_each(|o| drop(fs::remove_dir_all(o)));
                    return Err(Cancelled);
                }
            }
        }
        Ok(result)
    }
}

/// One video of the pictures, in their order, next to the first one.
pub struct SlideshowTask {
    pub sources: Vec<PathBuf>,
    pub audio: Option<PathBuf>,
    pub settings: ShowSettings,
}

impl Task for SlideshowTask {
    fn kind(&self) -> &'static str {
        "slideshow"
    }

    fn inputs(&self) -> Vec<PathBuf> {
        self.sources.iter().chain(&self.audio).cloned().collect()
    }

    fn options(&self) -> BTreeMap<String, String> {
        let s = &self.settings;
        BTreeMap::from([
            ("to".into(), s.to.extension().into()),
            ("size".into(), format!("{}x{}", s.width, s.height)),
            ("seconds".into(), s.seconds.to_string()),
        ])
    }

    fn run(&mut self, ctx: &JobContext) -> Result<JobResult, Cancelled> {
        let mut result = JobResult::default();
        let registry = Registry::get();
        let mut slides = Vec::new();
        for path in &self.sources {
            let name = outputs::file_name(path);
            match registry.format_of(&name).filter(|f| f.kind == "image") {
                Some(format) => slides.push(Slide { path: path.clone(), format: format.id.clone() }),
                None => result.errors.push(JobError::new(name, "not_an_image", "")),
            }
        }
        let Some(first) = slides.first().map(|s| s.path.clone()) else {
            return Ok(result);
        };
        let to = self.settings.to;
        let name = format!("{} (slideshow).{}", outputs::stem(&first), to.extension());
        let tick = |part: Option<f64>| {
            if let Some(part) = part {
                ctx.report(Progress { file_index: 0, file_count: 1, file_name: name.clone(), overall: part });
            }
            ctx.check_cancelled()
        };
        let mut skipped = Vec::new();
        let made = tick(Some(0.0)).map_err(Stop::from).and_then(|()| {
            outputs::create_at(&first, &name, |target| {
                skipped = frames::slideshow(&slides, self.audio.as_deref(), target, &self.settings, &tick)?;
                Ok(())
            })
        });
        for (file, stop) in skipped {
            if let Stop::Problem(code, detail) = stop {
                result.errors.push(JobError::new(file, code, detail));
            }
        }
        match made {
            Ok(output) => result.outputs.push(output),
            Err(Stop::Problem(code, detail)) => {
                // Ffmpeg's problems are with the sound or the whole show, not with one picture.
                let file = match (code, &self.audio) {
                    (
                        "media_no_audio" | "media_unreadable" | "media_unsupported" | "missing",
                        Some(audio),
                    ) => outputs::file_name(audio),
                    _ => name,
                };
                result.errors.push(JobError::new(file, code, detail));
            }
            Err(Stop::Cancelled) => return Err(Cancelled),
        }
        Ok(result)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        frames::{Film, Fit, Pick, Still},
        media::testing::{talkie, tone},
        store::testing::TempDir,
    };
    use image::{Rgb, RgbImage};
    use std::{path::Path, sync::atomic::AtomicBool};

    fn run(task: &mut dyn Task) -> JobResult {
        task.run(&JobContext::for_test(Path::new("."), &AtomicBool::new(false), &|_| {})).unwrap()
    }

    fn codes(result: &JobResult) -> Vec<(&str, &str)> {
        result.errors.iter().map(|e| (e.file.as_str(), e.code.as_str())).collect()
    }

    #[test]
    fn frames_of_many_videos() {
        let t = TempDir::new();
        let (a, b) = (talkie(t.path(), "a.mp4", 2), talkie(t.path(), "b.mov", 2));
        let (bad, text) = (t.file("bad.mp4", "no video"), t.file("c.txt", "x"));
        let settings =
            FrameSettings { pick: Pick::Count, every: 0.0, count: 2, start: 0.0, end: 0.0, to: Still::Png };
        let mut task = FramesTask { sources: vec![a, bad, text, b], settings };
        let result = run(&mut task);
        assert_eq!(result.outputs, ["a (frames)", "b (frames)"].map(|n| t.path().join(n)));
        assert!(t.path().join("b (frames)/b 0002.png").is_file());
        assert_eq!(codes(&result), [("bad.mp4", "media_unreadable"), ("c.txt", "not_video")]);
    }

    #[test]
    fn a_slideshow_of_the_pictures() {
        let t = TempDir::new();
        let picture = |name: &str| {
            let path = t.path().join(name);
            RgbImage::from_pixel(64, 48, Rgb([10, 120, 200])).save(&path).unwrap();
            path
        };
        let (second, first) = (picture("b.png"), picture("a.jpg"));
        let song = t.path().join("song.wav");
        tone(&song, 1);
        let settings =
            ShowSettings { seconds: 1.0, width: 320, height: 240, fit: Fit::Contain, to: Film::Mp4 };
        let note = t.file("note.txt", "x");
        let mut task = SlideshowTask { sources: vec![second, note, first], audio: Some(song), settings };
        let result = run(&mut task);
        assert_eq!(result.outputs, [t.path().join("b (slideshow).mp4")]);
        assert_eq!(codes(&result), [("note.txt", "not_an_image")]);
        // Two seconds of pictures; the sound of one second ends before.
        let info = Info::of(&result.outputs[0]).unwrap();
        assert!(info.audio.is_some() && (info.duration - 2.0).abs() < 0.15, "{info:?}");

        let silent = talkie(t.path(), "film.mp4", 1);
        std::fs::write(&silent, "broken").unwrap();
        let mut task = SlideshowTask { audio: Some(silent), ..task };
        let result = run(&mut task);
        assert_eq!(codes(&result), [("note.txt", "not_an_image"), ("film.mp4", "media_unreadable")]);
        assert!(result.outputs.is_empty() && !t.path().join("b (slideshow) (2).mp4").exists());
    }
}
