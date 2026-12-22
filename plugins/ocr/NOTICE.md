# Third-party code in the OCR plugin

| Component | Version | Licence | Source |
|---|---|---|---|
| Tesseract (the `tesseract` program, as `lib/<abi>/libtesseract.so`) | 5.5.5 | Apache-2.0 | https://github.com/tesseract-ocr/tesseract/archive/refs/tags/5.5.5.tar.gz |
| Leptonica (image library, linked into tesseract) | 1.87.0 | BSD 2-clause | https://github.com/DanBloomberg/leptonica/releases/download/1.87.0/leptonica-1.87.0.tar.gz |
| tessdata_fast `eng` and `ind` models (`assets/tessdata/`) | 4.1.0 | Apache-2.0 | https://github.com/tesseract-ocr/tessdata_fast/tree/4.1.0 |

- The code is used unmodified. [`native/build-tesseract.sh`](native/build-tesseract.sh) pins the
  sources by SHA-256 and lists every build option, so anyone can rebuild the same binary. The one
  change is to tesseract's `CMakeLists.txt`: it drops the Android-only request for Google's
  cpu_features, which only 32-bit ARM uses.
- zlib is not bundled: tesseract uses the `libz.so` that every Android phone has.
- The licence texts ship inside the APK under `licenses/`.
- FileKit itself is GPL-3.0-or-later, which is compatible with all of them.
