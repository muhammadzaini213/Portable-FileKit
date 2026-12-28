# Roadmap

`v1.0.0` is the smallest FileKit that deserves the name "offline iLovePDF". Anything
not needed for that comes after it.

Versions follow `vMAJOR.MINOR.PATCH+BUILD_COUNT` (see the README). Each row below is
one `MINOR` release; patch releases in between are expected, so `v1.0.0` should land
around `+18`.

## Definition of done (every version)

- Works on Android **and** desktop, with the same options.
- All new text in English and Indonesian; checked in light and dark mode.
- The platform table on the website (`docs/index.html`) is updated.
- Merged through a pull request; tagged `v…+…`; the release has the APK and the
  desktop installers attached.

## Versions

### v0.2.0: Foundation

- **App shell:** home grid of tools, recent output files, a "+" action, and Home / Files tabs.
- **English + Indonesian**, following the system language with an in-app switch.
- **Light + dark mode**, following the system with an in-app switch (see the theme tokens below).
- **Job engine:** every tool runs as a job in the background with progress, cancel, a
  result screen and a history list. See [CONVERSIONS.md](CONVERSIONS.md#jobs).
- **File manager:** copy, move, rename, delete (to a FileKit trash first), share, new folder,
  open with another app.
- **CI:** GitHub Actions builds the APK (signed with the shared debug key from a secret) and the
  desktop installers for Linux, Windows and macOS, and attaches them to the release.

### v0.3.0: Format graph + images

- `formats.json` registry and the path planner ([CONVERSIONS.md](CONVERSIONS.md)).
- "Convert to…" menu built from the graph.
- Images: convert JPG, PNG, WEBP (read HEIC and AVIF), resize, crop, rotate, strip EXIF/GPS.
- Compression with High / Medium / Low, target size and custom ([COMPRESSION.md](COMPRESSION.md)).
- Batch mode: many files in, one job.

### v0.4.0: PDF core

- Images → PDF, PDF → images.
- Merge, split, extract pages, reorder, rotate and delete pages (with page thumbnails).
- Compress PDF at three levels.

### v0.5.0: Archives

- Create and extract ZIP, with optional AES-256 password.
- Extract 7Z, TAR, TAR.GZ, TAR.XZ, GZ, BZ2; create 7Z, TAR.GZ, TAR.XZ.
- Safe extraction: reject `../` and absolute paths, stop on zip-bomb ratios.

### v0.6.0: Audio and video (built-in codecs)

- Android `MediaCodec` / desktop equivalent: convert to AAC/M4A and MP4 (H.264).
- Compress, trim, extract audio from video.

### v0.7.0: Plugin system + Media plugin

- Plugin API, Settings → Plugins screen, install-through-browser flow ([PLUGINS.md](PLUGINS.md)).
- **Media plugin**: Opus and FLAC with Android's own codecs; ffmpeg 8.0 + LAME for MP3, Ogg Vorbis, MKV, MOV, WebM and animated GIF, and to read WMA, AIFF, AVI and FLV.

### v0.8.0: Security and hardening

- PDF password protect and unlock.
- HEIC and AVIF encode with Android's own encoders, in the core app (no plugin).
- Metadata scrubber for PDF, images and audio tags.
- Secure cleanup of the job workspace; "clear all FileKit data" action.
- Fuzz and abuse tests: broken files, zip bombs, path traversal, huge images, 1 000-file batches.
- Performance check on a low-end phone (2–3 GB RAM).

### v0.9.0: Release candidate

- Bug fixes only, plus the user guide and the final website.

### v1.0.0: Stable

- The `v0.9` line with its fixes, nothing new.
- Android only. The desktop app gets the same tools in later releases; its open issues stay in
  their milestones.

## Desktop catches up

After `v1.0.0` the desktop app gets what Android already has, one group per `MINOR` release and
with the same options. New tools for both platforms come after that.

| Version | Desktop gets | Issues |
|---|---|---|
| `v1.1.0` | home, languages, themes, file manager, jobs | #3 #4 #5 #6 #7 #45 |
| `v1.2.0` | images: convert, edit, compress, batch | #9 #10 #11 #12 #13 #14 |
| `v1.3.0` | PDF: images to PDF and back, merge, split, pages, compress | #15 #16 #17 #18 |
| `v1.4.0` | archives | #19 #20 #21 |
| `v1.5.0` | audio and video | #22 #23 #24 |
| `v1.6.0` | MKV, MOV, WebM and GIF; Office to PDF with an installed LibreOffice; plugin status | #26 #27 |
| `v1.7.0` | PDF passwords, metadata, clear data, fuzz tests | #29 #30 #31 #32 |

With `v1.7.0` the desktop app has caught up, except for HEIC/AVIF (#78) and plugins. From here new
tools come to both platforms together:

| Version | Both platforms get | Issues |
|---|---|---|
| `v1.8.0` | several images per PDF sheet, with paper, layout, margins and a preview | #96 |
| `v1.9.0` | tools for whole folders with their subfolders | #93 |
| `v1.10.0` | tools for a mixed selection, and Compress for images, PDFs, audio and video in one job | #94 |
| `v1.11.0` | rename many files at once, with a preview and undo | #95 |
| `v1.12.0` | desktop reads HEIC and AVIF (bundled ffmpeg with dav1d) | #78 |
| `v1.13.0` | page numbers and a text watermark for PDFs ([STAMPS.md](STAMPS.md)) | #40 |
| `v1.14.0` | OCR: searchable PDFs from scans and pictures, English and Indonesian (Android plugin; built into desktop) | #38 |
| `v1.15.0` | desktop only: ffmpeg, Tesseract and LibreOffice installed on the computer are found and shown in Settings, and used if FileKit's own copy is missing | #28 |
| `v1.16.0` | document scanner: four corners, perspective fix, one PDF ([SCANNER.md](SCANNER.md); camera on Android) | #39 |
| `v1.17.0` | export frames from videos, and a slideshow video from pictures | #41 |
| `v1.18.0` | QR codes and barcodes: read (camera on Android, pictures on both) and make, one or many ([CODES.md](CODES.md)) | #67 |
| `v1.19.0` | true PDF redaction (words and boxes), a drawn signature, and a picture watermark ([REDACT.md](REDACT.md), [STAMPS.md](STAMPS.md)) | #40 |
| `v1.20.0` | desktop only: Office files between formats of the same kind, with the installed LibreOffice | #37 |
| `v1.21.0` | Android plugins for 32-bit phones (`armeabi-v7a`); the Media plugin is built in CI too | #117 |
| `v1.22.0` | look at pictures and play audio and video: Viewer plugin on Android, built into desktop ([VIEWER.md](VIEWER.md)) | #120 |
| `v1.23.0` | send and receive files between devices on the same network, encrypted: Transfer plugin on Android, built into desktop ([TRANSFER.md](TRANSFER.md)) | #119 |
| `v1.24.0` | Android 5 to 7; what needs a newer Android says so | #129 |
| `v1.24.1` | the app icon fills the shape of the launcher | #134 |
| `v1.25.0` | Android: read PDF books and go on at the last page ([READER.md](READER.md)); FileKit under "Open with" of other apps | #136 #137 |
| `v1.26.0` | Android: read EPUB books with the Viewer plugin and go on at the last place ([VIEWER.md](VIEWER.md#books)) | #139 |
| `v1.27.0` | EPUB books: contents, links and footnotes, search; in the user guide ([VIEWER.md](VIEWER.md#books)) | #141 #142 |
| `v1.27.1` | an EPUB made to keep the reader busy no longer does | #144 |
| `v1.28.0` | reader: the contents and links of a PDF, and bookmarks in PDF and EPUB books ([READER.md](READER.md)) | #146 #147 |

## Out of scope

- **PDF → Office** (DOCX, XLSX, PPTX). PDF is not built to be turned back into an editable
  document, and results are poor everywhere. PDF → TXT (text extraction) is in.
- **RAR.** The unrar licence is not compatible with GPL-3.0.
- **Editing Office documents.** Office files are only converted, never opened for editing.
- **Office on Android.** Building LibreOffice for Android is too heavy; Office → PDF and Office ↔
  Office stay desktop tools that use the installed LibreOffice.
- **Cloud, accounts, sync, ads, analytics.**
- **Any place other than GitHub Releases:** no Google Play, F-Droid or Obtainium listing.

## Theme tokens

Dark mode is the dark-gold palette already used by the website. Light mode keeps gold for
fills only, because `#fed001` text on white fails contrast.

| Token | Dark | Light | Use |
|---|---|---|---|
| `bg` | `#1b1b1b` | `#f7f7f5` | page |
| `panel` | `#2d2d2d` | `#ffffff` | cards, toolbar |
| `panel2` | `#3a3a3a` | `#ececea` | buttons, separators |
| `border` | `#4a4a4a` | `#d6d6d2` | 1px borders |
| `accent` | `#fed001` | `#fed001` | fills: primary button, chips, selection bar |
| `accent-text` | `#fed001` | `#8a6d00` | gold text, icons, links |
| `accent-bg` | `#3a3200` | `#fff6c2` | icon tiles, selected rows |
| `on-accent` | `#1a1a00` | `#1a1a00` | text on gold fills |
| `text` | `#f2f2f2` | `#1d1d1b` | body |
| `muted` | `#9a9a9a` | `#6b6b66` | labels, hints |
