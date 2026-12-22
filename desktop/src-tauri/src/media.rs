//! Audio and video, with the ffmpeg program that ships next to the app (desktop/ffmpeg/build.sh).
//! It runs as a process of its own, so a crash in it does not take the app down.

use crate::{installed, jobs::Cancelled, outputs::Stop, picture::Level};
use serde::Deserialize;
use std::{
    env,
    ffi::OsString,
    fs::File,
    io::{BufRead, BufReader, Read},
    path::{Path, PathBuf},
    process::{ChildStdin, Command, Stdio},
    sync::mpsc::{self, RecvTimeoutError},
    thread,
    time::Duration,
};

#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Target {
    M4a,
    Mp3,
    Opus,
    Ogg,
    Flac,
    Wav,
    Mp4,
    Mkv,
    Mov,
    Webm,
    /// Animated, without sound.
    Gif,
}

impl Target {
    pub fn extension(self) -> &'static str {
        match self {
            Self::M4a => "m4a",
            Self::Mp3 => "mp3",
            Self::Opus => "opus",
            Self::Ogg => "ogg",
            Self::Flac => "flac",
            Self::Wav => "wav",
            Self::Mp4 => "mp4",
            Self::Mkv => "mkv",
            Self::Mov => "mov",
            Self::Webm => "webm",
            Self::Gif => "gif",
        }
    }

    /// The codec inside, as ffmpeg calls it.
    pub fn codec(self) -> &'static str {
        match self {
            Self::M4a => "aac",
            Self::Mp3 => "mp3",
            Self::Opus => "opus",
            Self::Ogg => "vorbis",
            Self::Flac => "flac",
            Self::Wav => "pcm_s16le",
            Self::Mp4 | Self::Mkv | Self::Mov => "h264",
            Self::Webm => "vp9",
            Self::Gif => "gif",
        }
    }

    /// Whether it has pictures.
    pub fn is_video(self) -> bool {
        matches!(self, Self::Mp4 | Self::Mkv | Self::Mov | Self::Webm | Self::Gif)
    }
}

#[derive(Clone, Copy, Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Settings {
    pub to: Target,
    pub level: Level,
    /// Only used at Low.
    pub mono: bool,
    /// In seconds; an `end` of 0 is the end of the file.
    pub start: f64,
    pub end: f64,
}

impl Settings {
    pub fn trims(&self) -> bool {
        self.start > 0.0 || self.end > 0.0
    }

    /// How long the result should be, or 0 if the length of the file is not known.
    fn length(&self, whole: f64) -> f64 {
        match (self.end > 0.0, whole > 0.0) {
            (true, true) => self.end.min(whole) - self.start,
            (true, false) => self.end - self.start,
            (false, true) => whole - self.start,
            (false, false) => 0.0,
        }
    }
}

/// What ffmpeg says about a file.
#[derive(Debug, Default, PartialEq)]
pub struct Info {
    /// In seconds; 0 if it is not known.
    pub duration: f64,
    /// Whether `duration` comes from the file, not from a guess.
    exact: bool,
    pub video: Option<Video>,
    pub audio: Option<Audio>,
}

#[derive(Debug, Default, PartialEq)]
pub struct Video {
    pub codec: String,
    pub(crate) fps: f64,
}

#[derive(Debug, Default, PartialEq)]
pub struct Audio {
    pub codec: String,
    rate: u32,
}

impl Info {
    pub fn of(path: &Path) -> Result<Self, Stop> {
        File::open(path)?; // a clear reason if it is gone or not allowed
        let said = command()?.arg("-i").arg(url(path)).output()?;
        Self::parse(&String::from_utf8_lossy(&said.stderr)).ok_or(Stop::code("media_unreadable"))
    }

    /// Reads lines such as "Stream #0:0(und): Video: h264 (High), yuv420p, 1280x720, 30 fps".
    fn parse(text: &str) -> Option<Self> {
        let mut info = Self { exact: !text.contains("Estimating duration from bitrate"), ..Self::default() };
        for line in text.lines().map(str::trim_start) {
            if let Some(rest) = line.strip_prefix("Duration: ") {
                info.duration = seconds(rest.split(',').next()?).unwrap_or(0.0);
            }
            if !line.starts_with("Stream #") {
                continue;
            }
            if let Some((_, video)) = line.split_once(": Video: ") {
                // The cover of a song is a "video" of one picture.
                if info.video.is_none() && !video.contains("(attached pic)") {
                    info.video = Some(Video { codec: codec(video), fps: number(video, " fps") });
                }
            } else if let Some((_, audio)) = line.split_once(": Audio: ") {
                if info.audio.is_none() {
                    info.audio = Some(Audio { codec: codec(audio), rate: number(audio, " Hz") as u32 });
                }
            }
        }
        (info.video.is_some() || info.audio.is_some()).then_some(info)
    }
}

/// The texts in a file that are not its content.
#[derive(Debug, Default, PartialEq)]
pub struct Tags {
    pub texts: Vec<(String, String)>,
    /// Cover art.
    pub pictures: bool,
    pub chapters: usize,
}

pub fn tags(path: &Path) -> Result<Tags, Stop> {
    File::open(path)?;
    let said = command()?.arg("-i").arg(url(path)).output()?;
    let said = String::from_utf8_lossy(&said.stderr);
    Info::parse(&said).ok_or(Stop::code("media_unreadable"))?;
    Ok(Tags::parse(&said))
}

impl Tags {
    /// Lines such as "    title           : My song" that follow "  Metadata:".
    fn parse(text: &str) -> Self {
        let mut tags = Self::default();
        // Chapters and covers have texts too, but those are not worth showing.
        let (mut own, mut texts) = (true, false);
        for line in text.lines().map(str::trim_start) {
            if line.starts_with("Metadata:") {
                texts = own;
            } else if line.starts_with("Stream #") {
                let cover = line.contains("(attached pic)");
                tags.pictures |= cover;
                (own, texts) = (!cover, false);
            } else if line.starts_with("Chapter #") {
                tags.chapters += 1;
                (own, texts) = (false, false);
            } else if ["Duration:", "Chapters:", "Side data:", "Program "].iter().any(|s| line.starts_with(s))
            {
                texts = false;
            } else if let Some((name, value)) = line.split_once(": ").filter(|_| texts) {
                if !name.is_empty() {
                    tags.texts.push((name.trim_end().into(), value.into()));
                } else if let Some((_, text)) = tags.texts.last_mut() {
                    // The next line of the same text.
                    *text = format!("{text}\n{value}");
                }
            }
        }
        tags
    }
}

/// "00:01:02.50" as seconds.
fn seconds(time: &str) -> Option<f64> {
    time.trim().split(':').try_fold(0.0, |sum, part| Some(sum * 60.0 + part.parse::<f64>().ok()?))
}

fn codec(stream: &str) -> String {
    stream.chars().take_while(|c| c.is_ascii_alphanumeric() || *c == '_').collect()
}

/// The number before `unit` in a list such as "aac (LC), 44100 Hz, stereo"; 0 if there is none.
fn number(stream: &str, unit: &str) -> f64 {
    stream.split(", ").find_map(|part| part.strip_suffix(unit)?.parse().ok()).unwrap_or(0.0)
}

/// The ffmpeg that comes with FileKit.
fn bundled() -> Option<PathBuf> {
    let app = env::current_exe().ok()?;
    let name = format!("filekit-ffmpeg{}", env::consts::EXE_SUFFIX);
    // It is next to the app; tests run some folders deeper, depending on the version of Cargo.
    let folders = app.ancestors().skip(1).take(if cfg!(test) { 6 } else { 1 });
    folders.map(|dir| dir.join(&name)).find(|p| p.is_file())
}

/// For Settings: FileKit's own ffmpeg, and one installed on the computer.
pub fn engine() -> installed::Engine {
    installed::Engine { bundled: bundled().is_some(), installed: installed::find("ffmpeg") }
}

/// FileKit's own ffmpeg, or else an installed one, which may lack some of the encoders. Tests use
/// only the bundled one, so that a missing sidecar is not hidden.
fn program() -> Result<PathBuf, Stop> {
    let theirs = || if cfg!(test) { None } else { installed::find("ffmpeg") };
    bundled().or_else(theirs).ok_or(Stop::code("media_engine"))
}

/// The first picture of a HEIC or AVIF file as PAM (no zlib needed), upright and with its tiles put together. The
/// `image` crate reads neither, and the bundled ffmpeg does (AVIF with dav1d).
pub fn still(path: &Path) -> Result<Vec<u8>, String> {
    let mut command = command().map_err(|_| "no ffmpeg".to_string())?;
    // Without -map ffmpeg (8.1 or newer) takes the whole picture of a phone photo, which is a grid
    // of tiles, and puts the tiles together; a plain picture is its only stream.
    command.args(["-v", "error", "-i"]).arg(url(path));
    command.args(["-frames:v", "1", "-pix_fmt", "rgba", "-c:v", "pam", "-f", "image2pipe", "pipe:1"]);
    let said = command.stderr(Stdio::piped()).stdout(Stdio::piped()).output().map_err(|e| e.to_string())?;
    match said.status.success() && !said.stdout.is_empty() {
        true => Ok(said.stdout),
        false => Err(String::from_utf8_lossy(&said.stderr).trim().to_string()),
    }
}

pub(crate) fn command() -> Result<Command, Stop> {
    let mut command = Command::new(program()?);
    command.args(["-hide_banner", "-nostdin"]).stdin(Stdio::null());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x0800_0000); // CREATE_NO_WINDOW: no console pops up
    }
    Ok(command)
}

/// With "file:" in front, no name is taken for an option or another protocol.
pub(crate) fn url(path: &Path) -> OsString {
    let mut url = OsString::from("file:");
    url.push(path);
    url
}

fn by_level<T>(level: Level, high: T, medium: T, low: T) -> T {
    match level {
        Level::High => high,
        Level::Medium => medium,
        Level::Low => low,
    }
}

/// The size and frame rate of a GIF. It has no real compression, so it is small and slow.
fn gif_filter(level: Level) -> String {
    let (width, fps) = by_level(level, (640, 15), (480, 12), (320, 8));
    format!("fps={fps},scale='min({width},iw)':-2:flags=lanczos")
}

/// The ffmpeg options for the presets in spec/COMPRESSION.md, for everything but GIF. `from_video`:
/// only the sound of a video is wanted.
fn options(info: &Info, settings: &Settings, from_video: bool) -> Vec<String> {
    let low = settings.level == Level::Low;
    let mut args: Vec<String> = Vec::new();
    let mut add = |more: &[&str]| args.extend(more.iter().map(|s| s.to_string()));
    let source = info.audio.as_ref();

    if settings.to.is_video() {
        // The shorter side is limited, so an upright video gets the same quality. H.264 in 4:2:0
        // needs even sides.
        let side = by_level(settings.level, 1080, 720, 480);
        let scale = |own| format!("max(2,trunc({own}*min(1,{side}/min(iw,ih))/2)*2)");
        let mut filter = format!("scale=w='{}':h='{}'", scale("iw"), scale("ih"));
        if low && info.video.as_ref().is_some_and(|v| v.fps > 30.0) {
            filter.push_str(",fps=30");
        }
        add(&["-map", "0:V:0", "-map", "0:a:0?", "-vf", &filter, "-pix_fmt", "yuv420p"]);
        if settings.to == Target::Webm {
            // "-b:v 0" makes the quality constant; "-cpu-used 4" is several times as fast as the
            // default for a slightly larger file.
            add(&["-c:v", "libvpx-vp9", "-crf", by_level(settings.level, "30", "35", "40")]);
            add(&["-b:v", "0", "-cpu-used", "4", "-row-mt", "1"]);
            add(&["-c:a", "opus", "-strict", "-2", "-ar", "48000"]);
            add(&["-b:a", by_level(settings.level, "160k", "96k", "48k")]);
        } else {
            add(&["-c:v", "libx264", "-crf", by_level(settings.level, "20", "26", "32")]);
            add(&["-c:a", "aac", "-b:a", by_level(settings.level, "160k", "128k", "64k")]);
        }
        // Phones write the place a video was taken into it.
        add(&["-map_metadata", "-1"]);
        match settings.to {
            Target::Webm => add(&["-f", "webm"]),
            Target::Mkv => add(&["-f", "matroska"]),
            _ => add(&["-movflags", "+faststart", "-f", settings.to.extension()]),
        }
        return args;
    }

    add(&["-map", "0:a:0"]);
    if from_video {
        add(&["-map_metadata", "-1"]);
    }
    // At High the sound of a video stays as it is if it is AAC already.
    let copy = from_video && settings.level == Level::High && !settings.trims();
    let bitrate = by_level(settings.level, "256k", "128k", "64k");
    match settings.to {
        Target::M4a if copy && source.is_some_and(|a| a.codec == "aac") => add(&["-c:a", "copy"]),
        Target::M4a => add(&["-c:a", "aac", "-b:a", bitrate]),
        Target::Mp3 => add(&["-c:a", "libmp3lame", "-b:a", bitrate]),
        // ffmpeg's own Opus and Vorbis encoders have to be allowed with "-strict -2".
        Target::Opus => add(&[
            "-c:a",
            "opus",
            "-strict",
            "-2",
            "-ar",
            "48000",
            "-b:a",
            by_level(settings.level, "160k", "96k", "48k"),
        ]),
        Target::Ogg => add(&["-c:a", "vorbis", "-strict", "-2", "-ac", "2", "-b:a", bitrate]),
        Target::Flac => add(&["-c:a", "flac"]),
        _ => add(&["-c:a", "pcm_s16le"]),
    }
    let slower = matches!(settings.to, Target::M4a | Target::Mp3 | Target::Ogg);
    if low && slower && source.is_some_and(|a| a.rate > 32_000) {
        add(&["-ar", "32000"]);
    }
    // The Vorbis encoder only makes stereo.
    if low && settings.mono && matches!(settings.to, Target::M4a | Target::Mp3 | Target::Opus) {
        add(&["-ac", "1"]);
    }
    let format = if settings.to == Target::M4a { "ipod" } else { settings.to.extension() };
    if settings.to == Target::M4a {
        add(&["-movflags", "+faststart"]);
    }
    add(&["-f", format]);
    args
}

/// Whether the whole file was read. A damaged file can end early without an error.
#[derive(Debug, PartialEq)]
pub enum Made {
    Whole,
    CutShort,
}

/// Writes `source` as `target`, which may exist. `tick` gets the progress from 0 to 1, or None
/// when nothing new is known, and can stop the work. `workspace` is a folder for other files.
pub fn convert(
    source: &Path,
    target: &Path,
    info: &Info,
    settings: &Settings,
    from_video: bool,
    workspace: &Path,
    tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
) -> Result<Made, Stop> {
    let video = settings.to.is_video();
    if video && info.video.is_none() {
        return Err(Stop::code("media_no_video"));
    }
    if !video && info.audio.is_none() {
        return Err(Stop::code("media_no_audio"));
    }
    let length = settings.length(info.duration);
    if settings.trims() && (length <= 0.0 || info.duration > 0.0 && settings.start >= info.duration) {
        return Err(Stop::code("media_trim"));
    }
    let input = || -> Result<Command, Stop> {
        let mut command = command()?;
        command.args(["-y", "-v", "error", "-nostats", "-progress", "pipe:1"]);
        if settings.start > 0.0 {
            command.args(["-ss", &settings.start.to_string()]);
        }
        if settings.end > 0.0 {
            command.args(["-t", &(settings.end - settings.start).to_string()]);
        }
        command.arg("-i").arg(url(source));
        Ok(command)
    };
    let mut command = input()?;
    if settings.to == Target::Gif {
        // First the 256 colours that fit the whole clip, then the pictures. Doing both at once
        // would keep every picture in memory.
        let (palette, filter) = (workspace.join("palette"), gif_filter(settings.level));
        command.args(["-map", "0:V:0", "-vf", &format!("{filter},palettegen=stats_mode=diff")]);
        command.args(["-pix_fmt", "bgra", "-f", "rawvideo"]).arg(url(&palette));
        run(command, 0.0, tick)?;
        if std::fs::metadata(&palette)?.len() == 0 {
            return Err(Stop::code("media_unreadable"));
        }
        command = input()?;
        command.args(["-f", "rawvideo", "-pixel_format", "bgra", "-video_size", "16x16", "-i"]);
        command.arg(url(&palette)).arg("-filter_complex");
        command.arg(format!("[0:V:0]{filter}[x];[x][1:v]paletteuse=dither=bayer:bayer_scale=4[v]"));
        command.args(["-map", "[v]", "-map_metadata", "-1", "-loop", "0", "-f", "gif"]);
    } else {
        command.args(options(info, settings, from_video));
    }
    command.arg(url(target));
    let (time, frames) = run(command, length, tick)?;

    let empty = if video { frames == 0 } else { time <= 0.0 };
    if empty {
        return Err(Stop::code("media_unreadable"));
    }
    // The sound of a video may well be shorter than its pictures.
    let short = length - time > 1.0 + length * 0.05;
    Ok(if short && info.exact && !from_video { Made::CutShort } else { Made::Whole })
}

/// Copies the sound, pictures and subtitles as they are into a new file of the kind `format`,
/// without tags, cover art and chapters.
pub fn copy_without_tags(
    source: &Path,
    target: &Path,
    format: &str,
    video: bool,
    tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
) -> Result<Made, Stop> {
    let info = Info::of(source)?;
    if !video && info.audio.is_none() {
        return Err(Stop::code("media_no_audio"));
    }
    let mut command = command()?;
    command.args(["-y", "-v", "error", "-nostats", "-progress", "pipe:1", "-i"]).arg(url(source));
    let wanted: &[&str] = if video { &["0:V?", "0:a?", "0:s?"] } else { &["0:a"] };
    wanted.iter().for_each(|streams| {
        command.args(["-map", streams]);
    });
    command.args(["-c", "copy", "-map_metadata", "-1", "-map_chapters", "-1", "-fflags", "+bitexact"]);
    if matches!(format, "ipod" | "mp4" | "mov" | "3gp") {
        command.args(["-movflags", "+faststart"]);
    }
    command.args(["-f", format]).arg(url(target));
    let (time, frames) = run(command, info.duration, tick)?;
    if time <= 0.0 && frames == 0 {
        return Err(Stop::code("media_unreadable"));
    }
    let short = info.duration - time > 1.0 + info.duration * 0.05;
    Ok(if short && info.exact { Made::CutShort } else { Made::Whole })
}

/// Runs ffmpeg to its end. Returns how many seconds and pictures it wrote.
fn run(
    command: Command,
    length: f64,
    tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
) -> Result<(f64, u64), Stop> {
    run_fed(command, length, tick, |_| ()).map(|(time, frames, ())| (time, frames))
}

/// Like `run`; `feed` gets what ffmpeg reads, if the command takes it from a pipe, and runs at the
/// same time. Its pipe breaks when ffmpeg stops or the job is cancelled.
pub(crate) fn run_fed<T: Send>(
    mut command: Command,
    length: f64,
    tick: &dyn Fn(Option<f64>) -> Result<(), Cancelled>,
    feed: impl FnOnce(Option<ChildStdin>) -> T + Send,
) -> Result<(f64, u64, T), Stop> {
    let mut child = command.stdout(Stdio::piped()).stderr(Stdio::piped()).spawn()?;
    let (stdin, stdout, stderr) = (child.stdin.take(), child.stdout.take(), child.stderr.take());
    let (send, lines) = mpsc::channel();
    // Both are read all the time, or ffmpeg would wait once a pipe is full.
    thread::spawn(move || {
        for line in BufReader::new(stdout.expect("a pipe")).lines().map_while(Result::ok) {
            if send.send(line).is_err() {
                break;
            }
        }
    });
    let said = thread::spawn(move || last_words(stderr.expect("a pipe")));

    let (time, frames, stopped, fed) = thread::scope(|scope| {
        let fed = scope.spawn(move || feed(stdin));
        let (mut time, mut frames) = (0.0_f64, 0);
        let stopped = loop {
            let mut progress = None;
            match lines.recv_timeout(Duration::from_millis(100)) {
                Ok(line) => {
                    if let Some(n) = line.strip_prefix("frame=") {
                        frames = n.trim().parse().unwrap_or(frames);
                    } else if let Some(us) = line.strip_prefix("out_time_us=") {
                        time = us.trim().parse::<f64>().map_or(time, |us| time.max(us / 1e6));
                        progress = (length > 0.0).then(|| (time / length).clamp(0.0, 1.0));
                    }
                }
                Err(RecvTimeoutError::Timeout) => {}
                Err(RecvTimeoutError::Disconnected) => break None,
            }
            if let Err(cancelled) = tick(progress) {
                break Some(cancelled);
            }
        };
        if stopped.is_some() {
            let _ = child.kill();
        }
        (time, frames, stopped, fed.join())
    });
    let status = child.wait()?;
    let said = said.join().unwrap_or_default();
    if let Some(cancelled) = stopped {
        return Err(cancelled.into());
    }
    let fed = fed.map_err(|_| Stop::Problem("failed", "internal error".into()))?;
    if !status.success() {
        return Err(problem(&said));
    }
    Ok((time, frames, fed))
}

/// The end of what ffmpeg says; a damaged file can make it say a lot.
pub(crate) fn last_words(mut from: impl Read) -> String {
    let (mut kept, mut buffer) = (Vec::new(), [0; 4096]);
    while let Ok(n @ 1..) = from.read(&mut buffer) {
        kept.extend_from_slice(&buffer[..n]);
        kept.drain(..kept.len().saturating_sub(4096));
    }
    String::from_utf8_lossy(&kept).into_owned()
}

pub(crate) fn problem(said: &str) -> Stop {
    let has = |words: &[&str]| words.iter().any(|w| said.contains(w));
    if has(&["No space left on device"]) {
        Stop::code("disk_full")
    } else if has(&["no decoder found", "Decoder not found", "Error while opening decoder"]) {
        Stop::code("media_unsupported")
    } else if has(&["Invalid data found", "Nothing was written"]) {
        Stop::code("media_unreadable")
    } else {
        let line = said.lines().rev().find(|l| !l.trim().is_empty()).unwrap_or("ffmpeg stopped");
        Stop::Problem("failed", line.trim().into())
    }
}

#[cfg(test)]
pub mod testing {
    use super::*;
    use std::{f64::consts::TAU, fs, io::Write};

    /// A WAV file with a tone, 44.1 kHz stereo.
    pub fn tone(path: &Path, seconds: u32) {
        let frames = seconds * 44_100;
        let size = frames * 4;
        let mut wav = Vec::new();
        wav.extend_from_slice(b"RIFF");
        wav.extend_from_slice(&(size + 36).to_le_bytes());
        wav.extend_from_slice(b"WAVEfmt ");
        wav.extend_from_slice(&16_u32.to_le_bytes());
        for n in [1_u16, 2] {
            wav.extend_from_slice(&n.to_le_bytes());
        }
        for n in [44_100_u32, 176_400] {
            wav.extend_from_slice(&n.to_le_bytes());
        }
        for n in [4_u16, 16] {
            wav.extend_from_slice(&n.to_le_bytes());
        }
        wav.extend_from_slice(b"data");
        wav.extend_from_slice(&size.to_le_bytes());
        for i in 0..frames {
            let sample = ((f64::from(i) * 440.0 * TAU / 44_100.0).sin() * 8000.0) as i16;
            wav.extend_from_slice(&[sample, sample].map(i16::to_le_bytes).concat());
        }
        fs::write(path, wav).unwrap();
    }

    /// Pictures without sound, as raw video. ffmpeg looks at the content, so the name can be any.
    pub fn film(path: &Path, (width, height): (usize, usize), fps: usize, seconds: usize) {
        let mut file = std::io::BufWriter::new(File::create(path).unwrap());
        writeln!(file, "YUV4MPEG2 W{width} H{height} F{fps}:1 Ip A1:1 C420jpeg").unwrap();
        for frame in 0..fps * seconds {
            writeln!(file, "FRAME").unwrap();
            let luma: Vec<u8> =
                (0..width * height).map(|i| (i % width + i / width + frame * 3) as u8).collect();
            file.write_all(&luma).unwrap();
            file.write_all(&vec![128; width.div_ceil(2) * height.div_ceil(2) * 2]).unwrap();
        }
    }

    /// An MP4 with pictures and sound.
    pub fn talkie(dir: &Path, name: &str, seconds: usize) -> PathBuf {
        let (pictures, sound, path) = (dir.join("pictures.tmp"), dir.join("sound.tmp"), dir.join(name));
        film(&pictures, (640, 360), 25, seconds);
        tone(&sound, seconds as u32);
        let mut command = command().unwrap();
        command.args(["-y", "-v", "error", "-i"]).arg(&pictures).arg("-i").arg(&sound);
        command.args(["-pix_fmt", "yuv420p", "-metadata", "title=Secret", "-f", "mp4"]).arg(&path);
        let said = command.output().unwrap();
        assert!(said.status.success(), "{}", String::from_utf8_lossy(&said.stderr));
        fs::remove_file(pictures).unwrap();
        fs::remove_file(sound).unwrap();
        path
    }

    fn ffmpeg(work: impl FnOnce(&mut Command)) {
        let mut command = command().unwrap();
        command.args(["-y", "-v", "error"]);
        work(&mut command);
        let said = command.output().unwrap();
        assert!(said.status.success(), "{}", String::from_utf8_lossy(&said.stderr));
    }

    /// A tone of 2 seconds with a title.
    pub fn tagged(dir: &Path, name: &str, format: &str) -> PathBuf {
        let (sound, path) = (dir.join("tone.tmp"), dir.join(name));
        tone(&sound, 2);
        ffmpeg(|c| {
            c.arg("-i").arg(&sound).args(["-strict", "-2", "-ar", "48000", "-metadata", "title=Secret"]);
            if format == "ogg" {
                c.args(["-c:a", "vorbis"]);
            }
            c.args(["-f", format]).arg(&path);
        });
        fs::remove_file(sound).unwrap();
        path
    }

    /// The same content with the same tags in another container.
    pub fn copy(source: &Path, target: &Path, format: &str) {
        ffmpeg(|c| {
            c.arg("-i").arg(source).args(["-c", "copy", "-f", format]).arg(target);
        });
    }

    /// Whether two files look and sound the same. Players may round the length of the end.
    pub fn same_content(a: &Path, b: &Path) -> bool {
        let (a, b) = (content(a), content(b));
        a.len() == b.len()
            && a.iter().zip(&b).all(|(a, b)| {
                let common = a.len().min(b.len());
                common > a.len().max(b.len()) * 9 / 10 && a[..common] == b[..common]
            })
    }

    /// The pictures and the sound as they are decoded.
    fn content(path: &Path) -> Vec<Vec<u8>> {
        const WAV_HEADER: usize = 44;
        let raw = path.with_extension("raw.tmp");
        let info = Info::of(path).unwrap();
        let decode = |map: &str, codec: &str, format: &str, skip: usize| {
            let options = ["-map", map, "-c", codec, "-map_metadata", "-1", "-fflags", "+bitexact"];
            ffmpeg(|c| {
                c.arg("-i").arg(path).args(options).args(["-f", format]).arg(&raw);
            });
            let bytes = fs::read(&raw).unwrap();
            fs::remove_file(&raw).unwrap();
            bytes[skip..].to_vec()
        };
        let pictures = info.video.is_some().then(|| decode("0:V:0", "rawvideo", "rawvideo", 0));
        let sound = info.audio.is_some().then(|| decode("0:a:0", "pcm_s16le", "wav", WAV_HEADER));
        pictures.into_iter().chain(sound).collect()
    }

    /// Everything ffmpeg says about a file.
    pub fn about(path: &Path) -> String {
        let said = command().unwrap().arg("-i").arg(url(path)).output().unwrap();
        String::from_utf8_lossy(&said.stderr).into_owned()
    }
}

#[cfg(test)]
mod tests {
    use super::{testing::*, *};
    use crate::store::testing::TempDir;

    const PLAIN: Settings =
        Settings { to: Target::Mp4, level: Level::Medium, mono: false, start: 0.0, end: 0.0 };

    fn go(source: &Path, target: &Path, settings: &Settings) -> Result<Made, Stop> {
        let info = Info::of(source)?;
        let from_video = info.video.is_some() && !settings.to.is_video();
        let workspace = target.parent().unwrap();
        convert(source, target, &info, settings, from_video, workspace, &|_| Ok(()))
    }

    fn code(result: Result<Made, Stop>) -> &'static str {
        match result {
            Err(Stop::Problem(code, _)) => code,
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn reads_what_ffmpeg_says() {
        let text = "[mp3 @ 0x1] Estimating duration from bitrate, this may be inaccurate
Input #0, mov,mp4,m4a, from 'file:a':
  Metadata:
    title           : Stream #0:0: Video: fake, 1x1
  Duration: 01:02:03.50, start: 0.000000, bitrate: 1205 kb/s
  Stream #0:0[0x1](und): Audio: aac (LC) (mp4a / 0x6134706D), 44100 Hz, stereo, fltp, 128 kb/s (default)
  Stream #0:1: Video: mjpeg (Baseline), yuvj420p(pc), 500x500, 90k tbr, 90k tbn (attached pic)
  Stream #0:2(und): Video: h264 (High), yuv420p(tv, bt709), 1280x720 [SAR 1:1 DAR 16:9], 29.97 fps, 30 tbr";
        let info = Info::parse(text).unwrap();
        assert_eq!((info.duration, info.exact), (3723.5, false));
        assert_eq!(info.video, Some(Video { codec: "h264".into(), fps: 29.97 }));
        assert_eq!(info.audio, Some(Audio { codec: "aac".into(), rate: 44_100 }));
        assert_eq!(Info::parse("a: Invalid data found when processing input"), None);
    }

    #[test]
    fn makes_every_audio_format() {
        let t = TempDir::new();
        let source = t.path().join(if cfg!(windows) { "-tone 100%d.wav" } else { "-tone: 100%d.wav" });
        tone(&source, 3);
        for to in [Target::M4a, Target::Mp3, Target::Opus, Target::Ogg, Target::Flac, Target::Wav] {
            for level in [Level::High, Level::Medium, Level::Low] {
                let target = t.path().join("out");
                let made = go(&source, &target, &Settings { to, level, mono: true, ..PLAIN });
                assert_eq!(made.unwrap(), Made::Whole, "{to:?}");
                let info = Info::of(&target).unwrap();
                assert_eq!(info.audio.as_ref().unwrap().codec, to.codec());
                assert!((info.duration - 3.0).abs() < 0.2, "{to:?} {info:?}");
                let mono = about(&target).contains(" Hz, mono");
                let can_be = matches!(to, Target::M4a | Target::Mp3 | Target::Opus);
                assert_eq!(mono, can_be && level == Level::Low, "{to:?} {level:?}");
                let slower = matches!(to, Target::M4a | Target::Mp3 | Target::Ogg) && level == Level::Low;
                let rate = if to == Target::Opus {
                    48_000
                } else if slower {
                    32_000
                } else {
                    44_100
                };
                assert_eq!(info.audio.unwrap().rate, rate, "{to:?} {level:?}");
            }
        }
    }

    #[test]
    fn limits_the_shorter_side_and_the_frame_rate() {
        let t = TempDir::new();
        let (source, target) = (t.path().join("a.mkv"), t.path().join("out.mp4"));
        film(&source, (600, 1201), 50, 1);
        go(&source, &target, &Settings { level: Level::Low, ..PLAIN }).unwrap();
        assert!(about(&target).contains("480x960"), "{}", about(&target));
        assert_eq!(Info::of(&target).unwrap().video, Some(Video { codec: "h264".into(), fps: 30.0 }));
        // Nothing is made larger, only even.
        go(&source, &target, &PLAIN).unwrap();
        assert!(about(&target).contains("600x1200"), "{}", about(&target));
        assert_eq!(Info::of(&target).unwrap().video.unwrap().fps, 50.0);
    }

    #[test]
    fn makes_every_video_format() {
        let t = TempDir::new();
        let source = talkie(t.path(), "a.mp4", 3);
        let target = t.path().join("out");
        for to in [Target::Mp4, Target::Mkv, Target::Mov, Target::Webm] {
            for level in [Level::High, Level::Low] {
                let made = go(&source, &target, &Settings { to, level, start: 1.0, ..PLAIN });
                assert_eq!(made.unwrap(), Made::Whole, "{to:?}");
                let (info, said) = (Info::of(&target).unwrap(), about(&target));
                assert_eq!(info.video.unwrap().codec, to.codec());
                assert_eq!(info.audio.unwrap().codec, if to == Target::Webm { "opus" } else { "aac" });
                assert!((info.duration - 2.0).abs() < 0.2, "{to:?} {said}");
                assert!(said.contains("640x360") && !said.contains("Secret"), "{said}");
            }
        }
        for (level, size) in [(Level::High, "640x360"), (Level::Medium, "480x270"), (Level::Low, "320x180")] {
            go(&source, &target, &Settings { to: Target::Gif, level, end: 2.0, ..PLAIN }).unwrap();
            let (info, said) = (Info::of(&target).unwrap(), about(&target));
            assert_eq!((info.video.unwrap().codec.as_str(), info.audio), ("gif", None));
            assert!(said.contains(size), "{said}");
        }
        let sound = t.path().join("a.wav");
        tone(&sound, 1);
        assert_eq!(code(go(&sound, &target, &Settings { to: Target::Gif, ..PLAIN })), "media_no_video");
    }

    #[test]
    fn trims_and_takes_the_sound() {
        let t = TempDir::new();
        let source = talkie(t.path(), "a.mp4", 6);
        assert!(about(&source).contains("Secret"));
        let target = t.path().join("out");
        go(&source, &target, &Settings { start: 1.5, end: 3.5, ..PLAIN }).unwrap();
        let info = Info::of(&target).unwrap();
        assert!((info.duration - 2.0).abs() < 0.15, "{info:?}");
        assert!(info.audio.is_some() && !about(&target).contains("Secret"));
        // Past the end is the end.
        go(&source, &target, &Settings { start: 4.0, end: 60.0, ..PLAIN }).unwrap();
        assert!((Info::of(&target).unwrap().duration - 2.0).abs() < 0.15);
        assert_eq!(code(go(&source, &target, &Settings { start: 7.0, ..PLAIN })), "media_trim");

        for level in [Level::High, Level::Low] {
            go(&source, &target, &Settings { to: Target::M4a, level, ..PLAIN }).unwrap();
            let info = Info::of(&target).unwrap();
            assert_eq!((info.audio.unwrap().codec.as_str(), info.video), ("aac", None));
            assert!((info.duration - 6.0).abs() < 0.2);
        }
    }

    #[test]
    fn says_what_is_wrong() {
        let t = TempDir::new();
        let target = t.path().join("out");
        let text = t.file("a.mp4", "not a video");
        assert_eq!(code(go(&text, &target, &PLAIN)), "media_unreadable");
        assert_eq!(code(go(&t.path().join("gone.mp4"), &target, &PLAIN)), "missing");
        let silent = t.path().join("silent.mkv");
        film(&silent, (64, 64), 5, 1);
        assert_eq!(code(go(&silent, &target, &Settings { to: Target::Mp3, ..PLAIN })), "media_no_audio");
        let sound = t.path().join("a.wav");
        tone(&sound, 4);
        assert_eq!(code(go(&sound, &target, &PLAIN)), "media_no_video");
        // Half a file: what is there is used, but not without saying so.
        let wav = std::fs::read(&sound).unwrap();
        std::fs::write(&sound, &wav[..wav.len() / 2]).unwrap();
        let info = Info { duration: 4.0, exact: true, ..Info::of(&sound).unwrap() };
        let settings = Settings { to: Target::Mp3, ..PLAIN };
        let made = convert(&sound, &target, &info, &settings, false, t.path(), &|_| Ok(()));
        assert_eq!(made.unwrap(), Made::CutShort);
    }

    #[test]
    fn stops_when_cancelled() {
        let t = TempDir::new();
        let (source, target) = (t.path().join("a.wav"), t.path().join("out"));
        tone(&source, 60);
        let info = Info::of(&source).unwrap();
        let settings = Settings { to: Target::Ogg, ..PLAIN };
        let stopped = convert(&source, &target, &info, &settings, false, t.path(), &|_| Err(Cancelled));
        assert!(matches!(stopped, Err(Stop::Cancelled)));
        std::fs::remove_file(&target).ok(); // on Windows this fails while ffmpeg still runs
        assert!(!target.exists());
    }

    #[test]
    fn keeps_the_end_of_a_long_message() {
        let said = last_words(&*[vec![b'a'; 10_000], b"the end".to_vec()].concat());
        assert!(said.len() == 4096 && said.ends_with("the end"));
        assert!(matches!(problem("x\nav_write: No space left on device\n"), Stop::Problem("disk_full", _)));
    }
}
