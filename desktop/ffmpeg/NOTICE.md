# Third-party program in FileKit for desktop

FileKit runs `filekit-ffmpeg`, a separate program, to work with audio and video.

| Component | Version | Licence | Source |
|---|---|---|---|
| FFmpeg | 8.0.4 | GPL v3 (built with `--enable-gpl --enable-version3`) | https://ffmpeg.org/releases/ffmpeg-8.0.4.tar.xz |
| x264 (H.264 encoder) | commit `b35605ace3ddf7c1a5d67a2eb553f034aef41d55` | GPL v2 or later | https://code.videolan.org/videolan/x264 |
| LAME (MP3 encoder) | 3.100 | LGPL v2 or later | https://downloads.sourceforge.net/project/lame/lame/3.100/lame-3.100.tar.gz |

All three are built unmodified by
[`desktop/ffmpeg/build.sh`](https://github.com/muhammadzaini213/Portable-FileKit/blob/main/desktop/ffmpeg/build.sh),
which pins the sources and lists every option, so anyone can build the same program.
The GPL v3 text: https://github.com/muhammadzaini213/Portable-FileKit/blob/main/LICENSE
