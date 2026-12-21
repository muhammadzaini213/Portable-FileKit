# User guide source

`build.py` makes `docs/FileKit-User-Guide.pdf` (English) and `docs/FileKit-Panduan-Pengguna.pdf`
(Indonesian) with ReportLab. Labels come from `android/res/values*/strings.xml`, so the guide
quotes them exactly.

| File | Content |
|---|---|
| `build.py` | the text, in both languages |
| `labels.py` | reads the app's strings |
| `manual_kit.py` | page layout |
| `sample_data.py` | makes the files shown in the screenshots |
| `shots.py` | takes the screenshots from an emulator |

## Rebuild

```bash
python3 -m venv /tmp/guide-venv && /tmp/guide-venv/bin/pip install reportlab pillow

# 1. screenshots: emulator 1080x2400 with FileKit, the Media plugin and file access; adb on PATH
python3 shots.py en <shots-en> <data>          # all screens except the two below, about 5 minutes
adb uninstall id.filekit.app.plugin.media
python3 shots.py en <shots-en> <data> light locked
adb shell appops set id.filekit.app MANAGE_EXTERNAL_STORAGE deny
python3 shots.py en <shots-en> <data> light permission

# 2. the PDF; repeat both steps with "id"
/tmp/guide-venv/bin/python build.py en <shots-en> <cover.png> ../../FileKit-User-Guide.pdf
```

- `<data>` is made by `sample_data.py`: `clouds.jpg`, `provence.jpg`, `monument-valley.jpg`,
  `budget.pdf`, `trip-report.pdf` (5 pages), `documents.zip`, `voice-note.wav` and
  `valley-walk.mp4`. The photos are Ubuntu 24.04 wallpapers (CC BY-SA 4.0), credited in the guide.
- `shots.py` empties FileKit's history and trash and replaces `Download/Trip` on the emulator.
  Do not run it on your own phone.
- Fonts: Noto Serif, Noto Serif Display, Lato and DejaVu Sans.
- For a new edition, change the edition, the date and the version of the Media plugin in `build.py`.
