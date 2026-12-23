# FileKit specification

FileKit is an offline "iLovePDF": convert, compress and manage PDF, Office, image,
audio, video and archive files without any file leaving the device. These documents
describe what FileKit does and how the pieces fit, before the code exists. Change a
spec in the same pull request that changes the behaviour.

| Document | What it covers |
|---|---|
| [ROADMAP.md](ROADMAP.md) | Versions from `v0.2.0` to `v1.0.0`, and what comes after |
| [CONVERSIONS.md](CONVERSIONS.md) | The format graph: which formats convert to which, and how a path is chosen |
| [COMPRESSION.md](COMPRESSION.md) | Quality levels, target size and custom options for every file kind |
| [STAMPS.md](STAMPS.md) | Page numbers, watermarks and drawn signatures on PDF pages |
| [REDACT.md](REDACT.md) | Redaction that takes text, pictures and lines out of PDFs |
| [PLUGINS.md](PLUGINS.md) | Optional engines (ffmpeg, LibreOffice, Tesseract) as separate packages |
| [VIEWER.md](VIEWER.md) | Looking at pictures, playing audio and video |
| [TRANSFER.md](TRANSFER.md) | Files between two devices on the same network: protocol and security |
| [formats.json](formats.json) | Draft registry of formats and converters, shared by Android and desktop |

## Ground rules

These hold for every feature. A change that breaks one needs its own discussion first.

1. **Offline only.** Nothing in FileKit talks to a server; what needs the internet goes through the user's browser. The one use of a network is [TRANSFER.md](TRANSFER.md): files between two devices on the same local network, started by hand, encrypted. On Android only the Transfer plugin has `android.permission.INTERNET`; the app and the other plugins never request it. On desktop only the crate `desktop/wlan` opens connections, and the CSP allows no remote source.
2. **The original file is never changed.** Every job writes a new file. Overwriting is an explicit option.
3. **Temporary files stay private.** Work happens in the app's private cache and is deleted when the job ends, fails or is cancelled.
4. **Both platforms, same behaviour.** A feature ships on Android and desktop in the same version, with the same options and the same defaults.
5. **English and Indonesian, light and dark.** Every screen and message exists in both languages and both themes.
6. **No Google Play.** Releases go to GitHub Releases only.
7. **No Gradle on Android.** `android/build.sh` builds everything, plugins included.

## Platforms

| | Android | Desktop |
|---|---|---|
| Minimum | Android 5.0 (API 21); making videos, 7Z, TAR, GZ, BZ2 and the Media and OCR plugins: Android 8.0 (API 26) | Windows 10, macOS 11, Linux with WebKitGTK 4.1 |
| Language | Kotlin, framework views only | Rust (Tauri 2) + vanilla JS |
| ABI | any for the app; `arm64-v8a` and `armeabi-v7a` (32-bit phones) for plugins with native code | x86_64, aarch64 (macOS) |
| Signing | debug key in `~/.android/debug.keystore`, shared by the app, all plugins and CI | unsigned for now |
