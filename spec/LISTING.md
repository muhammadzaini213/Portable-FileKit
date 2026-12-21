# Store listing: Obtainium and F-Droid

FileKit is not on Google Play. It is released on GitHub, and can be followed from there by
Obtainium today. F-Droid is prepared but not submitted.

## Obtainium

Obtainium installs and updates apps straight from their GitHub releases.

1. In Obtainium, tap **Add App** and paste `https://github.com/muhammadzaini213/Portable-FileKit`.
   On a phone with Obtainium, the link `obtainium://add/https://github.com/muhammadzaini213/Portable-FileKit`
   (the button on the project site) fills it in.
2. Every release carries two APKs, the app and the Media plugin. To follow only the app, set
   **Filter APKs by regular expression** to `^FileKit\.apk$`. Add the plugin as a second app
   with `^FileKit-Media\.apk$`.

Tags look like `v1.11.0+39`; the APK's versionName is `1.11.0` and its versionCode `39`.

## F-Droid

The listing lives in `fastlane/metadata/android/<lang>/` (English and Indonesian): title, short
and full description, an icon, six phone screenshots and a changelog per versionCode
(`changelogs/39.txt`). `scripts/check-listing.sh` checks it against F-Droid's limits in CI.
Add a changelog for each release; CI only notes it when one is missing.

F-Droid builds from source and signs with its own key, so its APK cannot update the GitHub one
(and the other way round) unless the build is made reproducible.

### What the build needs

- **No Gradle.** `android/build.sh` calls the SDK tools itself. `SIGN=0 ./build.sh` leaves an
  unsigned `build/FileKit-aligned.apk` for F-Droid to sign.
- **Kotlin compiler 2.5.0**, the zip from JetBrains' GitHub release (CI pins its sha256).
- **Build tools 34.0.0 and platform android-34.**
- **Five pure-Java jars in `android/libs`.** F-Droid's scanner refuses jars in the source.
  `android/libs/verify.sh fetch DIR` downloads them from Maven Central and checks them against
  the sha256 of ours; CI runs `verify.sh` so both stay the same.

### Draft recipe for fdroiddata

```yaml
Categories:
  - System
License: GPL-3.0-only
SourceCode: https://github.com/muhammadzaini213/Portable-FileKit
IssueTracker: https://github.com/muhammadzaini213/Portable-FileKit/issues
Changelog: https://github.com/muhammadzaini213/Portable-FileKit/releases

AutoName: FileKit

RepoType: git
Repo: https://github.com/muhammadzaini213/Portable-FileKit.git

Builds:
  - versionName: 1.11.0
    versionCode: 39
    commit: v1.11.0+39
    subdir: android
    sudo:
      - apt-get update
      - apt-get install -y openjdk-21-jdk-headless zip unzip curl
    scandelete:
      - android/libs
    prebuild:
      - libs/verify.sh fetch libs
    build:
      - curl -fsSL -o /tmp/kotlin.zip https://github.com/JetBrains/kotlin/releases/download/v2.5.0/kotlin-compiler-2.5.0.zip
      - echo "eed3e0c994d7588d27f74e80c5623a97118006d78ed2c5bb756af97903815a27  /tmp/kotlin.zip" | sha256sum -c
      - unzip -q /tmp/kotlin.zip -d /tmp/kotlin
      - KOTLIN_HOME=/tmp/kotlin/kotlinc SIGN=0 ./build.sh
    output: build/FileKit-aligned.apk

AutoUpdateMode: Version
UpdateCheckMode: Tags ^v[0-9.]+\+[0-9]+$
CurrentVersion: 1.11.0
CurrentVersionCode: 39
```

### Open questions before submitting

- Whether F-Droid accepts the Kotlin compiler zip from GitHub, or wants it from a srclib.
- `MANAGE_EXTERNAL_STORAGE` and `REQUEST_INSTALL_PACKAGES` (plugins) need a line in the
  description. F-Droid allows both but reviewers ask why.
- The Media plugin carries ffmpeg built in CI; it would be a second F-Droid app with its own
  recipe (ffmpeg from source), so it stays on GitHub for now.
