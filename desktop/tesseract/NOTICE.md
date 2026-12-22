# Third-party program in FileKit for desktop: OCR

FileKit runs `filekit-tesseract`, a separate program, to read the text of scanned pages.

| Component | Version | Licence | Source |
|---|---|---|---|
| Tesseract | 5.5.5 | Apache-2.0 | https://github.com/tesseract-ocr/tesseract/archive/refs/tags/5.5.5.tar.gz |
| Leptonica (linked into tesseract) | 1.87.0 | BSD 2-clause | https://github.com/DanBloomberg/leptonica/releases/download/1.87.0/leptonica-1.87.0.tar.gz |
| tessdata_fast `eng` and `ind` models | 4.1.0 | Apache-2.0 | https://github.com/tesseract-ocr/tessdata_fast/tree/4.1.0 |
| zlib (Windows only, linked in; Linux and macOS use the system's) | from Ubuntu's `libz-mingw-w64-dev` | zlib licence | https://zlib.net |

All are built by
[`desktop/tesseract/build.sh`](https://github.com/muhammadzaini213/Portable-FileKit/blob/main/desktop/tesseract/build.sh),
which pins the sources and models by SHA-256 and lists every option, so anyone can build the same
program. The only change to the sources is the case of one library name (`Ws2_32` to `ws2_32`)
for the Windows cross-build. The Tesseract and Leptonica licence texts are in `licenses/` next to this file.
