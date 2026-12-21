# Compression

Every file kind offers the same choices. Levels are named after **quality**, not
compression strength, so "High" always means "looks or sounds best".

| Mode | What it does |
|---|---|
| **High** | Small saving, no visible or audible loss |
| **Medium** (default) | Good balance for sharing |
| **Low** | Smallest file that is still usable |
| **Target size** | The user enters a size (e.g. 1 MB); FileKit searches for the highest quality that fits |
| **Custom** | Quality, resolution, bitrate and the other knobs below, set by hand |

Before the job runs, FileKit shows an **estimated output size** for each level, from a
quick sample (first pages, a 10-second clip, a downscaled image).

Two switches appear for every level:

- **Remove metadata** (EXIF/GPS, PDF author and producer, audio tags). Default: on.
- **Keep original.** Default: on; the result is a new file.

## Several kinds at once

Images, PDFs, audio and video selected together are compressed in one job, all at the same
level; Target size, Custom, greyscale and mono need a selection of one kind. Audio becomes M4A
(AAC) and video becomes MP4 (H.264 + AAC), without their metadata. A result that is not smaller
than its original is not kept.

## Presets

### Images (JPG, WEBP, AVIF, HEIC)

| | High | Medium | Low |
|---|---|---|---|
| Quality | 90 | 75 | 55 |
| Longest side | original | original | 1600 px |
| Chroma | 4:4:4 | 4:2:0 | 4:2:0 |

### Images (PNG)

| | High | Medium | Low |
|---|---|---|---|
| Method | lossless re-encode, max deflate | quantise to 256 colours | 256 colours + longest side 1600 px |

### PDF

Text, vectors and fonts are copied as they are; image objects are resampled and
recompressed. Unused objects and old revisions are dropped, and the original metadata
(Info and XMP) is removed unless Remove metadata is off.

| | High | Medium | Low |
|---|---|---|---|
| Image longest side (max) | 2200 px | 1600 px | 1200 px |
| Image JPEG quality | 85 | 70 | 50 |
| Extras | drop unused objects | | + optional greyscale |

PDF compression offers the three levels. Target size and Custom for PDF come later. Images
with masks, or in colour spaces other than DeviceRGB and DeviceGray, are left as they are.
Nothing else in the document changes, so links, comments, bookmarks and forms stay.
The desktop app also makes images with an RGB or grey colour profile smaller and keeps the
profile.

### Audio

| | High | Medium | Low |
|---|---|---|---|
| AAC / MP3 / Vorbis bitrate | 256 kbps | 128 kbps | 64 kbps |
| Opus bitrate | 160 kbps | 96 kbps | 48 kbps |
| Channels | original | original | mono (optional) |
| Sample rate | original | original | 32 kHz |

WAV output ignores the levels: it is always 16-bit PCM at the original sample rate and channels.
Mono at Low is a choice; the other levels keep the original channels. FLAC ignores the levels too.
Opus is always 48 kHz, and Vorbis on desktop is always stereo.

### Video

| | High | Medium | Low |
|---|---|---|---|
| Max resolution | 1080p | 720p | 480p |
| H.264 CRF (desktop / ffmpeg) | 20 | 26 | 32 |
| VP9 CRF for WebM (desktop / ffmpeg) | 30 | 35 | 40 |
| Animated GIF (at most) | 640 px wide, 15 fps | 480 px, 12 fps | 320 px, 8 fps |
| Bitrate (Android MediaCodec) | 0.10 bits/pixel/frame | 0.07 | 0.045 |
| Frame rate | original | original | max 30 fps |
| Audio | 160 kbps AAC | 128 kbps | 64 kbps |

On Android, MP4 is H.264 video with AAC audio, and the output bitrate is resolution × frame rate ×
the bits/pixel/frame value above. Trimming from a start and end point cuts both the video and the
audio to the same range. Audio extracted from a video uses the audio row of the Audio table above.

On desktop MP4, MKV and MOV hold H.264 with AAC, and WebM holds VP9 with Opus at the bitrates of the
Opus row. A GIF gets the 256 colours that fit the whole clip and has no sound.

On desktop the size limits the shorter side, like on Android. High copies the sound of a video as it
is when it is AAC already and nothing is trimmed. The place, title and other metadata of a video are
left out. A file that cannot be read to its end still gives a result, with a warning, and the
original then never goes to the trash.

### Archives

For archives the labels change to **Fastest / Normal / Smallest**, because there is no
quality to lose.

| | Fastest | Normal | Smallest |
|---|---|---|---|
| ZIP deflate level | 1 | 6 | 9 |
| 7Z LZMA2 preset | 1 | 5 | 9 |

TAR.GZ uses the ZIP levels and TAR.XZ the 7Z presets. The dictionary is at most 32 MB on desktop and
at most 8 MB on Android, because packing needs about 11 times as much memory. A 7Z password is
turned into a key with 2^19 rounds of SHA-256, like 7-Zip does.

## Target size

1. Run the Medium preset on a sample and estimate the full size.
2. Binary-search the main knob (quality, bitrate or dpi) within the Low…High range, at most 6 tries,
   on the sample.
3. Run the full job with the best setting; if the result is still too big, step down once more.
4. If even Low (plus the smallest resolution step) cannot reach the target, say so and offer the
   smallest result anyway.

## Custom

The option schema per kind (ids used in `formats.json`):

| Schema | Knobs |
|---|---|
| `image-quality` | quality 1–100, longest side, format-specific (chroma, lossless WEBP) |
| `png-quality` | colours (2–256 or full), longest side |
| `pdf-quality` | dpi, JPEG quality, greyscale |
| `audio-quality` | bitrate, channels, sample rate |
| `video-quality` | max resolution, CRF or bitrate, frame rate, audio bitrate |
| `archive-level` | level, password (ZIP AES-256 / 7Z AES-256) |
