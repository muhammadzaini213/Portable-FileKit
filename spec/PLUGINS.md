# Plugins

Heavy engines are optional plugins, so the core app stays small and people install only
what they use. Plugins add edges to the format graph ([CONVERSIONS.md](CONVERSIONS.md)).

| Plugin | Package id | Size (arm64) | Adds | When |
|---|---|---|---|---|
| Core (not a plugin) | `id.filekit.app` | ~10 MB | file manager, PDF tools, JPG/PNG/WEBP, ZIP/7Z/TAR, AAC/M4A, MP4 | v0.2–v0.6 |
| Media | `id.filekit.app.plugin.media` | ~20 MB | ffmpeg: MP3, OGG, Opus, FLAC, WEBM, MKV, MOV, GIF, HEIC/AVIF encode | v0.7 |
| Office | `id.filekit.app.plugin.office` | ~140 MB | LibreOfficeKit + fonts: Office → PDF, Office ↔ Office | after v1.0 |
| OCR | `id.filekit.app.plugin.ocr` | ~25 MB | Tesseract + English and Indonesian models | after v1.0 |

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

The plugin still shows in system Settings → Apps, labelled "FileKit Office (plugin)" with the
FileKit icon.

### Manifest

```xml
<manifest package="id.filekit.app.plugin.office">
    <permission android:name="id.filekit.permission.PLUGIN"
        android:protectionLevel="signature" />
    <application android:label="@string/plugin_label" android:icon="@drawable/ic_plugin">
        <service android:name=".OfficeService"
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
- Protocol: a `Messenger` with `Bundle` messages: `describe` (converters, versions), `run` (job id,
  input URIs, output URI, options), `progress`, `cancel`, `done` / `error`.
- The plugin runs in its own process: a crash or out-of-memory in ffmpeg or LibreOffice does not take
  FileKit down; the job fails with a clear message.

### Discovery and versions

- On start and on every resume, FileKit queries services for `id.filekit.action.PLUGIN`, reads
  `id.filekit.plugin.api` and the converter list, and rebuilds the graph.
- A plugin whose `plugin.api` differs from the app's is listed as "Needs update" and its edges stay locked.
- Plugins use the same `vMAJOR.MINOR.PATCH+BUILD_COUNT` versioning, with their own `BUILD_COUNT`
  as `versionCode`.

### User flow

1. The user picks a target that needs a plugin; it shows a lock and "Needs the Office plugin · 140 MB".
2. Tapping it opens a sheet: what the plugin does, its size, "Works offline, no internet permission",
   and the three buttons above.
3. Android installs the APK. Its **Open** button is disabled (nothing to open), so the sheet says:
   "When it's done, tap Done and come back to FileKit."
4. Back in FileKit, the plugin is detected and **the pending conversion continues by itself**.
   With "Install from file", FileKit gets the install result directly and continues without the
   user switching apps.
5. **Settings → Plugins** lists installed plugins (version, size, compatible or not), offers
   **Remove** (system uninstall screen), **Check for updates** (opens Releases in the browser),
   and **Remove all plugins** (plugins stay behind if FileKit itself is uninstalled).

## Desktop

1. **Use what is installed first:** LibreOffice (`soffice`), `ffmpeg`, `tesseract` on `PATH` or in
   their usual install folders. If found, the edges unlock with no download.
2. Otherwise the same sheet offers **Download in browser** (a `.fkplugin` file) and **Import plugin**.
3. A `.fkplugin` is a ZIP with `plugin.json` (id, version, `plugin.api`, platform, converters), the
   binaries, and `plugin.sig`: an ed25519 signature over the other files. FileKit checks it against
   the public key built into the app, then unpacks it into its data folder.
4. Plugin binaries run as separate processes (Tauri sidecars), never loaded into the app process.

## Release assets

| Asset | Platform |
|---|---|
| `FileKit.apk` | Android core |
| `FileKit-Media.apk`, `FileKit-Office.apk`, `FileKit-OCR.apk` | Android plugins |
| `FileKit-Media-<os>-<arch>.fkplugin`, … | desktop plugins |

The website's download cards list the plugins under each platform.
