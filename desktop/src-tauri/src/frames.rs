//! Pictures out of a video, and a video out of pictures (#41), with the bundled ffmpeg. ffmpeg
//! hands the pictures over as PAM and takes them as raw RGB, so PNG and JPG stay with the `image`
//! code of the app and ffmpeg needs no zlib.

use crate::{
    jobs::Cancelled,
    media::{self, Info},
    outputs::{self, Stop},
    picture::{self, Level},
};
use image::{imageops, imageops::FilterType, DynamicImage, RgbImage, Rgba, RgbaImage};
use serde::Deserialize;
use std::{
    fs,
    io::{self, BufRead, BufReader, Write},
    path::{Path, PathBuf},
    process::{ChildStdin, Command, Stdio},
    sync::mpsc::{self, RecvTimeoutError},
    thread,
    time::Duration,
};

/// At most this many pictures from one video; more is a mistake, not a wish.
pub const MAX_FRAMES: u64 = 10_000;
/// Pictures per second of a slideshow: enough for players and seeking, and still small.
pub const SLIDESHOW_FPS: u32 = 25;

// --- Frames out of a video ---------------------------------------------------------------------

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Pick {
    /// One picture every `every` seconds.
    Every,
    /// `count` pictures, spread evenly.
    Count,
    /// Every picture from `start` to `end`.
    Range,
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Still {
    Png,
    Jpg,
}

impl Still {
    pub fn extension(self) -> &'static str {
        match self {
            Self::Png => "png",
            Self::Jpg => "jpg",
        }
    }
}

#[derive(Clone, Copy, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct FrameSettings {
    pub pick: Pick,
    #[serde(default)]
    pub every: f64,
    #[serde(default)]
    pub count: u32,
    /// In seconds; an `end` of 0 is the end of the video.
    #[serde(default)]
    pub start: f64,
    #[serde(default)]
    pub end: f64,
    pub to: Still,
}

/// How the pictures are taken. The same rules as android/…/media/Frames.kt.
#[derive(Debug, PartialEq)]
pub enum Plan {
    /// One run of ffmpeg from `start` for `length` seconds (0: to the end), through `filter`.
    /// `expected` pictures, or 0 if that is not known.
    Stream { start: f64, length: f64, filter: Option<String>, expected: u64 },
    /// One picture at each of these times, each found on its own: fast for a few pictures of a
    /// long video.
    At(Vec<f64>),
}

/// `duration` and `fps` are 0 when they are not known.
pub fn plan(settings: &FrameSettings, duration: f64, fps: f64) -> Result<Plan, Stop> {
    match settings.pick {
        Pick::Every => {
            let every = settings.every;
            if !every.is_finite() || every <= 0.0 {
                return Err(Stop::Problem("failed", "no time between pictures".into()));
            }
            // In milliseconds, so the rate is a fraction that ffmpeg reads exactly.
            let ms = ((every * 1000.0).round() as u64).max(1);
            // ffmpeg takes the pictures at 0, every, 2 × every … before the end.
            let expected = if duration > 0.0 { ((duration * 1000.0) as u64).div_ceil(ms) } else { 0 };
            if expected > MAX_FRAMES {
                return Err(Stop::code("frames_too_many"));
            }
            Ok(Plan::Stream { start: 0.0, length: 0.0, filter: Some(format!("fps=1000/{ms}")), expected })
        }
        Pick::Count => {
            let count = settings.count;
            if count == 0 {
                return Err(Stop::Problem("failed", "no pictures".into()));
            }
            if u64::from(count) > MAX_FRAMES {
                return Err(Stop::code("frames_too_many"));
            }
            if duration <= 0.0 {
                return Err(Stop::code("frames_length"));
            }
            // The middle of each part, so neither a black first nor a missing last picture.
            let step = duration / f64::from(count);
            Ok(Plan::At((0..count).map(|i| step * (f64::from(i) + 0.5)).collect()))
        }
        Pick::Range => {
            let (start, end) = (settings.start, settings.end);
            let wrong = !start.is_finite() || !end.is_finite() || start < 0.0 || end < 0.0;
            if wrong || end > 0.0 && end <= start || duration > 0.0 && start >= duration {
                return Err(Stop::code("media_trim"));
            }
            let last = match (end > 0.0, duration > 0.0) {
                (true, true) => end.min(duration),
                (true, false) => end,
                (false, _) => duration,
            };
            let expected = if fps > 0.0 && last > 0.0 { ((last - start) * fps).ceil() as u64 } else { 0 };
            if expected > MAX_FRAMES {
                return Err(Stop::code("frames_too_many"));
            }
            let length = if end > 0.0 { end - start } else { 0.0 };
            Ok(Plan::Stream { start, length, filter: None, expected })
        }
    }
}

/// "clip 0001.png" …; at least four digits, so the names sort in order.
pub fn frame_name(stem: &str, number: u64, expected: u64, to: Still) -> String {
    let digits = expected.max(1).to_string().len().max(4);
    format!("{stem} {number:0digits$}.{}", to.extension())
}

/// Writes the pictures into a new folder "name (frames)" next to `source`. Nothing is left behind
/// if it fails. Returns the folder.
pub fn export_frames(
    source: &Path,
    info: &Info,
    settings: &FrameSettings,
    tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
) -> Result<PathBuf, Stop> {
    let fps = info.video.as_ref().ok_or(Stop::code("media_no_video"))?.fps;
    let plan = plan(settings, info.duration, fps)?;
    let stem = outputs::stem(source);
    let folder = new_folder(source.parent().unwrap_or(Path::new(".")), &format!("{stem} (frames)"))?;
    let written =
        outputs::guarded("failed", || write_frames(source, &folder, &stem, &plan, settings.to, tick));
    match written {
        Ok(0) => {
            let _ = fs::remove_dir_all(&folder);
            Err(Stop::code("media_unreadable"))
        }
        Ok(_) => Ok(folder),
        Err(stop) => {
            let _ = fs::remove_dir_all(&folder);
            Err(stop)
        }
    }
}

/// "name", or "name (2)" …: a new folder. The dot of "a.b (frames)" is not an extension.
fn new_folder(dir: &Path, name: &str) -> Result<PathBuf, Stop> {
    for n in 1_u32.. {
        let path = if n == 1 { dir.join(name) } else { dir.join(format!("{name} ({n})")) };
        match fs::create_dir(&path) {
            Ok(()) => return Ok(path),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => continue,
            Err(e) => return Err(e.into()),
        }
    }
    unreachable!("a free name")
}

fn write_frames(
    source: &Path,
    folder: &Path,
    stem: &str,
    plan: &Plan,
    to: Still,
    tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
) -> Result<u64, Stop> {
    let ext = to.extension();
    let mut written = 0;
    let mut save = |picture: RgbImage, expected: u64| -> Result<(), Stop> {
        written += 1;
        let bytes =
            picture::encode(&DynamicImage::ImageRgb8(picture), ext, picture::preset(Level::High, ext))?;
        fs::write(folder.join(frame_name(stem, written, expected, to)), bytes)?;
        Ok(())
    };
    match plan {
        Plan::Stream { start, length, filter, expected } => {
            let mut command = media::command()?;
            command.args(["-v", "error"]);
            if *start > 0.0 {
                command.args(["-ss", &start.to_string()]);
            }
            if *length > 0.0 {
                command.args(["-t", &length.to_string()]);
            }
            command.arg("-i").arg(media::url(source)).args(["-map", "0:V:0"]);
            if let Some(filter) = filter {
                command.args(["-vf", filter]);
            }
            // Each picture once, at its own time, and never more than the limit.
            command.args(["-fps_mode", "passthrough", "-frames:v", &MAX_FRAMES.to_string()]);
            command.args(PAM_OUT);
            stream(command, *expected, tick, |picture| save(picture, *expected))?;
        }
        Plan::At(times) => {
            let expected = times.len() as u64;
            for (index, time) in times.iter().enumerate() {
                tick(Some(index as f64 / expected as f64))?;
                let mut command = media::command()?;
                command.args(["-v", "error", "-ss", &time.to_string(), "-i"]).arg(media::url(source));
                command.args(["-map", "0:V:0", "-frames:v", "1"]).args(PAM_OUT);
                // A time past the last picture gives nothing; the others still count.
                stream(command, 0, &|_| tick(None), |picture| save(picture, expected))?;
            }
        }
    }
    Ok(written)
}

const PAM_OUT: [&str; 8] = ["-pix_fmt", "rgb24", "-c:v", "pam", "-f", "image2pipe", "-y", "pipe:1"];

/// Runs ffmpeg and gives every PAM picture it writes to `keep`. `tick` gets the part of
/// `expected` that is done, and can stop the work.
fn stream(
    mut command: Command,
    expected: u64,
    tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
    mut keep: impl FnMut(RgbImage) -> Result<(), Stop>,
) -> Result<u64, Stop> {
    let mut child = command.stdout(Stdio::piped()).stderr(Stdio::piped()).spawn()?;
    let (stdout, stderr) = (child.stdout.take().expect("a pipe"), child.stderr.take().expect("a pipe"));
    let said = thread::spawn(move || media::last_words(stderr));
    // Two pictures wait at most; a 4K picture is 25 MB.
    let (send, pictures) = mpsc::sync_channel(2);
    let reader = thread::spawn(move || {
        let mut from = BufReader::with_capacity(1 << 20, stdout);
        loop {
            let next = read_pam(&mut from);
            let end = !matches!(next, Ok(Some(_)));
            if send.send(next).is_err() || end {
                break;
            }
        }
    });
    let mut count = 0;
    let outcome = loop {
        let mut progress = None;
        match pictures.recv_timeout(Duration::from_millis(100)) {
            Ok(Ok(Some(picture))) => {
                count += 1;
                if let Err(stop) = keep(picture) {
                    break Err(stop);
                }
                progress = (expected > 0).then(|| (count as f64 / expected as f64).min(1.0));
            }
            Ok(Ok(None)) | Err(RecvTimeoutError::Disconnected) => break Ok(()),
            Ok(Err(e)) => break Err(Stop::Problem("media_unreadable", e.to_string())),
            Err(RecvTimeoutError::Timeout) => {}
        }
        if let Err(cancelled) = tick(progress) {
            break Err(cancelled.into());
        }
    };
    if outcome.is_err() {
        let _ = child.kill();
    }
    drop(pictures); // a reader that waits to send stops now
    let status = child.wait()?;
    let _ = reader.join();
    let said = said.join().unwrap_or_default();
    outcome?;
    if !status.success() {
        return Err(media::problem(&said));
    }
    Ok(count)
}

/// One PAM picture of RGB, as ffmpeg's "pam" encoder writes it; None at the end of the stream.
fn read_pam(from: &mut impl BufRead) -> io::Result<Option<RgbImage>> {
    let wrong = |what: &str| io::Error::new(io::ErrorKind::InvalidData, format!("PAM: {what}"));
    let (mut width, mut height, mut depth) = (0_u32, 0_u32, 0_u32);
    let mut line = String::new();
    let mut first = true;
    loop {
        line.clear();
        if from.read_line(&mut line)? == 0 {
            return if first { Ok(None) } else { Err(wrong("cut short")) };
        }
        let text = line.trim();
        if first {
            if text != "P7" {
                return Err(wrong("not a PAM picture"));
            }
            first = false;
            continue;
        }
        let number = |s: &str| s.trim().parse::<u32>().map_err(|_| wrong("bad number"));
        match text.split_once(' ') {
            Some(("WIDTH", n)) => width = number(n)?,
            Some(("HEIGHT", n)) => height = number(n)?,
            Some(("DEPTH", n)) => depth = number(n)?,
            _ if text == "ENDHDR" => break,
            _ => {} // MAXVAL, TUPLTYPE, comments
        }
    }
    if depth != 3 || width == 0 || height == 0 {
        return Err(wrong("not RGB"));
    }
    let size = u64::from(width) * u64::from(height) * 3;
    if size > picture::MAX_MEMORY {
        return Err(wrong("too large"));
    }
    let mut pixels = vec![0; size as usize];
    from.read_exact(&mut pixels)?;
    Ok(RgbImage::from_raw(width, height, pixels))
}

// --- A video out of pictures -------------------------------------------------------------------

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Fit {
    /// The whole picture, with black bars where it does not fill the video.
    Contain,
    /// The video is filled; what sticks out is cut off.
    Cover,
}

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Film {
    Mp4,
    Webm,
}

impl Film {
    pub fn extension(self) -> &'static str {
        match self {
            Self::Mp4 => "mp4",
            Self::Webm => "webm",
        }
    }
}

#[derive(Clone, Copy, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ShowSettings {
    /// How long each picture is shown.
    pub seconds: f64,
    pub width: u32,
    pub height: u32,
    pub fit: Fit,
    pub to: Film,
}

impl ShowSettings {
    /// Even sides, as H.264 in 4:2:0 needs, up to 4K.
    fn wrong(&self) -> bool {
        let side = |n: u32| (16..=3840).contains(&n) && n.is_multiple_of(2);
        !(self.seconds.is_finite()
            && (0.1..=3600.0).contains(&self.seconds)
            && side(self.width)
            && side(self.height))
    }
}

/// `image` fitted into the video's size, on black.
pub fn place(image: &DynamicImage, width: u32, height: u32, fit: Fit) -> RgbImage {
    let mut canvas = RgbaImage::from_pixel(width, height, Rgba([0, 0, 0, 255]));
    let fitted = match fit {
        Fit::Contain => image.resize(width, height, FilterType::Triangle),
        Fit::Cover => image.resize_to_fill(width, height, FilterType::Triangle),
    };
    let x = i64::from(width.saturating_sub(fitted.width()) / 2);
    let y = i64::from(height.saturating_sub(fitted.height()) / 2);
    imageops::overlay(&mut canvas, &fitted.to_rgba8(), x, y); // a see-through picture is on black
    DynamicImage::ImageRgba8(canvas).to_rgb8()
}

/// A picture of the show and its format id; the order is the order of the show.
pub struct Slide {
    pub path: PathBuf,
    pub format: String,
}

/// Writes the slideshow to `target`, which may exist. Pictures that cannot be read are left out,
/// and returned with the reason.
pub fn slideshow(
    slides: &[Slide],
    audio: Option<&Path>,
    target: &Path,
    settings: &ShowSettings,
    tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
) -> Result<Vec<(String, Stop)>, Stop> {
    if settings.wrong() || slides.is_empty() {
        return Err(Stop::Problem("failed", "wrong slideshow settings".into()));
    }
    if let Some(audio) = audio {
        if Info::of(audio)?.audio.is_none() {
            return Err(Stop::code("media_no_audio"));
        }
    }
    // A picture that cannot be read is found before ffmpeg starts, so the length is right.
    let mut skipped = Vec::new();
    let slides: Vec<&Slide> = slides
        .iter()
        .filter(|slide| {
            match outputs::guarded("unreadable", || Ok(picture::size(&slide.path, &slide.format)?)) {
                Ok(_) => true,
                Err(stop) => {
                    skipped.push((outputs::file_name(&slide.path), stop));
                    false
                }
            }
        })
        .collect();
    if slides.is_empty() {
        return Err(skipped.into_iter().next().map_or(Stop::code("unreadable"), |(_, stop)| stop));
    }
    let ShowSettings { seconds, width, height, to, .. } = *settings;
    let length = seconds * slides.len() as f64;
    let ms = ((seconds * 1000.0).round() as u64).max(1);
    let mut command = media::command()?;
    command.args(["-y", "-v", "error", "-nostats", "-progress", "pipe:1"]);
    command.args(["-f", "rawvideo", "-pixel_format", "rgb24", "-video_size", &format!("{width}x{height}")]);
    command.args(["-framerate", &format!("1000/{ms}"), "-i", "pipe:0"]);
    if let Some(audio) = audio {
        command.arg("-i").arg(media::url(audio));
    }
    command.args(["-map", "0:v:0"]);
    if audio.is_some() {
        command.args(["-map", "1:a:0"]);
    }
    command.args(["-vf", &format!("fps={SLIDESHOW_FPS},format=yuv420p"), "-t", &length.to_string()]);
    command.args(["-map_metadata", "-1"]);
    match to {
        Film::Mp4 => {
            command.args(["-c:v", "libx264", "-crf", "20", "-tune", "stillimage"]);
            command.args(["-c:a", "aac", "-b:a", "160k", "-movflags", "+faststart", "-f", "mp4"]);
        }
        Film::Webm => {
            command.args(["-c:v", "libvpx-vp9", "-crf", "32", "-b:v", "0", "-cpu-used", "4", "-row-mt", "1"]);
            command.args(["-c:a", "opus", "-strict", "-2", "-ar", "48000", "-b:a", "128k", "-f", "webm"]);
        }
    }
    command.arg(media::url(target)).stdin(Stdio::piped());

    let (_, frames, (more, shown)) =
        media::run_fed(command, length, tick, |stdin| give(&slides, settings, stdin))?;
    skipped.extend(more);
    if shown == 0 || frames == 0 {
        return Err(skipped.into_iter().next().map_or(Stop::code("unreadable"), |(_, stop)| stop));
    }
    Ok(skipped)
}

/// Gives ffmpeg one picture for each slide, and the last one again: a picture lasts until the
/// next one comes, and the length cuts the extra one off.
fn give(
    slides: &[&Slide],
    settings: &ShowSettings,
    stdin: Option<ChildStdin>,
) -> (Vec<(String, Stop)>, usize) {
    let (mut skipped, mut shown) = (Vec::new(), 0);
    let Some(mut to) = stdin else { return (skipped, shown) };
    let mut last = None;
    for slide in slides {
        let picture = outputs::guarded("unreadable", || Ok(picture::decode(&slide.path, &slide.format)?));
        match picture {
            Ok(picture) => {
                let frame = place(&picture.image, settings.width, settings.height, settings.fit);
                if to.write_all(frame.as_raw()).is_err() {
                    return (skipped, shown); // ffmpeg stopped; it says why
                }
                shown += 1;
                last = Some(frame);
            }
            Err(stop) => skipped.push((outputs::file_name(&slide.path), stop)),
        }
    }
    if let Some(frame) = last {
        let _ = to.write_all(frame.as_raw());
    }
    (skipped, shown)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{
        media::testing::{about, film, talkie, tone},
        store::testing::TempDir,
    };
    use image::Rgb;

    const EVERY: FrameSettings =
        FrameSettings { pick: Pick::Every, every: 1.0, count: 0, start: 0.0, end: 0.0, to: Still::Png };

    fn code<T: std::fmt::Debug>(result: Result<T, Stop>) -> &'static str {
        match result {
            Err(Stop::Problem(code, _)) => code,
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn plans_the_pictures() {
        let every = plan(&FrameSettings { every: 2.5, ..EVERY }, 10.0, 25.0).unwrap();
        let filter = Some("fps=1000/2500".to_string());
        assert_eq!(every, Plan::Stream { start: 0.0, length: 0.0, filter, expected: 4 });
        assert_eq!(code(plan(&FrameSettings { every: 0.001, ..EVERY }, 3600.0, 25.0)), "frames_too_many");

        let count = FrameSettings { pick: Pick::Count, count: 4, ..EVERY };
        assert_eq!(plan(&count, 8.0, 25.0).unwrap(), Plan::At(vec![1.0, 3.0, 5.0, 7.0]));
        assert_eq!(code(plan(&count, 0.0, 25.0)), "frames_length");

        let range = FrameSettings { pick: Pick::Range, start: 1.0, end: 3.0, ..EVERY };
        let all = Plan::Stream { start: 1.0, length: 2.0, filter: None, expected: 50 };
        assert_eq!(plan(&range, 10.0, 25.0).unwrap(), all);
        // To the end, and an end past the end is the end.
        let to_end = Plan::Stream { start: 1.0, length: 0.0, filter: None, expected: 25 };
        assert_eq!(plan(&FrameSettings { end: 0.0, ..range }, 2.0, 25.0).unwrap(), to_end);
        let past = plan(&FrameSettings { end: 60.0, ..range }, 2.0, 25.0).unwrap();
        assert_eq!(past, Plan::Stream { start: 1.0, length: 59.0, filter: None, expected: 25 });
        assert_eq!(code(plan(&FrameSettings { start: 5.0, ..range }, 10.0, 25.0)), "media_trim");
        assert_eq!(code(plan(&FrameSettings { start: 10.0, end: 0.0, ..range }, 10.0, 25.0)), "media_trim");
        assert_eq!(code(plan(&FrameSettings { end: 3600.0, ..range }, 7200.0, 60.0)), "frames_too_many");
    }

    #[test]
    fn names_sort_in_order() {
        assert_eq!(frame_name("clip", 7, 12, Still::Png), "clip 0007.png");
        assert_eq!(frame_name("clip", 7, 0, Still::Jpg), "clip 0007.jpg");
        assert_eq!(frame_name("a b", 12, 10_000, Still::Png), "a b 00012.png");
    }

    #[test]
    fn reads_pam() {
        let mut bytes = b"P7\nWIDTH 2\nHEIGHT 1\nDEPTH 3\nMAXVAL 255\nTUPLTYPE RGB\nENDHDR\n".to_vec();
        bytes.extend([1, 2, 3, 4, 5, 6]);
        let twice = [bytes.clone(), bytes.clone()].concat();
        let mut from = &twice[..];
        for _ in 0..2 {
            let picture = read_pam(&mut from).unwrap().unwrap();
            assert_eq!((picture.dimensions(), picture.get_pixel(1, 0)), ((2, 1), &Rgb([4, 5, 6])));
        }
        assert!(read_pam(&mut from).unwrap().is_none());
        assert!(read_pam(&mut &bytes[..bytes.len() - 1]).is_err());
        assert!(read_pam(&mut &b"P6\n"[..]).is_err());
    }

    #[test]
    fn fits_pictures_into_the_video() {
        let wide = DynamicImage::ImageRgb8(RgbImage::from_pixel(400, 100, Rgb([255, 255, 255])));
        let contained = place(&wide, 200, 200, Fit::Contain);
        assert_eq!(contained.dimensions(), (200, 200));
        // 200x50 in the middle: bars above and below.
        assert_eq!(contained.get_pixel(100, 10), &Rgb([0, 0, 0]));
        assert_eq!(contained.get_pixel(100, 100), &Rgb([255, 255, 255]));
        let covered = place(&wide, 200, 200, Fit::Cover);
        assert_eq!(covered.get_pixel(100, 10), &Rgb([255, 255, 255]));
    }

    fn info(path: &Path) -> Info {
        Info::of(path).unwrap()
    }

    fn files(folder: &Path) -> Vec<String> {
        let mut names: Vec<_> =
            fs::read_dir(folder).unwrap().map(|e| e.unwrap().file_name().into_string().unwrap()).collect();
        names.sort();
        names
    }

    #[test]
    fn takes_pictures_out_of_a_video() {
        let t = TempDir::new();
        let source = talkie(t.path(), "clip.mp4", 4);
        let none = &|_: Option<f64>| Ok(());
        let every = export_frames(&source, &info(&source), &EVERY, none).unwrap();
        // ffmpeg takes them at 0, 1, 2 and 3 seconds.
        assert_eq!(every, t.path().join("clip (frames)"));
        assert_eq!(files(&every), ["clip 0001.png", "clip 0002.png", "clip 0003.png", "clip 0004.png"]);
        let picture = image::open(every.join("clip 0001.png")).unwrap();
        assert_eq!((picture.width(), picture.height()), (640, 360));

        let count = FrameSettings { pick: Pick::Count, count: 3, to: Still::Jpg, ..EVERY };
        let counted = export_frames(&source, &info(&source), &count, none).unwrap();
        assert_eq!(counted, t.path().join("clip (frames) (2)"));
        assert_eq!(files(&counted), ["clip 0001.jpg", "clip 0002.jpg", "clip 0003.jpg"]);
        assert_eq!(
            image::ImageReader::open(counted.join("clip 0003.jpg"))
                .unwrap()
                .with_guessed_format()
                .unwrap()
                .format(),
            Some(image::ImageFormat::Jpeg)
        );

        // 25 fps from 1 to 1.4 seconds.
        let range = FrameSettings { pick: Pick::Range, start: 1.0, end: 1.4, ..EVERY };
        let ranged = export_frames(&source, &info(&source), &range, none).unwrap();
        assert_eq!(files(&ranged).len(), 10);
    }

    #[test]
    fn leaves_nothing_when_it_fails() {
        let t = TempDir::new();
        let source = t.path().join("a.mkv");
        film(&source, (64, 64), 5, 2);
        let range = FrameSettings { pick: Pick::Range, start: 5.0, ..EVERY };
        assert_eq!(code(export_frames(&source, &info(&source), &range, &|_| Ok(()))), "media_trim");
        let sound = t.path().join("a.wav");
        tone(&sound, 1);
        assert_eq!(code(export_frames(&sound, &info(&sound), &EVERY, &|_| Ok(()))), "media_no_video");
        let stopped = export_frames(&source, &info(&source), &EVERY, &|_| Err(Cancelled));
        assert!(matches!(stopped, Err(Stop::Cancelled)));
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 2);
    }

    fn pictures(dir: &Path) -> Vec<Slide> {
        let colours = [Rgb([200, 30, 30]), Rgb([30, 200, 30]), Rgb([30, 30, 200])];
        colours
            .iter()
            .enumerate()
            .map(|(i, colour)| {
                let path = dir.join(format!("{i}.png"));
                RgbImage::from_pixel(300 + 100 * i as u32, 200, *colour).save(&path).unwrap();
                Slide { path, format: "png".into() }
            })
            .collect()
    }

    #[test]
    fn makes_a_slideshow() {
        let t = TempDir::new();
        let mut slides = pictures(t.path());
        slides.insert(1, Slide { path: t.file("bad.png", "not a picture"), format: "png".into() });
        let sound = t.path().join("song.wav");
        tone(&sound, 10);
        let settings =
            ShowSettings { seconds: 1.5, width: 320, height: 240, fit: Fit::Contain, to: Film::Mp4 };
        let target = t.path().join("show.mp4");
        let skipped = slideshow(&slides, Some(&sound), &target, &settings, &|_| Ok(())).unwrap();
        assert_eq!(skipped.iter().map(|(name, _)| name.as_str()).collect::<Vec<_>>(), ["bad.png"]);
        let (made, said) = (info(&target), about(&target));
        assert_eq!(made.video.unwrap().codec, "h264");
        assert_eq!(made.audio.unwrap().codec, "aac");
        // Three pictures of 1.5 seconds; the sound is cut to that.
        assert!((made.duration - 4.5).abs() < 0.15, "{said}");
        assert!(said.contains("320x240") && said.contains("25 fps"), "{said}");

        let webm = t.path().join("show.webm");
        let settings = ShowSettings { to: Film::Webm, fit: Fit::Cover, seconds: 1.0, ..settings };
        slideshow(&slides, None, &webm, &settings, &|_| Ok(())).unwrap();
        let made = info(&webm);
        assert_eq!((made.video.unwrap().codec.as_str(), made.audio), ("vp9", None));
        assert!((made.duration - 3.0).abs() < 0.15, "{}", about(&webm));
    }

    #[test]
    fn a_slideshow_needs_pictures_and_sound() {
        let t = TempDir::new();
        let target = t.path().join("show.mp4");
        let settings =
            ShowSettings { seconds: 1.0, width: 320, height: 240, fit: Fit::Contain, to: Film::Mp4 };
        let bad = [Slide { path: t.file("bad.png", "x"), format: "png".into() }];
        assert_eq!(code(slideshow(&bad, None, &target, &settings, &|_| Ok(()))), "unreadable");
        let silent = t.path().join("silent.mkv");
        film(&silent, (64, 64), 5, 1);
        let slides = pictures(t.path());
        assert_eq!(
            code(slideshow(&slides, Some(&silent), &target, &settings, &|_| Ok(()))),
            "media_no_audio"
        );
        let odd = ShowSettings { width: 321, ..settings };
        assert_eq!(code(slideshow(&slides, None, &target, &odd, &|_| Ok(()))), "failed");
        let stopped = slideshow(&slides, None, &target, &settings, &|_| Err(Cancelled));
        assert!(matches!(stopped, Err(Stop::Cancelled)));
    }
}
