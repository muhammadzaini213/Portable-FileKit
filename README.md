# Portable FileKit

Manage, compress and convert files. Two apps share one repo:

| Folder | Platform | Stack |
|---|---|---|
| [`android/`](android/) | Android 8.0+ (API 26) | Native Kotlin, framework views only, **no Gradle** |
| [`desktop/`](desktop/) | Linux, Windows, macOS | Tauri 2 (Rust) + vanilla JS (Vite) |
| [`docs/`](docs/) | Website (GitHub Pages) | One static HTML file |

> Status: scaffold. Both apps can browse folders; compress and convert are not built yet.

## Android

The app uses only `android.jar` and the Kotlin standard library (no AndroidX), so a
plain shell script can build it: [`android/build.sh`](android/build.sh) runs
`aapt2 → javac (R.java) → kotlinc → d8 → zipalign → apksigner`.

Needs:

- Android SDK with `build-tools;34.0.0` and `platforms;android-34`
  (`ANDROID_HOME`, default `~/SDKs/android`)
- JDK 17+ (`javac`, `jar`, `keytool`)
- Kotlin compiler (`kotlinc` on `PATH`, or `KOTLIN_HOME`), e.g. `mise use kotlin@2`

```bash
cd android
./build.sh          # build/FileKit-debug.apk
./build.sh install  # adb install
./build.sh run      # install and launch
./build.sh clean
```

On Android 11+ the app asks for **All files access** (`MANAGE_EXTERNAL_STORAGE`),
which a file manager needs to browse shared storage.

## Desktop

Needs Node 20+, Rust (stable) and the
[Tauri system dependencies](https://v2.tauri.app/start/prerequisites/)
(on Linux: `webkit2gtk-4.1`, `libayatana-appindicator3` / `librsvg2`).

```bash
cd desktop
npm install
npm run tauri dev     # run with hot reload
npm run tauri build   # installers in src-tauri/target/release/bundle
```

The icons in `src-tauri/icons/` are placeholders. To make a full icon set (including
`.ico` and `.icns`) from one 1024×1024 PNG: `npm run tauri icon path/to/icon.png`.

## Website

[`docs/index.html`](docs/index.html) is the project site. To publish it: repository
**Settings → Pages → Deploy from a branch → `main` / `/docs`**. It will be served at
`https://muhammadzaini213.github.io/Portable-FileKit/`.

## Versioning

Format **`vMAJOR.MINOR.PATCH+BUILD_COUNT`**, for example `v1.4.2+37`. The single
source of truth is [`VERSION`](VERSION) (`0.1.0+1` now). Never edit a version by hand:

```bash
python3 scripts/version.py bump patch   # or minor, major, build
python3 scripts/version.py check        # every manifest matches VERSION
python3 scripts/version.py tag          # v0.1.0+1
```

- MAJOR: breaking change. MINOR: new feature. PATCH: fixes only.
- BUILD_COUNT goes up by 1 on every bump and never resets.
- Android: `versionName` = `MAJOR.MINOR.PATCH`, `versionCode` = `BUILD_COUNT`
  (read by `android/build.sh`).
- `tauri.conf.json`, `Cargo.toml`, `package.json`: `MAJOR.MINOR.PATCH`.
- Git tags and GitHub releases: the full `v…+…`.

## Brand

Dark-gold house style, shared with [KeyDeck](https://muhammadzaini213.github.io/Portable-Keydeck/).

| Token | Value | Use |
|---|---|---|
| Gold (accent) | `#fed001` | wordmark, primary button, current path, highlights |
| Gold tint | `#3a3200` | icon tiles, selected rows |
| Page | `#1b1b1b` | background |
| Panel | `#2d2d2d` | cards, toolbar |
| Panel 2 / border | `#3a3a3a` / `#4a4a4a` | buttons, separators |
| Text / muted | `#f2f2f2` / `#9a9a9a` | body copy, labels |

The colors live in `android/res/values/colors.xml`, `desktop/src/style.css` and
the `<style>` block of `docs/index.html`.

## Layout

```
android/
  AndroidManifest.xml
  build.sh                     Gradle-free build
  res/                         strings, theme, colors, vector launcher icon
  src/id/filekit/app/
    MainActivity.kt            permission + folder browser screen
    core/                      file access, no Android UI (FileEntry, FileRepository)
    ui/                        list adapter
desktop/
  index.html, src/             frontend (vanilla JS)
  src-tauri/
    src/lib.rs                 app setup, commands registered here
    src/fs.rs                  file system commands (list_dir)
    tauri.conf.json            identifier id.filekit.app
scripts/version.py             bump / sync / check the version
VERSION                        MAJOR.MINOR.PATCH+BUILD_COUNT
docs/
  index.html                   GitHub Pages site (downloads come from the latest release)
  icon.png
```

New file features go in `android/.../core/` and `desktop/src-tauri/src/` so both UIs
stay thin.
