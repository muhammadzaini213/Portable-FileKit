<div align="left">

# FileKit

**Manage, compress, and convert files on Android and desktop.**

</div>

[![FileKit](https://img.shields.io/badge/FileKit-fed001?style=for-the-badge&logo=files&logoColor=1a1a00)](https://muhammadzaini213.github.io/Portable-FileKit/)
[![Android](https://img.shields.io/badge/Android-2d2d2d?style=for-the-badge&logo=android&logoColor=fed001)](#android)
[![Kotlin](https://img.shields.io/badge/Kotlin-2d2d2d?style=for-the-badge&logo=kotlin&logoColor=fed001)](#android)
[![Rust](https://img.shields.io/badge/Rust-2d2d2d?style=for-the-badge&logo=rust&logoColor=fed001)](#desktop)
[![Tauri](https://img.shields.io/badge/Tauri-2d2d2d?style=for-the-badge&logo=tauri&logoColor=fed001)](#desktop)
[![License](https://img.shields.io/badge/License-GPL--3.0-fed001?style=for-the-badge&logo=gnu&logoColor=1a1a00)](LICENSE)

## Preview

<p align="center">
  <img src="docs/preview-site.png" alt="FileKit website hero with two phone screenshots" width="48%">
  <img src="docs/preview-download.png" alt="FileKit website download section with the Android app, the Media plugin and the user guide" width="48%">
</p>

> The [project site](https://muhammadzaini213.github.io/Portable-FileKit/) (left) and its download section, filled from the latest GitHub release (right), in the gold `#fed001` and dark `#2d2d2d` palette.

## Features

**Manage files (Android):** browse, multi-select, copy, move, rename, new folder, share and open with — delete goes to a FileKit trash you can restore from for 30 days.

**Background jobs (Android):** copies, moves, conversions, edits and compression run with progress in a notification, cancel removes partial output, and a history keeps every result.

**Images:** convert JPG, PNG, WebP, GIF, BMP, ICO and TIFF (HEIC and AVIF too: read everywhere — on desktop through the bundled ffmpeg — and written on Android phones that have the encoder, Android 9+ for HEIC, 14+ for AVIF), resize, crop, rotate or flip, and remove metadata. Compress with High / Medium / Low, a target size, or custom quality and resolution, with an estimated output size before you start.

**English and Indonesian, light and dark:** follows the system by default, with an in-app switch in Settings.

**Native and small:** plain Kotlin with framework views on Android, Tauri 2 on desktop — a 1.9 MB APK, no AndroidX, no Electron.

**No Gradle:** `android/build.sh` calls the Android SDK tools directly — `aapt2`, `kotlinc`, `d8`, `zipalign`, `apksigner`.

**One version everywhere:** `VERSION` holds `MAJOR.MINOR.PATCH+BUILD_COUNT` — `scripts/version.py` writes it into every manifest.

**Mixed selections:** a tool is offered as soon as one selected file fits it, and says how many it skips and why. Compress takes images, PDFs, audio and video in one job at one High / Medium / Low level.

**Rename many at once:** a new name with a number (by name, date or size), find and replace, and text before or after — with a preview, extensions kept, nothing overwritten, swaps allowed and one-step undo.

**Whole folders:** select folders and FileKit counts what is inside, subfolders included, then offers the tools for each kind of file. Results are saved next to the originals, so the folders stay as they are.

**PDF:** make a PDF from images, with 1 to 30 on a sheet (A4, F4/Folio, Letter, Legal, A3, A5 or as large as the image; layout, margins and a live preview), turn PDF pages into PNG images (72 / 150 / 300 dpi; on desktop also JPG and WebP), merge PDFs, split or extract pages, and reorder, rotate or delete pages with thumbnails. Compress PDFs at High / Medium / Low: images are resampled and recompressed, text and vectors stay as they are.

**Archives:** make ZIP (with optional AES-256 password), 7Z (with optional AES-256 password), TAR.GZ and TAR.XZ; extract ZIP, 7Z, TAR, TAR.GZ, TAR.XZ, GZ and BZ2; convert one archive format to another. Extraction rejects `../` and absolute paths, skips links and stops on zip-bomb ratios. On Android the archive libraries are pure-Java jars vendored in `android/libs`; on desktop they are Rust crates.

**Audio and video:** convert audio to AAC/M4A or WAV and compress it at High / Medium / Low (bitrate; Low also drops to 32 kHz with optional mono). Convert video to MP4 (H.264 + AAC), compress it to up to 1080p / 720p / 480p, trim from a start and end point, and pull the soundtrack out as M4A or WAV. On Android this uses the built-in MediaCodec — no bundled codecs. The desktop app brings its own ffmpeg (with x264, libvpx and LAME, built by `desktop/ffmpeg/build.sh`) and also makes MP3, Ogg Vorbis, Opus, FLAC, MKV, MOV, WebM (VP9) and animated GIF.

**Frames and slideshows:** export frames from many videos at once — one every few seconds, a number spread evenly, or every frame of a part — as PNG or JPG into a folder "name (frames)" next to each video. Or turn pictures into a slideshow video: put them in order (by name, by date, reversed or by hand), choose the seconds per picture, 1920 × 1080, 1280 × 720, upright 1080 × 1920 or square, whole picture or filling the frame, MP4 (H.264) or WebM (VP9), and add a song selected together with the pictures; it is cut to the length of the show. Android uses its own MediaMetadataRetriever and MediaCodec (WebM sound needs Android 10); the desktop uses its bundled ffmpeg.

**Office files (desktop):** turns Word, Excel, PowerPoint, OpenDocument, RTF and CSV files into PDF, or into another format of the same kind — DOCX ↔ DOC ↔ ODT ↔ RTF, XLSX ↔ XLS ↔ ODS ↔ CSV, PPTX ↔ PPT ↔ ODP — many at once, with the LibreOffice installed on the computer: on a copy, with macros off, and without fetching linked pictures. Office files are only converted, never edited; there is no Office on Android.

**Page numbers and watermarks:** number the pages of many PDFs at once (six positions; `1`, `1 / N` or `Page 1 of N`; start number, size, margin, and a cover without a number), or put a watermark of text (size, opacity, diagonal or flat, five colours, all pages or a range) or of a picture chosen with the PDFs across them. Links, bookmarks and form fields stay.

**Redaction and signatures:** redact PDFs for real: words you type and boxes you drag over a page preview are taken out of the file (the letters, the pixels of pictures and the lines), not only covered, and black boxes show where they were. Draw a signature with the mouse or a finger, keep it for next time, and place it on the last page or chosen pages with a position and a size.

**Document scanner:** photograph pages with the phone's camera (Android), or pick photos of pages (both apps). FileKit finds the four corners of each page, you drag them where they belong, and the page is straightened (perspective fix) and saved with the others as one PDF: in colour, grey, or black and white that keeps text readable in a shadow, on A4, Letter or a page of its own size. The camera is asked for only when a scan starts. Rules in [SCANNER.md](spec/SCANNER.md).

**QR codes and barcodes:** scan them live with the camera (Android) or read them from pictures (both apps), several in one picture. What a code holds is shown first and nothing opens by itself: a link opens only after you see its whole address; Wi-Fi, contacts, e-mail and phone numbers get their own buttons. Make QR codes (text, link, Wi-Fi, contact, e-mail, phone; four error-correction levels) and EAN-13, EAN-8, UPC-A, Code 128 and Code 39 barcodes as PNG, SVG or PDF, in five colours, one at a time or many from a list or CSV. A wrong check digit or a character a barcode cannot hold is explained before anything is made. Scanned codes are kept in a list that "Clear all FileKit data" empties. Built on ZXing (Android) and rxing, its Rust port (desktop); rules in [CODES.md](spec/CODES.md).

**PDF passwords:** protect PDFs with AES-256, limit printing, copying or editing, and remove a password you know. Links, bookmarks and form fields stay. Passwords are never saved.

**Metadata:** shows what a file gives away — author, camera, GPS, tags, cover art — and writes a clean copy without re-encoding. PDF, JPG, PNG, WebP, MP3, FLAC, WAV, M4A, MP4, MOV, 3GP and WebM (on desktop also MKV, Ogg Vorbis and Opus), many files at once.

**Viewer (desktop built in; Android with the Viewer plugin):** open a picture to zoom, turn and go through the others in the folder, or play a song or a film with position, ±10 seconds, speed and full screen. What the device cannot play gets a clear message and a button for another app. It only looks: files are never changed, and nothing is kept.

**Reader (Android):** a tap on a PDF opens it like a book, at the page where you stopped. "Continue reading" lists your books with cover and page; a book that was moved or renamed is still known. Swipe or tap to turn pages, zoom, go to a page, tap the lines of a contents page or pick a chapter, and bookmark pages. The place is saved at every turn, on the phone only ([READER.md](spec/READER.md)). EPUB books open the same way with the Viewer plugin, with text in five sizes, contents, footnotes, search and bookmarks ([VIEWER.md](spec/VIEWER.md#books)).

**Open with (Android):** other apps can open pictures, audio, video and PDFs in FileKit, once or always.

**Send and receive (desktop built in; Android with the Transfer plugin):** files and folders go straight to another phone or computer on the same Wi-Fi. One device shows a QR code, the other scans or types it, and the receiver says yes. Encrypted, no server, no account ([how it works](spec/TRANSFER.md)).

**Plugins (Android):** formats FileKit can't handle alone come as separate plugin APKs — no app-drawer icon, no internet permission (except Transfer, which needs it to reach devices on your Wi-Fi), signed with FileKit's key. A locked format opens a sheet to download the plugin in the browser, install it from a file, or show a QR code; once installed, the conversion carries on by itself. The **Media plugin** (ffmpeg 8.0 + LAME, about 13 MB) adds MP3, Ogg Vorbis, Opus, FLAC, MKV, MOV, WebM and animated GIF, and reads WMA, AIFF, AVI and FLV. The **OCR plugin** (Tesseract 5 with the English and Indonesian models, about 5 MB) makes scanned PDFs and photos of text searchable. The **Viewer plugin** (below 1 MB) shows pictures and plays audio and video. Manage plugins in Settings → Plugins.

**Programs on the computer (desktop):** the desktop app needs no plugins: ffmpeg and Tesseract come with it, and Office files use the installed LibreOffice. Settings → Plugins also shows an `ffmpeg`, `tesseract` or `soffice` found on the PATH or in the usual folders (Homebrew, MacPorts, Program Files, WinGet, Scoop, Chocolatey), and FileKit falls back to an installed one if its own copy is missing.

**OCR (desktop built in; Android with the OCR plugin):** pick many scanned PDFs and pictures, choose English, Indonesian or both, and get "name (OCR).pdf" next to each one: the page stays exactly as it was, with the text Tesseract read laid invisibly over it, so it can be searched and copied. Optionally a TXT file with the text too. Pages are read one by one in a background job with progress and cancel, on the device itself. The desktop app brings its own `tesseract` (built by `desktop/tesseract/build.sh`) with both models.

## Download

Get the latest build from [GitHub Releases](https://github.com/muhammadzaini213/Portable-FileKit/releases/latest) or the [project site](https://muhammadzaini213.github.io/Portable-FileKit/#download).

| Platform | File | Requires |
|---|---|---|
| Android | `FileKit.apk` | Android 5.0 (API 21) or newer; making videos, 7Z, TAR, GZ, BZ2 and the Media and OCR plugins need Android 8.0 |
| Windows (preview) | `FileKit_…-setup.exe` or `.msi` | Windows 10 or newer, 64-bit |
| macOS (preview) | `FileKit_…_universal.dmg` | Intel or Apple silicon |
| Linux (preview) | `.AppImage`, `.deb` or `.rpm` | 64-bit; `.deb` and `.rpm` need `webkit2gtk-4.1` |

> The desktop app has the same tools as Android; it reads HEIC and AVIF but does not write them. It is not signed, so Windows and macOS warn before the first start.

**User guide:** [English](docs/FileKit-User-Guide.pdf) · [Bahasa Indonesia](docs/FileKit-Panduan-Pengguna.pdf) — every tool step by step, on Android and the desktop.

> On Android 11 and newer, turn on **Allow access to manage all files** when FileKit asks.

## Roadmap

`v1.0.0` is out for Android; what comes next is in [spec/ROADMAP.md](spec/ROADMAP.md) and the [milestones](https://github.com/muhammadzaini213/Portable-FileKit/milestones).

| Spec | Content |
|---|---|
| [CONVERSIONS.md](spec/CONVERSIONS.md) | format graph, path planning, jobs |
| [COMPRESSION.md](spec/COMPRESSION.md) | High / Medium / Low, target size, custom |
| [PLUGINS.md](spec/PLUGINS.md) | Media, OCR, Viewer and Transfer as separate Android packages; the engines of the desktop app |
| [SCANNER.md](spec/SCANNER.md) | document scanner: finding the page, straightening, colour |
| [CODES.md](spec/CODES.md) | QR codes and barcodes: formats, contents, checks, reading |
| [VIEWER.md](spec/VIEWER.md) | looking at pictures, playing audio and video, reading EPUB books |
| [READER.md](spec/READER.md) | reading PDF books, and the last page |
| [TRANSFER.md](spec/TRANSFER.md) | Files between two devices: protocol and security |
| [formats.json](spec/formats.json) | draft format and converter registry |

> PDF → Office and RAR are out of scope on purpose.

## Installation

### Android

```bash
git clone https://github.com/muhammadzaini213/Portable-FileKit.git
cd Portable-FileKit
mise install                 # 1. JDK 21, Node 22, Kotlin 2.5 from mise.toml
cd android
./build.sh                   # 2. build/FileKit-debug.apk
./build.sh install           # 3. adb install on the connected phone
./build.sh run               # 4. install and launch
tests/jvm/run.sh              # 5. optional: PDF, archive and file name checks, no phone needed
tests/viewer/run.sh           #    the same for the EPUB parser of the Viewer plugin
tests/fuzz/run.sh             # 6. optional: broken and hostile files against the parsers
tests/perf/run.sh             # 7. optional: time and peak memory of one heavy job
```

Needs the Android SDK with `build-tools;34.0.0` and `platforms;android-34` in `ANDROID_HOME` (default `~/SDKs/android`).

GitHub Actions ([android.yml](.github/workflows/android.yml)) builds the app and runs `tests/jvm` for every pull request that touches it, and attaches `FileKit.apk` to the release for every `v*` tag.

> The debug key lives in `~/.android/debug.keystore` — keep it, or updates will not install over the old APK.

### Desktop

```bash
cd desktop
npm ci                       # 1. Tauri CLI, Vite, @tauri-apps/api
npm run tauri dev            # 2. run with hot reload
npm run tauri build          # 3. installers in src-tauri/target/release/bundle
```

Needs Node 20+, stable Rust and the [Tauri system packages](https://v2.tauri.app/start/prerequisites/) (`webkit2gtk-4.1` on Linux).

GitHub Actions ([desktop.yml](.github/workflows/desktop.yml)) tests and builds the desktop app for every pull request that touches it, and attaches the installers to the release for every `v*` tag.

> Icons in `src-tauri/icons/` are placeholders — regenerate the full set with `npm run tauri icon path/to/icon.png`.

## Versioning

Format `vMAJOR.MINOR.PATCH+BUILD_COUNT` — for example `v1.4.2+37`. Never edit a version by hand.

```bash
python3 scripts/version.py bump patch    # 1. or minor, major, build
python3 scripts/version.py check         # 2. every manifest matches VERSION
python3 scripts/version.py tag           # 3. prints the tag, e.g. v0.1.0+1
```

| Part | Bump when | Where it goes |
|---|---|---|
| `MAJOR` | breaking change | `versionName`, `tauri.conf.json`, `Cargo.toml`, `package.json` |
| `MINOR` | new feature | same as `MAJOR` |
| `PATCH` | fixes only | same as `MAJOR` |
| `BUILD_COUNT` | every bump, never resets | Android `versionCode` |

> Git tags and release names use the full version — `v0.1.0+1`.

## Brand

| Token | Value | Use |
|---|---|---|
| Gold | `#fed001` | wordmark, primary button, current path |
| Gold tint | `#3a3200` | icon tiles, selected rows |
| Page | `#1b1b1b` | background |
| Panel | `#2d2d2d` | cards, toolbar |
| Panel 2 / border | `#3a3a3a` / `#4a4a4a` | buttons, separators |
| Text / muted | `#f2f2f2` / `#9a9a9a` | body copy, labels |

## Project structure

```
Portable-FileKit/
├── android/
│   ├── AndroidManifest.xml          # id.filekit.app, storage permissions
│   ├── build.sh                     # Gradle-free build: aapt2 → kotlinc → d8 → apksigner
│   ├── res/                         # EN (values) + ID (values-in), light + dark (values-night), icons
│   ├── src/id/filekit/app/
│   │   ├── MainActivity.kt          # app shell: Home / Files tabs, "+" action
│   │   ├── SettingsActivity.kt      # language, theme, plugins, about
│   │   ├── PluginsActivity.kt       # Settings → Plugins: status, get, remove
│   │   ├── TrashActivity.kt         # restore or delete for good
│   │   ├── JobsActivity.kt          # running jobs, history, results
│   │   ├── JobService.kt            # foreground service, progress notification
│   │   ├── FilesProvider.kt         # content:// for share / open with / plugins (writes only in job workspaces)
│   │   ├── core/                    # files, trash, prefs, tools; media/ = MediaCodec audio/video; jobs/ = engine + tasks; plugins/ = discovery, client, installer
│   │   └── ui/                      # views, adapters, dialogs, plugin sheet, QR encoder
│   └── plugin-api/                  # Protocol.kt shared by FileKit and every plugin
├── desktop/
│   ├── index.html, src/             # frontend, vanilla JS + Vite
│   ├── tests/ui.sh                  # uses the real app on a virtual screen (CI)
│   ├── ffmpeg/build.sh              # builds the ffmpeg that ships with the app (CI)
│   ├── tesseract/build.sh           # builds the tesseract (OCR) that ships with the app (CI)
│   └── src-tauri/
│       ├── src/lib.rs               # app setup, command registration
│       ├── src/jobs.rs              # job engine: queue, progress, cancel, history
│       ├── src/transfer.rs          # copy and move
│       ├── src/media.rs             # audio and video: runs that ffmpeg
│       ├── src/frames.rs            # frames out of a video, a slideshow out of pictures
│       ├── src/ocr.rs               # OCR: runs that tesseract, lays the text over the page
│       ├── src/scan.rs              # document scanner: finds the corners, straightens the page
│       ├── src/codes.rs             # QR codes and barcodes: makes and reads them (rxing)
│       ├── src/viewer.rs            # links to files for the viewer in the window
│       ├── src/nearby.rs            # sends and receives files; the connection is desktop/wlan/
│       ├── src/fs.rs, trash.rs      # listing, rename, new folder; trash with restore
│       └── tauri.conf.json          # identifier id.filekit.desktop
├── plugins/
│   ├── build-plugin.sh              # Gradle-free plugin build, same key as the app
│   ├── media/                       # Media plugin: MediaCodec + ffmpeg (native/build-ffmpeg.sh)
│   ├── ocr/                         # OCR plugin: tesseract + Leptonica + models (native/build-tesseract.sh)
│   ├── viewer/                      # Viewer plugin: pictures, audio and video with Android's decoders, EPUB books
│   └── transfer/                    # Transfer plugin: the encrypted connection, the only part with network access
├── docs/                            # GitHub Pages site, user guide, README previews
├── spec/                            # roadmap, conversions, compression, plugins
├── scripts/version.py               # bump / sync / check the version
├── VERSION                          # MAJOR.MINOR.PATCH+BUILD_COUNT
└── mise.toml                        # Java, Node, Kotlin
```

## License

Copyright (C) 2026 Muhammad Zaini

GPL-3.0-or-later — see [LICENSE](LICENSE). You may share and change FileKit under the terms of the GNU General Public License, version 3 or any later version.

## Privacy

FileKit runs only on your own device. It reads and changes files you open in it and sends nothing anywhere. No analytics, no accounts, no cloud. Job workspaces are deleted when a job ends, and again at the next start if the app was killed. **Settings → Privacy → Clear all FileKit data** removes job history, recent files, the trash and temporary files in one step.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) and the [Code of Conduct](CODE_OF_CONDUCT.md). Report security problems privately as described in [SECURITY.md](SECURITY.md).

## Connect

[![GitHub](https://img.shields.io/badge/GitHub-Muhammad%20Zaini-fed001?style=for-the-badge&logo=github&logoColor=1a1a00)](https://github.com/muhammadzaini213)
[![Email](https://img.shields.io/badge/Email-muhammadzaini1118-2d2d2d?style=for-the-badge&logo=gmail&logoColor=fed001)](mailto:muhammadzaini1118@gmail.com)
