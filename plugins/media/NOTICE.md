# Third-party code in the Media plugin

| Component | Version | Licence | Source |
|---|---|---|---|
| FFmpeg (the `ffmpeg` program, as `lib/<abi>/libffmpeg.so`) | 8.0.4 | LGPL v3 (`--enable-version3`, no GPL-only parts) | https://ffmpeg.org/releases/ffmpeg-8.0.4.tar.xz |
| LAME (MP3 encoder, linked into ffmpeg) | 3.100 | LGPL v2 or later | https://downloads.sourceforge.net/project/lame/lame/3.100/lame-3.100.tar.gz |

- Both are built unmodified by [`native/build-ffmpeg.sh`](native/build-ffmpeg.sh), which pins the
  sources by SHA-256 and lists every configure option, so anyone can rebuild the same binary.
- The licence texts ship inside the APK under `licenses/`.
- FileKit itself is GPL-3.0-or-later, which is compatible with both.
