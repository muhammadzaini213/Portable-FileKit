#!/usr/bin/env bash
# OCR from end to end on this computer, without a phone: a picture of known words →
# tesseract, called the way the OCR plugin calls it (a PGM in, a text-only PDF and a TXT out) →
# FileKit's text-layer code over a page → pdftotext must find the words.
#
# Usage: tests/ocr/run.sh [tessdata-dir] [out-dir]
#   tessdata-dir  the models the plugin ships (default: ../plugins/ocr/native/out/assets/tessdata)
#   out-dir       keeps the picture, the text and the searchable PDF (default: build/ocr)
#
# Needs a built app (../../build.sh), tesseract, ImageMagick and pdftotext. GitHub Actions
# runs it (.github/workflows/android.yml); the plugin's own tesseract is built for phones only.
set -euo pipefail

cd "$(dirname "$0")/../.."
TESSDATA="$(cd "${1:-../plugins/ocr/native/out/assets/tessdata}" && pwd)"
OUT="$(mkdir -p "${2:-build/ocr}" && cd "${2:-build/ocr}" && pwd)"
ENGLISH="FileKit reads scanned pages"
INDONESIAN="Dokumen ini bisa dicari"

convert -size 1800x520 xc:white -font DejaVu-Sans -pointsize 64 -fill black \
    -annotate +80+170 "$ENGLISH" -annotate +80+330 "$INDONESIAN" -colorspace Gray "$OUT/page.pgm"
# The same arguments as plugins/ocr/src/.../Tesseract.kt (Commands.recognize).
tesseract "$OUT/page.pgm" "$OUT/page" --tessdata-dir "$TESSDATA" -l eng+ind --oem 1 --dpi 300 \
    -c tessedit_create_pdf=1 -c textonly_pdf=1 -c tessedit_create_txt=1
echo "--- tesseract read:"; cat "$OUT/page.txt"
for word in $ENGLISH $INDONESIAN; do
    grep -qiw -- "$word" "$OUT/page.txt" || { echo "error: tesseract did not read '$word'" >&2; exit 1; }
done
# No picture in the layer: only text is laid over the page.
! grep -aq "/Subtype */Image" "$OUT/page.pdf" || { echo "error: the text layer holds a picture" >&2; exit 1; }

FILEKIT_OCR_LAYER="$OUT/page.pdf" FILEKIT_OCR_WORDS="$ENGLISH $INDONESIAN" FILEKIT_OCR_OUT="$OUT/searchable.pdf" \
    tests/jvm/run.sh | tee "$OUT/checks.txt"
grep -q "^pass pdftotext finds the words" "$OUT/checks.txt" || { echo "error: the end-to-end check did not run" >&2; exit 1; }
echo "--- pdftotext on the searchable page:"; pdftotext "$OUT/searchable.pdf" -
