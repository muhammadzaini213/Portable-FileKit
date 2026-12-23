//! Looking at pictures and playing audio and video inside the window (spec/VIEWER.md).
//!
//! The window never names a path to load. It asks for a file to be opened and gets a link with a
//! random name, which works for that file only and only while it is one of the last few.

use crate::{
    formats::Registry,
    media,
    outputs::{self, Stop},
    picture,
};
use base64::prelude::*;
use serde::Serialize;
use std::{
    collections::VecDeque,
    fs::File,
    io::{self, Read, Seek, SeekFrom},
    path::{Path, PathBuf},
    sync::{Arc, Mutex, MutexGuard, PoisonError},
};
use tauri::http::{header, Response, StatusCode};

/// The scheme of the links: `viewer://localhost/<name>`, on Windows `http://viewer.localhost/<name>`.
pub const SCHEME: &str = "viewer";

/// The window may still finish loading the file before the one it shows now.
const KEPT: usize = 3;
/// A player asks for a film bit by bit; this is the most that one answer holds.
const PIECE: u64 = 4 << 20;
/// Pictures come in one piece.
const WHOLE: u64 = 512 << 20;
/// The longest side of a picture that FileKit reads for the window.
const LONGEST: u32 = 4096;
const COVER: u32 = 640;

/// The web view reads the other picture formats itself.
const CONVERTED: [&str; 3] = ["heic", "avif", "tiff"];

#[derive(Clone)]
enum Source {
    File(PathBuf),
    Bytes(Arc<Vec<u8>>),
}

struct Link {
    name: String,
    mime: &'static str,
    source: Source,
}

#[derive(Default)]
pub struct Links(Mutex<VecDeque<Link>>);

#[derive(Serialize)]
pub struct View {
    pub kind: &'static str,
    pub link: String,
    pub mime: &'static str,
    pub size: u64,
    /// WebKitGTK plays nothing from a scheme of the app: the window has to fetch the file in
    /// pieces of this size and play it from memory. 0 where it plays from the link.
    pub pieces: u64,
}

#[derive(Default, Serialize)]
pub struct Song {
    pub title: Option<String>,
    pub artist: Option<String>,
    /// A data URL.
    pub cover: Option<String>,
}

fn kind_of(name: &str) -> Option<(&'static str, &'static str)> {
    let format = Registry::get().format_of(name)?;
    let kind = ["image", "audio", "video"].into_iter().find(|k| *k == format.kind)?;
    Some((kind, format.id.as_str()))
}

fn mime(name: &str, kind: &str) -> &'static str {
    let extension = name.rsplit('.').next().unwrap_or_default().to_ascii_lowercase();
    match extension.as_str() {
        "jpg" | "jpeg" => "image/jpeg",
        "png" => "image/png",
        "webp" => "image/webp",
        "gif" => "image/gif",
        "bmp" => "image/bmp",
        "ico" => "image/x-icon",
        "svg" => "image/svg+xml",
        "m4a" => "audio/mp4",
        "aac" => "audio/aac",
        "mp3" => "audio/mpeg",
        "ogg" | "oga" | "opus" => "audio/ogg",
        "flac" => "audio/flac",
        "wav" => "audio/wav",
        "mp4" | "m4v" => "video/mp4",
        "mov" => "video/quicktime",
        "webm" => "video/webm",
        "mkv" => "video/x-matroska",
        "3gp" => "video/3gpp",
        _ if kind == "image" => "image/*",
        _ => "application/octet-stream", // the player looks at the content
    }
}

impl Links {
    fn list(&self) -> MutexGuard<'_, VecDeque<Link>> {
        self.0.lock().unwrap_or_else(PoisonError::into_inner)
    }

    pub fn open(&self, path: &Path) -> Result<View, Stop> {
        let name = outputs::file_name(path);
        let (kind, format) = kind_of(&name).ok_or(Stop::code("cannot_view"))?;
        let about = File::open(path)?.metadata()?; // a clear reason if it is gone or not allowed
        if !about.is_file() {
            return Err(Stop::code("cannot_view"));
        }
        let (source, mime, size) = if CONVERTED.contains(&format) {
            let (bytes, mime) = outputs::guarded("unreadable", || Ok(readable(path, format)?))?;
            let size = bytes.len() as u64;
            (Source::Bytes(Arc::new(bytes)), mime, size)
        } else {
            (Source::File(path.to_path_buf()), mime(&name, kind), about.len())
        };
        let mut random = [0u8; 16];
        getrandom::fill(&mut random).map_err(|e| Stop::Problem("failed", e.to_string()))?;
        let link: String = random.iter().map(|b| format!("{b:02x}")).collect();
        let mut list = self.list();
        list.push_back(Link { name: link.clone(), mime, source });
        while list.len() > KEPT {
            list.pop_front();
        }
        let pieces = if cfg!(target_os = "linux") && kind != "image" { PIECE } else { 0 };
        Ok(View { kind, link, mime, size, pieces })
    }

    /// The viewer was closed: no link works any more.
    pub fn close(&self) {
        self.list().clear();
    }

    /// Answers a request for `/<name>`; `query` may be `from=<byte>` for one piece.
    pub fn answer(&self, path: &str, query: Option<&str>, range: Option<&str>) -> Response<Vec<u8>> {
        let name = path.strip_prefix('/').unwrap_or(path);
        let found = self.list().iter().find(|l| l.name == name).map(|l| (l.source.clone(), l.mime));
        let Some((source, mime)) = found else {
            return refuse(StatusCode::NOT_FOUND);
        };
        respond(&source, mime, query, range).unwrap_or_else(|_| refuse(StatusCode::NOT_FOUND))
    }
}

fn refuse(status: StatusCode) -> Response<Vec<u8>> {
    let mut response = Response::new(Vec::new());
    *response.status_mut() = status;
    response
}

fn respond(
    source: &Source,
    mime: &str,
    query: Option<&str>,
    range: Option<&str>,
) -> io::Result<Response<Vec<u8>>> {
    let size = match source {
        Source::File(path) => path.metadata()?.len(),
        Source::Bytes(bytes) => bytes.len() as u64,
    };
    let builder = Response::builder()
        .header(header::CONTENT_TYPE, mime)
        .header(header::CACHE_CONTROL, "no-store")
        // Only the pages of the app itself may read what they fetch.
        .header(header::ACCESS_CONTROL_ALLOW_ORIGIN, "tauri://localhost");
    let made = if let Some(from) = query.and_then(|q| q.strip_prefix("from=")) {
        match from.parse::<u64>() {
            Ok(from) if from <= size => builder.body(piece(source, from, PIECE.min(size - from))?),
            _ => return Ok(refuse(StatusCode::BAD_REQUEST)),
        }
    } else if let Some(range) = range {
        let Some((from, to)) = bytes_of(range, size) else {
            let mut response = refuse(StatusCode::RANGE_NOT_SATISFIABLE);
            if let Ok(value) = format!("bytes */{size}").parse() {
                response.headers_mut().insert(header::CONTENT_RANGE, value);
            }
            return Ok(response);
        };
        let to = to.min(from + PIECE - 1);
        builder
            .status(StatusCode::PARTIAL_CONTENT)
            .header(header::ACCEPT_RANGES, "bytes")
            .header(header::CONTENT_RANGE, format!("bytes {from}-{to}/{size}"))
            .body(piece(source, from, to - from + 1)?)
    } else if size > WHOLE {
        return Ok(refuse(StatusCode::PAYLOAD_TOO_LARGE));
    } else {
        builder.header(header::ACCEPT_RANGES, "bytes").body(piece(source, 0, size)?)
    };
    made.map_err(io::Error::other)
}

/// The first and last byte of "bytes=0-99", "bytes=100-" or "bytes=-100"; None if it is not one
/// range inside the file.
fn bytes_of(range: &str, size: u64) -> Option<(u64, u64)> {
    let (from, to) = range.trim().strip_prefix("bytes=")?.split_once('-')?;
    let last = size.checked_sub(1)?;
    let (from, to) = match (from.trim(), to.trim()) {
        ("", n) => (size.saturating_sub(n.parse::<u64>().ok().filter(|n| *n > 0)?), last),
        (from, "") => (from.parse().ok()?, last),
        (from, to) => (from.parse().ok()?, to.parse::<u64>().ok()?.min(last)),
    };
    (from <= to).then_some((from, to))
}

fn piece(source: &Source, from: u64, length: u64) -> io::Result<Vec<u8>> {
    match source {
        Source::File(path) => {
            let mut file = File::open(path)?;
            file.seek(SeekFrom::Start(from))?;
            let mut bytes = Vec::with_capacity(length as usize);
            file.take(length).read_to_end(&mut bytes)?;
            Ok(bytes)
        }
        Source::Bytes(bytes) => Ok(bytes[from as usize..(from + length) as usize].to_vec()),
    }
}

/// A picture that the web view does not know, as one that it does.
fn readable(path: &Path, format: &str) -> picture::Result<(Vec<u8>, &'static str)> {
    let image = picture::decode(path, format)?.image;
    let (target, mime) =
        if image.color().has_alpha() { ("webp", "image/webp") } else { ("jpg", "image/jpeg") };
    let settings = picture::Settings { quality: 92, longest_side: LONGEST, colors: 0 };
    Ok((picture::encode(&image, target, settings)?, mime))
}

/// What a song says about itself. Nothing is fine too: the window shows the file name then.
pub fn song(path: &Path) -> Song {
    let Ok(tags) = media::tags(path) else { return Song::default() };
    let text = |name: &str| {
        let found = tags.texts.iter().find(|(key, _)| key.eq_ignore_ascii_case(name));
        found.map(|(_, value)| value.trim().to_string()).filter(|value| !value.is_empty())
    };
    let cover = || {
        let image = picture::cover(path)?;
        picture::encode(&image, "jpg", picture::Settings { quality: 85, longest_side: COVER, colors: 0 })
    };
    let cover = if tags.pictures { cover().ok() } else { None };
    Song {
        title: text("title"),
        artist: text("artist"),
        cover: cover.map(|jpeg| format!("data:image/jpeg;base64,{}", BASE64_STANDARD.encode(jpeg))),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::store::testing::TempDir;
    use image::DynamicImage;

    fn get(links: &Links, name: &str, range: Option<&str>) -> (u16, Vec<u8>, String) {
        let response = links.answer(&format!("/{name}"), None, range);
        let part = response.headers().get(header::CONTENT_RANGE).map(|v| v.to_str().unwrap().to_string());
        (response.status().as_u16(), response.body().clone(), part.unwrap_or_default())
    }

    #[test]
    fn a_link_gives_its_own_file_and_nothing_else() {
        let t = TempDir::new();
        let song = t.file("song.mp3", "0123456789");
        t.file("secret.txt", "secret");
        let links = Links::default();
        let view = links.open(&song).unwrap();
        assert_eq!((view.kind, view.mime, view.size), ("audio", "audio/mpeg", 10));
        assert_eq!(view.link.len(), 32);
        assert_eq!(get(&links, &view.link, None).1, b"0123456789");

        let folder = t.path().display();
        for other in [
            String::new(),
            "secret.txt".into(),
            format!("{}/../secret.txt", view.link),
            format!("{}%2f..%2fsecret.txt", view.link),
            format!("{folder}/secret.txt"),
            format!("{folder}/song.mp3"),
            view.link[..31].into(),
        ] {
            let (status, body, _) = get(&links, &other, None);
            assert_eq!((status, body.len()), (404, 0), "{other}");
        }
        links.close();
        assert_eq!(get(&links, &view.link, None).0, 404);
    }

    #[test]
    fn only_the_last_links_work() {
        let t = TempDir::new();
        let song = t.file("song.wav", "x");
        let links = Links::default();
        let all: Vec<_> = (0..KEPT + 1).map(|_| links.open(&song).unwrap().link).collect();
        assert_eq!(get(&links, &all[0], None).0, 404);
        assert!(all[1..].iter().all(|link| get(&links, link, None).0 == 200));
    }

    #[test]
    fn what_is_not_a_picture_or_a_recording_gets_no_link() {
        let t = TempDir::new();
        let links = Links::default();
        let text = t.file("notes.txt", "x");
        std::fs::create_dir(t.path().join("folder.mp4")).unwrap();
        for path in [text, t.path().join("folder.mp4"), t.path().join("gone.png")] {
            assert!(links.open(&path).is_err(), "{path:?}");
        }
        let damaged = t.file("damaged.tiff", "not a picture");
        assert!(matches!(links.open(&damaged), Err(Stop::Problem("unreadable", _))));
    }

    #[test]
    fn a_player_gets_the_bytes_it_asks_for() {
        let t = TempDir::new();
        let film = t.file("film.mp4", "0123456789");
        let links = Links::default();
        let link = links.open(&film).unwrap().link;
        for (range, want, part) in [
            ("bytes=0-1", "01", "bytes 0-1/10"),
            ("bytes=4-", "456789", "bytes 4-9/10"),
            ("bytes=-3", "789", "bytes 7-9/10"),
            ("bytes=8-99", "89", "bytes 8-9/10"),
            ("bytes=-99", "0123456789", "bytes 0-9/10"),
        ] {
            assert_eq!(get(&links, &link, Some(range)), (206, want.into(), part.to_string()), "{range}");
        }
        for range in ["bytes=10-", "bytes=5-4", "bytes=-0", "bytes=a-b", "lines=0-1", "bytes=0-1,3-4", ""] {
            assert_eq!(get(&links, &link, Some(range)).0, 416, "{range}");
        }
        let empty = links.open(&t.file("empty.mp4", "")).unwrap().link;
        assert_eq!(get(&links, &empty, Some("bytes=0-")).0, 416);
        assert_eq!(get(&links, &empty, None).0, 200);
    }

    #[test]
    fn a_long_film_comes_in_pieces() {
        let t = TempDir::new();
        let path = t.path().join("film.mkv");
        let bytes: Vec<u8> = (0..PIECE + 1000).map(|i| (i % 251) as u8).collect();
        std::fs::write(&path, &bytes).unwrap();
        let links = Links::default();
        let link = links.open(&path).unwrap().link;
        let (status, first, part) = get(&links, &link, Some("bytes=0-"));
        assert_eq!((status, first.len() as u64), (206, PIECE));
        assert_eq!(part, format!("bytes 0-{}/{}", PIECE - 1, bytes.len()));

        let fetch = |from: u64| links.answer(&format!("/{link}"), Some(&format!("from={from}")), None);
        assert_eq!([fetch(0).into_body(), fetch(PIECE).into_body()].concat(), bytes);
        assert_eq!(fetch(bytes.len() as u64).into_body().len(), 0);
        assert_eq!(fetch(bytes.len() as u64 + 1).status(), 400);
    }

    #[test]
    fn a_tiff_is_shown_as_a_jpeg() {
        let t = TempDir::new();
        let path = t.path().join("scan.tiff");
        DynamicImage::new_rgb8(30, 20).save(&path).unwrap();
        let links = Links::default();
        let view = links.open(&path).unwrap();
        assert_eq!((view.kind, view.mime), ("image", "image/jpeg"));
        let (status, body, _) = get(&links, &view.link, None);
        assert_eq!((status, &body[..2]), (200, &[0xff, 0xd8][..]));
        assert_eq!(body.len() as u64, view.size);
    }

    #[test]
    fn a_song_says_who_made_it() {
        let t = TempDir::new();
        let path = media::testing::tagged(t.path(), "song.mp3", "mp3");
        let said = media::tags(&path).unwrap();
        let song = song(&path);
        let title = said.texts.iter().find(|(key, _)| key == "title").map(|(_, value)| value.clone());
        assert!(title.is_some());
        assert_eq!(song.title, title);
        assert!(song.cover.is_none() || said.pictures);
        assert!(super::song(&t.file("damaged.mp3", "x")).title.is_none());
    }
}
