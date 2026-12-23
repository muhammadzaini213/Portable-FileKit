# Plugins

Heavy engines are optional plugins, so the core app stays small and people install only
what they use. Plugins add edges to the format graph ([CONVERSIONS.md](CONVERSIONS.md)).

There is no Office plugin: Office files are converted only on desktop, with the LibreOffice that is
installed there ([Desktop](#desktop)). Building LibreOffice for Android is too heavy.

| Plugin | Package id | Size | Adds | When |
|---|---|---|---|---|
| Core (not a plugin) | `id.filekit.app` | ~10 MB | file manager, PDF tools, JPG/PNG/WEBP, ZIP/7Z/TAR, AAC/M4A, MP4 | v0.2–v0.6 |
| Media | `id.filekit.app.plugin.media` | ~13 MB (arm64, 32-bit ARM, x86_64) | ffmpeg 8.0 + LAME: MP3, Ogg Vorbis, Opus, FLAC, MKV, MOV, WebM, animated GIF; reads WMA, AIFF, AVI, FLV. | v0.7 |
| OCR | `id.filekit.app.plugin.ocr` | ~6 MB (arm64, 32-bit ARM) | Tesseract 5.5 + Leptonica + English and Indonesian models (tessdata_fast): the OCR tool, searchable PDFs | v1.14 |
| Viewer | `id.filekit.app.plugin.viewer` | below 1 MB (any phone) | no engine: a screen that shows pictures and plays audio and video with Android's decoders ([VIEWER.md](VIEWER.md)) | v1.22 |

## Android

### Delivery

Each plugin is a **separate APK**. The core app has no `INTERNET` permission, so it never
downloads anything itself:

- **Download in browser:** FileKit opens the plugin's GitHub Releases URL with `ACTION_VIEW`;
  the browser downloads it and Android installs it.
- **Install from file:** the user picks an APK already on the phone (copied over USB, sent by a
  colleague, an air-gapped setup). FileKit installs it through `PackageInstaller`, which needs
  `REQUEST_INSTALL_PACKAGES`, not network access.
- **Show QR:** the same URL as a QR code, to download on another device.

### No launcher icon

Plugins must not appear in the app drawer:

- no activity with `MAIN` + `LAUNCHER`;
- **no `<uses-permission>` at all**: Android 10+ adds a synthetic launcher icon for apps without a
  launcher activity unless they request no permissions;
- files reach the plugin as `content://` URIs with temporary read/write grants from FileKit, so it
  needs no storage permission.

The plugin still shows in system Settings → Apps, labelled "FileKit Media (plugin)" with the
FileKit icon.

### Manifest

```xml
<manifest package="id.filekit.app.plugin.media">
    <permission android:name="id.filekit.permission.PLUGIN"
        android:protectionLevel="signature" />
    <application android:label="@string/plugin_label" android:icon="@drawable/ic_plugin">
        <service android:name=".MediaService"
            android:exported="true"
            android:permission="id.filekit.permission.PLUGIN">
            <intent-filter>
                <action android:name="id.filekit.action.PLUGIN" />
            </intent-filter>
            <meta-data android:name="id.filekit.plugin.api" android:value="1" />
            <meta-data android:name="id.filekit.plugin.converters" android:resource="@xml/converters" />
        </service>
    </application>
</manifest>
```

The core app declares:

```xml
<permission android:name="id.filekit.permission.PLUGIN" android:protectionLevel="signature" />
<uses-permission android:name="id.filekit.permission.PLUGIN" />
<queries>
    <intent><action android:name="id.filekit.action.PLUGIN" /></intent>
</queries>
```

Because the permission is `signature`, only apps signed with the same key (FileKit and its plugins)
can bind. All of them, and CI, sign with the shared debug key.

### Calling a plugin

- FileKit binds the plugin's service with an explicit component name. This also works for a plugin
  that was never opened (stopped state).
- The contract lives in [`android/plugin-api/`](../android/plugin-api/src/id/filekit/plugin/Protocol.kt)
  and is compiled into FileKit and into every plugin, so both sides share one set of constants.
- Protocol: a `Messenger` with `Bundle` messages. Every message after `describe` carries the job id.

  | Message | Direction | Data |
  |---|---|---|
  | `DESCRIBE` → `DESCRIPTION` | FileKit → plugin → FileKit | `api`, `version`, `converters` (`from>to`) |
  | `RUN` | FileKit → plugin | `job`, `input` + `input_format`, `output` + `output_format`, `options` |
  | `PROGRESS` | plugin → FileKit | `progress` (0–1) |
  | `CANCEL` | FileKit → plugin | `job` |
  | `DONE` / `ERROR` | plugin → FileKit | `ERROR`: `code` (`unsupported`, `unreadable`, `failed`, `cancelled`, `busy`) and `detail` |

- A route that contains a plugin edge runs **whole** in the plugin: the plugin gets the source file
  and writes the target format, because its engine (ffmpeg) reads the source itself.
- `input` is a read-only `content://` URI of the source; `output` is a file in FileKit's job
  workspace with a temporary write grant. Both grants are revoked when the job ends. FileKit then
  moves the result next to the source, as with any other conversion.
- The plugin runs in its own process: a crash or out-of-memory in ffmpeg does not take
  FileKit down; the job fails with "the plugin stopped unexpectedly" and leaves no partial file.

### Discovery and versions

- On start and on every resume, FileKit queries services for `id.filekit.action.PLUGIN`, reads
  `id.filekit.plugin.api` and the converter list, and rebuilds the graph. A service is used only
  if its package starts with `id.filekit.app.plugin.`, it is protected by the plugin permission,
  and its signature matches FileKit's.
- Only the edges a plugin lists in its converter XML unlock: the first Media plugin lists
  `hub:pcm>opus` and `hub:pcm>flac`, so MP3 stays locked until a version that can write it.
- A plugin whose `plugin.api` differs from the app's is listed as "Needs update" and its edges stay locked.
- Plugins use the same `vMAJOR.MINOR.PATCH+BUILD_COUNT` versioning, with their own `BUILD_COUNT`
  as `versionCode`.

### User flow

1. The user picks a target that needs a plugin; it shows a lock and "Needs the Media plugin · 13 MB".
2. Tapping it opens a sheet: what the plugin does, its size, "Works offline, no internet permission",
   and the three buttons above.
3. Android installs the APK. Its **Open** button is disabled (nothing to open), so the sheet says:
   "When it's done, tap Done and come back to FileKit."
4. Back in FileKit, the plugin is detected and **the pending conversion continues by itself**.
   While FileKit is open it also listens for plugin installs, because Android's install screen
   can close before the package is registered.
5. **Settings → Plugins** lists installed plugins (version, size, compatible or not), offers
   **Remove** (system uninstall screen), **Check for updates** (opens Releases in the browser),
   and **Remove all plugins** (plugins stay behind if FileKit itself is uninstalled).
6. **Install from file** checks the APK before Android's install screen: it must be a
   `id.filekit.app.plugin.*` package signed with FileKit's key; anything else is refused.

### Media plugin: how it converts

- **Opus and FLAC** from anything Android can decode use Android's own codecs (FLAC checked
  bit-exact). Everything else, and sources Android cannot read (WMA, AIFF, AVI, FLV), runs on a
  bundled `ffmpeg` program.
- `ffmpeg` is built by [`plugins/media/native/build-ffmpeg.sh`](../plugins/media/native/build-ffmpeg.sh)
  (FFmpeg 8.0.4 + LAME 3.100, LGPL v3, sources pinned by SHA-256) with only the codecs and
  containers FileKit uses. It ships as `lib/<abi>/libffmpeg.so`: Android only lets an app run a
  program from its native library folder, and `extractNativeLibs` puts it there.
- The plugin copies the source into its cache (a child process cannot inherit the `content://`
  descriptor, and MP4/MOV need seeking), runs `ffmpeg` with `-progress`, then copies the result to
  FileKit's output. Cancel kills the process; the cache is always cleared.
- **Video:** the stream is copied when the target container takes it (no quality loss). Otherwise
  it is encoded with Android's encoder through ffmpeg's `h264_mediacodec` (MP4/MOV/MKV) or
  `vp9_mediacodec` / `vp8_mediacodec` (WebM). If that encoder gives no frames (seen with the
  emulator's software H.264 encoder), MP4/MOV/MKV fall back to ffmpeg's own MPEG-4 encoder.
- **Animated GIF:** palette per clip (`palettegen` + `paletteuse`), 8–15 fps, up to 320–640 px wide
  by quality.

### OCR plugin: how it reads

OCR is a tool, not a conversion, so the plugin lists no converter edges. Without the plugin, the
OCR tool opens the same "get the plugin" sheet as a locked format, and the picked files wait until
the plugin is installed.

- FileKit draws each page with its own page renderer (`PdfRender`, 300 dpi for a PDF; a picture is
  first made into a one-page PDF as in Images → PDF and drawn at its own size), and sends it as a
  grey **PGM**: `RUN` with `input_format` `pgm`, `output_format` `pdf` (or `zip` for page.pdf +
  page.txt when a TXT is wanted), `options` `languages` (`eng`, `ind`, `eng+ind`) and `dpi`.
- The plugin runs the bundled `tesseract` (`lib/<abi>/libtesseract.so`) with `--oem 1` and
  `textonly_pdf`: the answer is a PDF page of invisible text only, the size of the picture.
- FileKit lays that page over the original one as a form XObject, stretched to the page's visible
  box and turned back by its `/Rotate` ([`TextLayer.kt`](../android/src/id/filekit/app/core/pdf/TextLayer.kt)).
  The page itself is copied as it is: no picture is encoded again, vector text stays vector.
  The result is "name (OCR).pdf" next to the source, and "name (OCR).txt" if asked.
- One `RUN` per page, so progress moves page by page and cancel stops at once (the plugin kills
  tesseract). The models are unpacked from the APK's assets once per plugin version.
- [`plugins/ocr/native/build-tesseract.sh`](../plugins/ocr/native/build-tesseract.sh) builds
  Tesseract 5.5.5 and Leptonica 1.87.0 with the NDK, from sources pinned by SHA-256, with the
  models also pinned. Leptonica has no image library (PGM needs none); the only library is the
  phone's own zlib, which Tesseract's PDF writer needs. The C++ runtime is linked in.
- GitHub Actions builds the plugin, checks it holds tesseract and both models and asks for no
  permission, and runs [`android/tests/ocr/run.sh`](../android/tests/ocr/run.sh): a picture of known
  English and Indonesian words goes through tesseract with the plugin's arguments and models, and
  `pdftotext` must find the words on the page FileKit made. (The phone binary itself cannot run on
  the CI machine.)

### Viewer plugin: a screen, not a converter

The one plugin with an activity of its own. FileKit starts it by name with the files in `ClipData`;
the signature permission keeps every other app out, and without `MAIN` + `LAUNCHER` it still has no
icon. Its service only answers `DESCRIBE`. [VIEWER.md](VIEWER.md) has the rest.

### Building a plugin

```bash
plugins/build-plugin.sh plugins/media            # plugins/media/build/FileKit-Media.apk
plugins/build-plugin.sh plugins/media install    # adb install
plugins/build-plugin.sh plugins/ocr              # plugins/ocr/build/FileKit-OCR.apk
plugins/build-plugin.sh plugins/viewer           # plugins/viewer/build/FileKit-Viewer.apk
```

Each plugin folder has its own `VERSION`, `AndroidManifest.xml`, `res/` and `src/`. The script signs
with the same key as `android/build.sh`, and packs `native/out/lib/<abi>/*.so` and
`native/out/assets/` when present: run `plugins/media/native/build-ffmpeg.sh` or
`plugins/ocr/native/build-tesseract.sh` first (needs the Android NDK in `~/SDKs/android/ndk`).

GitHub Actions (`.github/workflows/android.yml`) builds the plugins on every change, signs them
with the release key on `main` and tags, and attaches `FileKit-Media.apk`, `FileKit-OCR.apk` and
`FileKit-Viewer.apk` to the release. It checks that each APK holds its program for every ABI, that the programs need no
library a phone does not have, and that the plugins ask for no permission.

One APK holds every ABI, so there is one file to download whatever the phone is: `arm64-v8a`,
`armeabi-v7a` for 32-bit phones, and `x86_64` (Media only, for emulators). The 32-bit programs use
NEON, which tesseract finds with `getauxval`.

## Desktop

**ffmpeg needs no plugin on desktop:** since v1.5.0 it ships inside the app, with x264, libvpx and
LAME, as the separate program `filekit-ffmpeg`. [`desktop/ffmpeg/build.sh`](../desktop/ffmpeg/build.sh) builds
it from pinned sources in GitHub Actions. The list below is for the other engines.

**Office files use the LibreOffice on the computer** (to PDF since v1.6.0, between formats of the
same kind since v1.20.0, [`office.rs`](../desktop/src-tauri/src/office.rs)):

- DOCX, DOC, ODT, RTF to each other; XLSX, XLS, ODS, CSV to each other; PPTX, PPT, ODP to each
  other; all of them to PDF. A batch takes files of one kind and goes on after a file that fails.
  CSV is written as UTF-8 with commas, from the first sheet only.
- Files are only opened and saved in the other format, never edited.

- Found on `PATH` or in `/opt/libreoffice*` on Linux, in `Applications` on macOS and in
  `Program Files` on Windows. The Flatpak and Snap versions do not work yet: they cannot read
  FileKit's working folder.
- Without it, a dialog offers **Download in browser** and goes on once LibreOffice is there.
  Settings → Plugins shows whether it was found.
- It runs hidden, on a copy of the file, with a profile of its own: the user's LibreOffice may stay
  open and its settings do not change. Macros do not run and linked pictures are not fetched.

**OCR is built into the desktop app** (since v1.14,
[`ocr.rs`](../desktop/src-tauri/src/ocr.rs)):

- [`desktop/tesseract/build.sh`](../desktop/tesseract/build.sh) builds Tesseract 5.5.5 and
  Leptonica 1.87.0 in GitHub Actions for Linux, Windows (cross-built with MinGW, zlib linked in) and
  macOS (universal; on Intel Macs it needs macOS 10.15 or later), from the same pinned sources and models as the Android plugin. It ships as the
  sidecar `filekit-tesseract` next to `filekit-ffmpeg`, with `eng` and `ind` in the app's
  `tessdata` resources. Settings → Plugins lists it.
- The steps are the Android ones: each page is drawn at 300 dpi (a picture becomes a one-page PDF
  first, at its own size), tesseract writes a text-only PDF page, and that page is laid over the
  original one as a form XObject. "name (OCR).pdf", and "name (OCR).txt" if asked.
- `cargo test` makes a picture of known English and Indonesian words, runs the OCR job on it and on
  a scanned PDF of it, and checks the words in the TXT and in the PDF's text layer (with pdftotext
  where it is installed). `desktop/tests/ui.sh` does the same through the app.

**Installed programs** (since v1.15.0, [`installed.rs`](../desktop/src-tauri/src/installed.rs)):
FileKit looks for `ffmpeg`, `tesseract` and `soffice` on `PATH` and then in the usual folders
(`/usr/bin`, `/usr/local/bin`, Linuxbrew and `~/.local/bin` on Linux; Homebrew and MacPorts on
macOS, because an app started from the Dock gets a short `PATH`; `Program Files`, WinGet, Scoop and
Chocolatey on Windows). Snap programs are left out, as for LibreOffice.

- FileKit's own ffmpeg and tesseract always come first. An installed one is used only when the
  bundled copy is missing; an installed tesseract then brings its own models (`TESSDATA_PREFIX`,
  next to the program, or `share/tessdata`), and OCR needs both `eng` and `ind`.
- Settings → Plugins shows each program: FileKit's own, and the installed one with its path.
- `cargo test` uses only the bundled programs, so a missing sidecar is never hidden.

**Planned** ([#112](https://github.com/muhammadzaini213/Portable-FileKit/issues/112)), once a real desktop plugin needs it:

1. (OCR no longer needs this: `tesseract` ships inside the desktop app from v1.14, like ffmpeg.)
2. A plugin that is not bundled gets the same sheet, which offers **Download in browser** (a `.fkplugin` file) and **Import plugin**.
3. A `.fkplugin` is a ZIP with `plugin.json` (id, version, `plugin.api`, platform, converters), the
   binaries, and `plugin.sig`: an ed25519 signature over the other files. FileKit checks it against
   the public key built into the app, then unpacks it into its data folder.
4. Plugin binaries run as separate processes (Tauri sidecars), never loaded into the app process.

## Release assets

| Asset | Platform |
|---|---|
| `FileKit.apk` | Android core |
| `FileKit-Media.apk`, `FileKit-OCR.apk`, `FileKit-Viewer.apk` | Android plugins |
| `FileKit-Media-<os>-<arch>.fkplugin`, … | desktop plugins |

The website's download cards list the plugins under each platform.
