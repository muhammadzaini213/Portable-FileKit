# Contributing to FileKit

Thanks for helping! Bug reports, ideas and pull requests are all welcome. Please follow the [Code of Conduct](CODE_OF_CONDUCT.md). Report security problems privately as described in [SECURITY.md](SECURITY.md), not in public issues.

## Reporting bugs and ideas

Every change starts with an [issue](https://github.com/muhammadzaini213/Portable-FileKit/issues/new/choose), bugs included. Use the **Bug report** or **Feature request** form and include:

- the FileKit version (the release tag, e.g. `v0.1.0+1`),
- the device: Android version and phone model, or the desktop OS,
- what you did, what you expected, and what happened,
- a screenshot or the error text, if there is one.

Do not attach private or proprietary files; describe them instead (type, size, page count).

Planned work is tracked in [milestones](https://github.com/muhammadzaini213/Portable-FileKit/milestones), one per version, with the details in [`spec/`](spec/).

## Labels

Every issue and pull request gets at least:

| Group | Labels |
|---|---|
| Type | `bug`, `enhancement`, `documentation` |
| Platform / scope | `android`, `desktop`, `website`, `plugin`, `spec`, `ci`, `versioning` |
| Area | `file-manager`, `job-engine`, `conversion`, `compression`, `pdf`, `image`, `media`, `archive`, `office`, `ocr`, `ui`, `i18n`, `security` |

A pull request copies the labels and milestone of the issue it closes.

## Project layout

| Part | Path | Language |
| --- | --- | --- |
| Android app | `android/` | Kotlin, framework views only, no Gradle, API 21+ (`android/tests/api/` finds calls that are too new) |
| Desktop app | `desktop/src-tauri/` | Rust (Tauri 2) |
| Desktop UI | `desktop/index.html`, `desktop/src/` | vanilla JS + Vite |
| Website | `docs/index.html` | one static HTML file (GitHub Pages) |
| Versioning | `VERSION`, `scripts/version.py` | Python 3, standard library |

## Development setup

```bash
git clone https://github.com/muhammadzaini213/Portable-FileKit.git
cd Portable-FileKit
mise install                       # JDK 21, Node 22, Kotlin 2.5 from mise.toml

# Android APK (Android SDK build-tools 34 + platform 34 in ANDROID_HOME)
cd android && ./build.sh && cd ..

# Desktop app (Node, Rust and the Tauri system packages)
cd desktop && npm install && npm run tauri dev
```

## Guidelines

- **Keep dependencies out.** The Android app uses only the Android framework and the Kotlin standard library (no AndroidX, no Gradle). The desktop backend uses `tauri` and `serde`. Archive support uses pure-Java jars vendored in `android/libs/` (see `android/libs/NOTICE.md`), dexed by `android/build.sh`. Ask in an issue before adding any other dependency.
- **Keep both apps in step.** A new file feature goes into `android/src/id/filekit/app/core/` and `desktop/src-tauri/src/` together, with the UI kept thin on both sides. Update the platform table in `docs/index.html`.
- **Never edit a version by hand.** Use `scripts/version.py` as described under Pull requests; it keeps `VERSION`, `tauri.conf.json`, `Cargo.toml`, `package.json` and the Android build in sync. Format: `vMAJOR.MINOR.PATCH+BUILD_COUNT`.
- **Keep the style.** Match the code around your change; the UI uses the gold `#fed001` on dark `#1b1b1b` / `#2d2d2d` palette (see the Brand table in the README).
- **Handle files safely.** Never follow `../` paths out of an archive, never delete without the user asking, and show errors instead of failing silently.

## Pull requests

1. Find or open the issue first.
2. Create a branch from `main`: `feat/…`, `fix/…`, `docs/…`, `ci/…` or `chore/…` (for example `feat/zip-extract`).
3. Make focused commits in the Conventional Commits style (`feat(pdf): merge PDFs`, `fix(android): …`).
4. **Bump the version in the pull request** with `scripts/version.py`, then run `python3 scripts/version.py check`:

   | Situation | Command |
   |---|---|
   | First pull request of a milestone `vX.Y.0` | `python3 scripts/version.py set X.Y.0` |
   | Any later pull request in that milestone (features, fixes, docs, CI) | `python3 scripts/version.py bump build` |
   | Fix for an already released version, before the next milestone starts | `python3 scripts/version.py bump patch` |

   `BUILD_COUNT` goes up with every merged pull request and never resets.
5. Update the README, the matching `spec/` file and the website if behaviour changed.
6. Open the pull request against `main` with the labels, the milestone and `Closes #n`, and describe how you tested it. The template has a checklist.

`main` only accepts changes through pull requests.

## License

By contributing, you agree that your contributions are licensed under the [GNU General Public License v3.0 or later](LICENSE).
