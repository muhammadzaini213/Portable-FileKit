# Conversions

Every conversion in FileKit comes from one **format graph**. Formats are nodes;
converters are edges. The user picks a file, FileKit shows every format it can reach,
and a planner picks the path.

## Formats and converters

The registry lives in [formats.json](formats.json) and is shared by Android and desktop.

A **format** has an id, extensions, MIME types and a kind
(`image`, `audio`, `video`, `document`, `office`, `archive`, `text`).

A **converter** (edge) has:

| Field | Meaning |
|---|---|
| `from`, `to` | format ids or a hub (see below) |
| `engine` | what does the work: `android-framework`, `pdfbox`, `ffmpeg`, `libreoffice`, … |
| `lossy` | `true` if quality can drop on this edge |
| `cost` | relative speed, used to break ties |
| `platforms` | `android`, `desktop` |
| `plugin` | plugin id if the edge needs one, else absent |
| `options` | option schema id, e.g. `image-quality` ([COMPRESSION.md](COMPRESSION.md)) |

At start-up each app keeps the edges whose `platforms` include itself and whose `plugin`
is installed. Edges that need a missing plugin stay in the graph as **locked**.

## Hubs

Inside one kind, every readable format decodes into a hub and every writable format
encodes from it, so any-to-any works without listing every pair.

| Hub | Kind | Decoded from | Encoded to |
|---|---|---|---|
| `bitmap` | image | JPG, PNG, WEBP, HEIC/HEIF, AVIF, GIF (first frame), BMP, TIFF, ICO, SVG (rasterised) | JPG, PNG, WEBP, BMP, TIFF, ICO, GIF; HEIC (Android 9+) and AVIF (Android 14+) when the phone has the encoder, on desktop with the Media plugin |
| `pcm` | audio | MP3, AAC/M4A, OGG, Opus, FLAC, WAV, AMR, WMA, AIFF | AAC/M4A, WAV; MP3, OGG, Opus, FLAC with the Media plugin |
| `frames` | video | MP4, MKV, MOV, WEBM, AVI, 3GP, FLV | MP4 (H.264); H.265, WEBM (VP9/AV1), MKV, MOV, GIF with the Media plugin; the desktop app makes MKV, MOV, WEBM and GIF itself |
| `tree` | archive | ZIP, 7Z, TAR, TAR.GZ, TAR.XZ, GZ, BZ2 (Android 5 to 7: only ZIP) | ZIP (optional AES), 7Z, TAR.GZ, TAR.XZ |

Decoding is listed per platform in `formats.json`: for example AVIF decode needs
Android 12 (API 31), HEIC decode needs Android 9 (API 28). The desktop app has no decoder for
either yet (#78).

## Cross-kind edges

| From | To | Notes |
|---|---|---|
| images (one or many) | PDF | one image per page, page size options |
| PDF | images | one file per page, DPI option |
| PDF | TXT | text extraction only |
| TXT, MD, HTML | PDF | |
| video | audio | extract the audio track |
| video | GIF, images | Media plugin; frames after v1.0 |
| GIF | video | Media plugin |
| Office (DOCX, DOC, ODT, RTF, XLSX, XLS, ODS, CSV, PPTX, PPT, ODP) | PDF, and to each other within the same family | desktop only, with the LibreOffice that is installed (to PDF since v1.6, within the family since vX.Y); no Office on Android |

**Not supported on purpose:** PDF → DOCX / XLSX / PPTX, and anything RAR.

## Path planning

1. Collect every format reachable from the input format through unlocked **and** locked edges.
2. For each target, find the best path with Dijkstra over edge weights:
   `weight = 1000 × lossy + cost`. A path with fewer lossy edges always wins; speed breaks ties.
3. A path through a locked edge is shown with a lock and the plugin name
   ("Needs the Media plugin · 13 MB"). Picking it opens the plugin sheet ([PLUGINS.md](PLUGINS.md)).
4. Same-format "conversion" is not offered; use Compress instead.

### Warnings

The planner shows a note before the job starts when:

| Case | Message (EN) |
|---|---|
| any lossy edge on the path | "Some quality is lost in this conversion." |
| lossy → lossless (MP3 → FLAC, JPG → PNG) | "Quality won't improve; the file only gets bigger." |
| transparency dropped (PNG → JPG) | "Transparent areas become white." |
| animation dropped (GIF → PNG) | "Only the first frame is kept." |
| more than one file out (PDF → images) | "Creates one file per page." |

## Jobs

Every tool, conversion or not, runs as a job.

```
input files ─► options ─► plan ─► run (background, progress, cancel) ─► output files ─► history
```

- **Input:** one or many files; batch jobs apply the same options to each file.
- **Workspace:** a fresh folder in the app's private cache per job, deleted afterwards.
- **Output:** a new file next to the original by default (`name (converted).ext`),
  or a folder the user picks. Never overwrites unless asked.
- **Progress:** per file and overall; cancel stops the engine and deletes partial output.
- **History:** tool, inputs, outputs, options, time, result. Kept until the user clears it.
- **Errors:** shown in plain words with the file name; one failing file does not stop a batch.
