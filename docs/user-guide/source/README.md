# User guide source

`build.py` makes `docs/FileKit-User-Guide.pdf` (English) and `docs/FileKit-Panduan-Pengguna.pdf`
(Indonesian) with ReportLab. Labels come from `android/res/values*/strings.xml`, so the guide
quotes them exactly.

| File | Content |
|---|---|
| `build.py` | the text, in both languages |
| `labels.py` | reads the strings of the app and the Viewer plugin |
| `manual_kit.py` | page layout |
| `sample_data.py` | makes the files shown in the screenshots |
| `sample_book.py` | makes the EPUB among them |
| `shots.py` | takes the screenshots from an emulator |
| `desktop/` | the two pictures of the desktop app, from the screenshots of `desktop/tests/ui.sh` |

## Rebuild

The workflow [Guide screenshots](../../../.github/workflows/guide.yml) builds FileKit and its plugins, runs them on
an emulator in both languages and keeps the pictures for 14 days. It runs for every pull request that changes a
screen, or by hand:

```bash
gh workflow run guide.yml --ref <branch>
gh run download <run> -n guide-en -D <shots-en>      # and guide-id

python3 -m venv /tmp/guide-venv && /tmp/guide-venv/bin/pip install reportlab pillow
/tmp/guide-venv/bin/python build.py en <shots-en> <cover.png> ../../FileKit-User-Guide.pdf
/tmp/guide-venv/bin/python build.py id <shots-id> <cover.png> ../../FileKit-Panduan-Pengguna.pdf
```

- `<cover.png>` is a crop of `monument-valley.jpg` from `sample_data.py`, 1500 × 750.
- The photos are Ubuntu 24.04 wallpapers (CC BY-SA 4.0), credited in the guide. Names, addresses and codes in the
  sample files are made up.
- `shots.py` empties FileKit's history and trash and replaces `Download/Trip` on the emulator.
  Do not run it on your own phone.
- A step that does not find its button prints `FAILED`, keeps a picture of the screen, and fails the workflow.
- Fonts: Noto Serif, Noto Serif Display, Lato and DejaVu Sans.
- For a new edition, change the edition and the date in `build.py`, and look at every page: the numbered markers on
  the pictures have fixed places.
