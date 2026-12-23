#!/usr/bin/env bash
# Uses the real app like a person would (keyboard and mouse), checks the result on disk and
# takes a screenshot of every page. Needs an X display with nothing else on it (xvfb-run),
# openbox, xdotool, x11-utils, poppler-utils, p7zip-full, ffmpeg, ImageMagick, fonts-dejavu-core and
# LibreOffice in /usr/lib/libreoffice, but not on the PATH: the test finds it missing first.
#
# Usage: ui.sh APP OUTPUT_FOLDER
set -euo pipefail

app=$(realpath "$1")
mkdir -p "$2"
out=$(realpath "$2")
work=$(mktemp -d)
export HOME="$work/home" XDG_CONFIG_HOME="$work/config" XDG_DATA_HOME="$work/data" XDG_CACHE_HOME="$work/cache"
mkdir -p "$work/bin" "$HOME"/{Documents,Pictures,Music} "$XDG_CONFIG_HOME" "$XDG_DATA_HOME" "$XDG_CACHE_HOME"
printf 'XDG_DOCUMENTS_DIR="$HOME/Documents"\nXDG_PICTURES_DIR="$HOME/Pictures"\nXDG_MUSIC_DIR="$HOME/Music"\n' > "$XDG_CONFIG_HOME/user-dirs.dirs"
ln -s "$HOME/Documents" "$HOME/Linked"
# An installed tesseract that is never used: Settings lists it next to FileKit's own (10-settings).
printf '#!/bin/sh\nexit 1\n' > "$work/bin/tesseract"; chmod +x "$work/bin/tesseract"
convert -size 1200x900 plasma:navy-gold -quality 96 "$HOME/photo.jpg"
echo "Hello" > "$HOME/report.txt"
convert -size 1200x900 plasma:red-blue -quality 96 "$HOME/Pictures/scan-1.jpg"
convert -size 600x800 xc:none -fill darkgreen -draw 'circle 300,400 300,150' "$HOME/Pictures/scan-2.png"
convert -size 900x1200 plasma:green-yellow -quality 96 "$HOME/Pictures/scan-3.jpg"
office=/usr/lib/libreoffice/program/soffice
! command -v soffice libreoffice || { echo "LibreOffice must not be on the PATH"; exit 1; }
"$office" "-env:UserInstallation=file://$work/office" --headless --convert-to docx --outdir "$work" "$HOME/report.txt" >/dev/null
[[ -s $work/report.docx ]]
ffmpeg -v error -f lavfi -i testsrc=size=1280x720:rate=30:duration=4 -f lavfi -i sine=duration=4 \
    -pix_fmt yuv420p -metadata title=Secret "$HOME/Music/clip.mp4"
ffmpeg -v error -f lavfi -i sine=duration=3 "$HOME/Music/song.wav"

pids=()
cleanup() {
    kill "${pids[@]}" 2>/dev/null || true
    rm -rf "$work"
}
trap cleanup EXIT

keys() { for k in "$@"; do xdotool key --clearmodifiers "$k"; sleep 0.4; done; }
typed() { xdotool type --delay 30 "$1"; sleep 0.3; }
click() { xdotool mousemove "$1" "$2" click "${3:-1}"; sleep 0.6; }
shot() { sleep 0.6; import -window root "$out/$1.png"; echo "shot $1"; }
fail() { echo "FAILED: $1"; import -window root "$out/failed.png"; xwininfo -root -tree; find "$HOME" | head -40; exit 1; }
trap 'echo "FAILED at line $LINENO"; import -window root "$out/failed.png"' ERR
# Waits up to 10 seconds, or $wait, for a condition.
check() {
    local what=$1; shift
    for _ in $(seq $((${wait:-10} * 4))); do if "$@"; then echo "ok $what"; return; fi; sleep 0.25; done
    fail "$what"
}
gone() { [[ ! -e $1 ]]; }
same() { cmp -s "$1" "$2"; }
stopped() { ! kill -0 "$app_pid" 2>/dev/null; }

openbox & pids+=($!)
sleep 1
# CI has a session bus without desktop services behind it. Calls to them wait for a timeout,
# so the app runs without a bus here.
DBUS_SESSION_BUS_ADDRESS=disabled: NO_AT_BRIDGE=1 PATH="$work/bin:$PATH" "$app" & app_pid=$!; pids+=("$app_pid")
# The window manager gives a new window the focus.
ready() { [[ $(xdotool getactivewindow getwindowname 2>/dev/null) == FileKit ]]; }
started=$SECONDS
until ready; do
    if ((SECONDS - started > 60)); then
        # Where does it hang?
        sudo -n gdb -p "$app_pid" -batch -ex 'thread apply all bt 25' 2>/dev/null | grep -E '^(Thread|#)' || true
        fail "window"
    fi
    sleep 0.5
done
echo "ok window after $((SECONDS - started)) s"
xdotool getactivewindow windowmove 0 0
sleep 3
shot 01-home

keys ctrl+2; shot 02-files
keys ctrl+n; typed "New stuff"; shot 03-new-folder
keys Return; check "new folder" test -d "$HOME/New stuff"
keys End ctrl+c Home Return; shot 04-paste
keys ctrl+v; check "copy" same "$HOME/report.txt" "$HOME/Documents/report.txt"
shot 05-copied
keys BackSpace End F2; typed "renamed"; keys Return
check "rename" test -f "$HOME/renamed.txt"
# Image tools on photo.jpg. Every new file sorts before it and moves it down one row (38 px).
size() { [[ -s $1 && $(identify -format '%m %wx%h' "$1" 2>/dev/null) == "$2" ]]; }
smaller() { [[ -s $1 && $(stat -c %s "$1") -lt $(stat -c %s "$2") ]]; }
click 500 350 3; shot 06a-image-menu
keys Down Down Return; sleep 1; shot 06b-convert
keys Return; check "convert" size "$HOME/photo (converted).png" "PNG 1200x900"
click 500 388 3; keys Down Down Down Return; sleep 2; shot 06c-compress
keys Return; check "compress" smaller "$HOME/photo (compressed).jpg" "$HOME/photo.jpg"
size "$HOME/photo (compressed).jpg" "JPEG 1200x900" || fail "compressed image"
click 500 426 3; keys Down Down Down Down Return; sleep 1
keys Tab Tab Tab; typed "300"; shot 06d-edit
keys Return; check "edit" size "$HOME/photo (edited).jpg" "JPEG 300x225"
shot 06e-image-results

# PDF tools in Pictures. The PDF moves down as results that sort before it appear.
pages() { [[ -s $1 && $(pdfinfo "$1" 2>/dev/null | awk '/^Pages:/ {print $2}') == "$2" ]]; }
rotation() { [[ $(pdfinfo -f "$2" -l "$2" "$1" | awk '/ rot:/ {print $4}') == "$3" ]]; }
tool() { # row, position in the menu
    click 500 $((160 + 38 * $1)) 3
    for _ in $(seq "$2"); do keys Down; done
    keys Return; sleep 1.5
}
keys Home Down Down Down Down Return; sleep 1
scan="$HOME/Pictures/scan-1 (images)"
# Two images on a sheet: 24 steps back from "Create PDF" is the number of images.
keys ctrl+a; tool 0 3; keys $(printf 'shift+Tab %.0s' {1..24}) ctrl+a; typed "2"; sleep 1; shot 06f0-two-on-a-sheet
keys Return; check "two images on a sheet" pages "$scan.pdf" 2
rm "$scan.pdf"; keys F5; sleep 1
keys ctrl+a; tool 0 3; shot 06f-images-to-pdf
keys Return; check "images to PDF" pages "$scan.pdf" 3
# Page 3 goes, page 2 is turned.
tool 0 3; keys shift+Tab shift+Tab Return shift+Tab shift+Tab shift+Tab Return; shot 06g-pdf-pages
keys Tab Tab Tab Tab Tab Return; check "PDF pages" pages "$scan (edited).pdf" 2
rotation "$scan (edited).pdf" 2 90 || fail "the turned page"
tool 1 2; keys Return; check "split" pages "$scan-part-3.pdf" 1
tool 4 2; keys Down Down Tab; typed "4"; keys Return; shot 06h-split-wrong-pages
keys ctrl+a; typed "3,1"; keys Return; check "extract" pages "$scan (extracted).pdf" 2
tool 5 4; shot 06i-pdf-to-images
keys Return; check "PDF to images" size "$scan-page-3.png" "PNG 1240x1754"
# The list must show every page before the rows are counted.
keys F5; sleep 1.5; tool 8 5; shot 06j-compress-pdf
keys Return; check "compress PDF" smaller "$scan (compressed).pdf" "$scan.pdf"
pages "$scan (compressed).pdf" 3 || fail "compressed PDF"
click 500 160; xdotool keydown shift; click 500 198; xdotool keyup shift
tool 1 0; shot 06k-merge
keys Return; check "merge" pages "$scan (compressed) (merged).pdf" 5
shot 06l-pdf-results
# Passwords, checked with Poppler. The merged PDF is the first one, and so is every new result.
merged="$scan (compressed) (merged)"
locked() { [[ -s $1 && $(pdfinfo -upw "$2" "$1" 2>/dev/null) =~ Encrypted:\ *yes.*print:yes\ copy:no.*AES-256 ]]; }
tool 0 6; typed "secret"; keys Tab Tab space Tab Tab; typed "secret"; keys Return; shot 06la-protect-same
keys ctrl+a; typed "owner"; keys Return
check "protect" locked "$merged (protected).pdf" secret
! pdfinfo "$merged (protected).pdf" >/dev/null 2>&1 || fail "the PDF opens without its password"
tool 0 7; typed "wrong"; keys Return; sleep 1.5; shot 06lb-unlock-wrong
gone "$merged (protected) (unlocked).pdf" || fail "a wrong password unlocked the PDF"
tool 0 7; typed "secret"; keys Return; check "unlock" pages "$merged (protected) (unlocked).pdf" 5
# Page numbers and a watermark, checked with Poppler. The unlocked PDF is the first one.
unlocked="$merged (protected) (unlocked)"
page_text() { [[ -s $1 ]] && pdftotext -f "$2" -l "$2" "$1" - 2>/dev/null | grep -qx "$3"; }
# Text across the page comes out in order only with -raw.
page_has() { [[ -s $1 ]] && pdftotext -raw -f "$2" -l "$2" "$1" - 2>/dev/null | tr -d ' \n\f' | grep -q "$3"; }
tool 0 8; shot 06lc-page-numbers
keys Return; check "page numbers" page_text "$unlocked (numbered).pdf" 5 5
page_text "$unlocked (numbered).pdf" 1 1 || fail "the first page number"
# Both PDFs at once: the numbered one is first now.
click 500 160; xdotool keydown shift; click 500 198; xdotool keyup shift
tool 1 6; typed "DRAFT"; keys Tab Tab Tab Tab Tab; typed "x"; keys Return; sleep 1; shot 06ld-watermark-wrong-pages
gone "$unlocked (watermarked).pdf" || fail "a watermark with wrong pages"
keys BackSpace; typed "2-3"; keys Return
check "watermark" page_has "$unlocked (watermarked).pdf" 2 DRAFT
check "watermark on many" page_has "$unlocked (numbered) (watermarked).pdf" 3 DRAFT
page_has "$unlocked (numbered) (watermarked).pdf" 3 3 || fail "the number under the watermark"
! page_has "$unlocked (watermarked).pdf" 1 DRAFT || fail "a watermark on a page that was not chosen"
shot 06le-stamp-results
keys BackSpace; sleep 1

# Archives in Documents, checked with 7-Zip and tar. Its rows are named in the comments.
docs="$HOME/Documents"
opens() { [[ -s $1 ]] && 7z t "$1" -p"$2" >/dev/null 2>&1; }
in_tar() { [[ -s $1 ]] && tar -xOzf "$1" "$2" 2>/dev/null | cmp -s - "$3"; }
keys Home Return; sleep 1 # report.txt
tool 0 2; keys Tab Tab; typed "secret"; shot 06m-archive
keys Return; check "ZIP with a password" opens "$docs/report.zip" secret
! opens "$docs/report.zip" wrong || fail "the ZIP opens with a wrong password"
tool 0 2; keys Down Tab Tab; typed "secret"; keys Return # report.txt, report.zip
check "7Z with a password" opens "$docs/report.7z" secret
7z l -slt -psecret "$docs/report.7z" | grep -q '7zAES:19' || fail "the 7Z password is too easy to guess"
tool 2 2; typed "wrong"; shot 06n-extract # report.7z, report.txt, report.zip
keys Return; sleep 1.5; shot 06o-wrong-password
gone "$docs/report" || fail "a folder was left behind"
tool 2 2; typed "secret"; keys Return; check "extract" same "$docs/report/report.txt" "$docs/report.txt"
tool 2 2; keys Down Down Return; check "TAR.GZ" in_tar "$docs/report.tar.gz" report.txt "$docs/report.txt" # report, report.7z, report.txt, report.zip
tool 2 3; keys Return; check "TAR.GZ to ZIP" opens "$docs/report (converted).zip" "" # report, report.7z, report.tar.gz
7z x -so "$docs/report (converted).zip" report.txt 2>/dev/null | cmp -s - "$docs/report.txt" || fail "the converted ZIP has other content"
shot 06p-archive-results

# Office to PDF, first without LibreOffice. The dialog goes on once it is there.
has_text() { [[ -s $1 ]] && pdftotext "$1" - 2>/dev/null | grep -q "$2"; }
cp "$work/report.docx" "$docs/a letter.docx"
keys F5; sleep 1; tool 1 2 # report, a letter.docx
keys Tab Tab Return; sleep 1; shot 06pa-office-missing
gone "$docs/a letter (converted).pdf" || fail "a PDF without LibreOffice"
ln -s "$office" "$work/bin/soffice"
keys Return; wait=60 check "Office to PDF" has_text "$docs/a letter (converted).pdf" Hello
shot 06pb-office-result
# Between Office formats: the letter becomes OpenDocument text, the first format on offer.
in_zip() { [[ -s $1 ]] && 7z x -so "$1" "$2" 2>/dev/null | grep -q "$3"; }
keys F5; sleep 1.5; tool 2 3; shot 06pba-office-convert # report, a letter (converted).pdf, a letter.docx
keys Return; wait=60 check "Word to OpenDocument" in_zip "$docs/a letter (converted).odt" content.xml Hello
keys F5; sleep 1.5; shot 06pbb-office-converted
keys BackSpace; sleep 1

# OCR in a folder of its own: a picture of words becomes a PDF that pdftotext can read, and a TXT.
scans="$HOME/Documents/Scans"
mkdir -p "$scans"
convert -size 1600x500 xc:white -font DejaVu-Sans -pointsize 64 -fill black \
    -annotate +80+170 "FileKit reads scanned pages" -annotate +80+330 "Dokumen ini bisa dicari" "$scans/words.png"
keys ctrl+l; typed "$scans"; keys Return; sleep 1.5
click 500 160; tool 0 7; shot 06pc-ocr # words.png: open, show, convert, compress, edit, images to PDF, slideshow, OCR
keys Tab space shift+Tab Return
wait=60 check "OCR to a searchable PDF" has_text "$scans/words (OCR).pdf" Dokumen
has_text "$scans/words (OCR).pdf" FileKit || fail "the English words are not in the PDF"
grep -q "bisa dicari" "$scans/words (OCR).txt" || fail "the TXT does not have the text"
[[ $(pdfimages -list "$scans/words (OCR).pdf" | tail -n +3 | wc -l) == 1 ]] || fail "the page should still be one picture"
shot 06pd-ocr-result
keys ctrl+l; typed "$HOME"; keys Return; sleep 1.5; keys Escape # back to the list

# The document scanner: a photo of a page lying askew on a dark table becomes a straight page.
# The corners of the page are those of scan.rs's tests, three times as large.
paper="$HOME/Documents/Pages"
mkdir -p "$paper"
convert -size 1200x900 xc:'#3c3c3c' -fill white -draw 'polygon 240,120 990,180 930,810 180,750' \
    -fill black -font DejaVu-Sans -pointsize 44 -annotate +330+420 "A scanned page" -quality 92 "$paper/table.jpg"
# One picture on its page; how large it is in the PDF says how it was straightened.
picture_in() { pdfimages -list "$1" 2>/dev/null | awk 'NR == 3 { print $4, $5, $6 }'; }
straight() { read -r w h colour <<< "$(picture_in "$1")"; ((w >= 740 && w <= 765 && h >= 620 && h <= 645)) && [[ $colour == "$2" ]]; }
keys ctrl+l; typed "$paper"; keys Return; sleep 1.5
click 500 160; tool 0 8; sleep 2; shot 06pe-scan # table.jpg: open, show, convert, compress, edit, images to PDF, slideshow, OCR, scan
keys Return; check "scan a page" pages "$paper/table (scan).pdf" 1
straight "$paper/table (scan).pdf" rgb || fail "the page is $(picture_in "$paper/table (scan).pdf"), not straightened to about 752x633"
pdfinfo "$paper/table (scan).pdf" | grep -Eq 'Page size: *(595 x 842|842 x 595)' || fail "the scan is not on A4"
# A4 turns to landscape for a wide page. Black and white this time (two steps down from Colour); it comes out grey and as large.
keys F5; sleep 1; click 500 198; tool 1 8; sleep 2; keys Down Down; shot 06pf-scan-bw # table (scan).pdf, table.jpg
keys Return; check "scan in black and white" pages "$paper/table (scan) (2).pdf" 1
straight "$paper/table (scan) (2).pdf" gray || fail "the black and white page is $(picture_in "$paper/table (scan) (2).pdf")"
shot 06pg-scan-result
# Redaction, signatures and a picture watermark in a folder of their own. a.pdf has page numbers
# on its five pages and DRAFT on pages 2 and 3.
marks="$HOME/Documents/Marks"
mkdir -p "$marks"
cp "$unlocked (numbered) (watermarked).pdf" "$marks/a.pdf"
cp "$HOME/Pictures/scan-2.png" "$marks/logo.png"
drag() { xdotool mousemove "$1" "$2" mousedown 1; sleep 0.2; xdotool mousemove $((($1 + $3) / 2)) $((($2 + $4) / 2)); sleep 0.2
    xdotool mousemove "$3" "$4"; sleep 0.2; xdotool mouseup 1; sleep 0.5; }
no_text() { [[ -s $1 ]] && ! pdftotext -raw "$1" - 2>/dev/null | tr -d ' \n\f' | grep -q "$2"; }
# Whether a part of a page (half wide, a third high, at the corner of $4) looks different in two PDFs.
region_differs() {
    pdftoppm -f "$3" -l "$3" -r 30 -singlefile -png "$1" "$work/r1" && pdftoppm -f "$3" -l "$3" -r 30 -singlefile -png "$2" "$work/r2" || return 1
    convert "$work/r1.png" -gravity "$4" -crop 50%x30%+0+0 +repage "$work/c1.png"
    convert "$work/r2.png" -gravity "$4" -crop 50%x30%+0+0 +repage "$work/c2.png"
    local n; n=$(compare -metric AE -fuzz 15% "$work/c1.png" "$work/c2.png" null: 2>&1 || true)
    awk -v n="${n%% *}" 'BEGIN { exit !(n + 0 > 20) }'
}
keys ctrl+l; typed "$marks"; keys Return; sleep 1.5; keys Escape
click 500 160; tool 0 10; typed "DRAFT"; shot 06lf-redact # a.pdf: open, show, split, pages, to images, compress, protect, unlock, numbers, watermark, redact
# A box over the page number at the bottom of page 1.
drag 420 540 580 607; shot 06lg-redact-box
keys Return; check "redact words" no_text "$marks/a (redacted).pdf" DRAFT
page_has "$marks/a (redacted).pdf" 3 3 || fail "a page number that no box covered"
! page_text "$marks/a (redacted).pdf" 1 1 || fail "the page number under the box"
page_text "$marks/a (redacted).pdf" 2 2 || fail "the box was only on page 1"
keys F5; sleep 1
click 500 198; tool 1 11; sleep 0.5; shot 06lh-sign-open # a (redacted).pdf, a.pdf
drag 350 190 420 260; drag 420 260 600 210; shot 06li-sign
keys Return; check "sign" test -s "$marks/a (signed).pdf"
region_differs "$marks/a.pdf" "$marks/a (signed).pdf" 5 SouthEast || fail "no signature at the bottom right of the last page"
! region_differs "$marks/a.pdf" "$marks/a (signed).pdf" 5 NorthWest || fail "the signature is not at the bottom right"
! region_differs "$marks/a.pdf" "$marks/a (signed).pdf" 1 SouthEast || fail "a signature on the first page"
# The signature was kept: signing again needs no drawing.
keys F5; sleep 1
click 500 160; tool 0 11; shot 06lj-sign-saved # a (redacted).pdf, a (signed).pdf, a.pdf
keys Return; check "sign with the saved signature" test -s "$marks/a (redacted) (signed).pdf"
region_differs "$marks/a (redacted).pdf" "$marks/a (redacted) (signed).pdf" 5 SouthEast || fail "the saved signature"
# A picture chosen with the PDF: a (redacted) (signed).pdf, a (redacted).pdf, a (signed).pdf, a.pdf, logo.png
keys F5; sleep 1
click 500 274; xdotool keydown shift; click 500 312; xdotool keyup shift
tool 4 10; shot 06lk-picture-watermark # convert, compress, edit, images to PDF, split, pages, to images, protect, unlock, numbers, watermark
keys Return; check "picture watermark" test -s "$marks/a (watermarked).pdf"
[[ $(pdfimages -list "$marks/a (watermarked).pdf" | grep -c smask) -ge 1 ]] || fail "the picture with its transparency"
region_differs "$marks/a.pdf" "$marks/a (watermarked).pdf" 1 Center || fail "no picture in the middle"
keys F5; sleep 1; shot 06ll-marks-results
keys ctrl+l; typed "$HOME"; keys Return; sleep 1.5; keys Escape # back to the list

# QR codes and barcodes. FileKit makes them and ZBar, a reader that shares no code with it, reads them back;
# then FileKit reads both from one picture. The Create tile is the third in the last row of Home.
codes="$HOME/Documents/Codes"
mkdir -p "$codes/Photos"
zbar_reads() { [[ -s $1 ]] && zbarimg -q "$1" 2>/dev/null | grep -qxF "$2"; }
keys ctrl+l; typed "$codes"; keys Return; sleep 1.5; keys Escape
keys ctrl+1; click 97 620; sleep 1.5
# Focus is on "QR code"; the second chip is Link, and its field comes after the four other chips.
keys Tab Tab space Tab Tab Tab Tab Tab; typed "filekit.example/hello"; sleep 1; shot 06ph-create-code
keys Return; check "create a QR code" zbar_reads "$codes/filekit.example hello.png" "QR-Code:https://filekit.example/hello"
# EAN-13 with a wrong check digit is explained before anything is made.
keys F5; sleep 1; keys ctrl+1; click 97 620; sleep 1.5
keys Down Tab; typed "4006381333932"; sleep 1; shot 06pi-create-barcode-wrong
keys BackSpace; typed "1"; keys Return
check "create an EAN-13 barcode" zbar_reads "$codes/4006381333931.png" "EAN-13:4006381333931"
# Both on one grey picture, the QR code smaller and turned a little, as a photo would have them.
convert -size 1400x800 xc:'#d8d8d8' \( "$codes/filekit.example hello.png" -resize 360x360 -background white -rotate 6 \) \
    -geometry +90+180 -composite \( "$codes/4006381333931.png" -resize 560x \) -geometry +640+260 -composite \
    -quality 90 "$codes/Photos/both.jpg"
keys ctrl+l; typed "$codes/Photos"; keys Return; sleep 1.5; keys Escape
click 500 160; tool 0 9; sleep 2; shot 06pj-codes-found # both.jpg: open, show, convert, compress, edit, images to PDF, slideshow, OCR, scan, read codes
scanned() { local f; f=$(find "$XDG_DATA_HOME" -name codes.json | head -1); [[ -s $f ]] && grep -q 4006381333931 "$f" && grep -q 'filekit.example/hello' "$f"; }
check "read two codes from a picture and keep them" scanned
keys Escape; keys ctrl+l; typed "$HOME"; keys Return; sleep 1.5; keys Escape # back to the list

# The viewer, in a folder of its own: pictures, a song that goes on to the next one, a film, and
# files that cannot be shown. The title of the window says which file is open.
look="$work/look"; mkdir "$look"
convert -size 600x400 xc:'#0000C8' "$look/a blue.png"
convert -size 400x600 xc:'#C80000' "$look/b red.tiff"
echo broken > "$look/c broken.jpg"
ffmpeg -v error -f lavfi -i sine=duration=3 "$look/d song.wav"
ffmpeg -v error -f lavfi -i sine=frequency=600:duration=60 -metadata title="Second tune" -metadata artist="Nobody" "$look/e tune.mp3"
ffmpeg -v error -f lavfi -i color=c=0x00C800:size=640x360:rate=25:duration=60 -f lavfi -i sine=duration=60 -pix_fmt yuv420p "$look/f film.mp4"
echo broken > "$look/g broken.mp4"
title() { [[ $(xdotool getactivewindow getwindowname) == "$1" ]]; }
middle() { # the strongest colour in the middle of the window: R, G or B
    [[ $(import -window root -crop 1x1+500+340 -depth 8 rgb:- | od -An -tu1 |
        awk '{ print ($1 > 120 && $2 < 90 && $3 < 90) ? "R" : ($2 > 120 && $1 < 90 && $3 < 90) ? "G" : ($3 > 120 && $1 < 90 && $2 < 90) ? "B" : "" }') == "$1" ]]
}
keys ctrl+l; typed "$look"; keys Return; sleep 1.5; keys Escape
keys Home Return; check "a picture opens" title "a blue.png - FileKit"
check "PNG is shown" middle B; shot 14a-picture
keys r plus; shot 14b-turned-zoomed; middle B || fail "the turned picture is gone"
keys Right; check "the next picture is a TIFF" title "b red.tiff - FileKit"; check "TIFF is shown" middle R
keys Right; sleep 1; shot 14c-broken-picture
keys Right; title "c broken.jpg - FileKit" || fail "the last picture has a next one"
keys Escape; check "the viewer closes" title FileKit
keys Home Down Down Down Return; check "a song opens" title "d song.wav - FileKit"; shot 14d-song
wait=30 check "the next song follows, so the first was played" title "e tune.mp3 - FileKit"
sleep 2; keys space; shot 14e-next-song
keys Escape Home Down Down Down Down Down Return; check "a film opens" title "f film.mp4 - FileKit"
wait=30 check "the film is shown" middle G; click 500 300; shot 14f-film-paused
keys Next; check "a broken film" title "g broken.mp4 - FileKit"; sleep 1.5; shot 14g-broken-film
keys Escape; check "the viewer closes again" title FileKit
keys ctrl+l; typed "$HOME"; keys Return; sleep 1.5; keys Escape # back to the list

# Audio and video in Music, checked with another ffmpeg. The rows are named in the comments.
music="$HOME/Music"
# File, codecs, width x height ("" for sound), and length in tenths of a second.
media() {
    local found length
    [[ -s $1 ]] || return 1
    found=$(ffprobe -v error -show_entries stream=codec_name,width,height -of csv=p=0 "$1" 2>/dev/null | tr '\n' ' ')
    length=$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$1" 2>/dev/null)
    [[ $found == "$2 " ]] && awk -v a="$length" -v b="$3" 'BEGIN { exit !(a > b - 0.2 && a < b + 0.2) }'
}
keys Home Down Down Return; sleep 1 # clip.mp4, song.wav
tool 1 2; shot 06q-audio
keys Down Return; check "WAV to MP3" media "$music/song (converted).mp3" "mp3" 3
tool 0 2; keys Tab Down Tab; typed "9"; keys Return; shot 06r-video # clip.mp4, song (converted).mp3, song.wav
gone "$music/clip (trimmed).mp4" || fail "a start after the end was accepted"
keys ctrl+a; typed "0:01"; keys Tab; typed "3"; keys Return
check "trim and compress" media "$music/clip (trimmed).mp4" "h264,852,480 aac" 2
[[ $(ffprobe -v error -show_entries format_tags -of json "$music/clip (trimmed).mp4") != *Secret* ]] || fail "the title is still there"
tool 1 2; keys Down Down Down Down Down Return; check "sound of a video" media "$music/clip (audio).m4a" "aac" 4 # clip (trimmed).mp4, clip.mp4
film() { [[ -s $1 && $(ffprobe -v error -show_entries stream=codec_name,width,height -of csv=p=0 "$1" 2>/dev/null) == "$2" ]]; }
tool 2 2; keys Down Down Down Return # clip (audio).m4a, clip (trimmed).mp4, clip.mp4
wait=60 check "WebM" media "$music/clip (converted).webm" "vp9,1280,720 opus" 4
tool 3 2; keys Down Down Down Down; shot 06s-gif # clip (audio).m4a, clip (converted).webm, clip (trimmed).mp4, clip.mp4
keys Return; wait=30 check "GIF" film "$music/clip (converted).gif" "gif,480,270"
shot 06t-media-results
tool 4 5; shot 06u-metadata # clip (audio).m4a, clip (converted).gif, clip (converted).webm, clip (trimmed).mp4, clip.mp4: open, show, video, frames, compress, metadata
keys Return; check "remove metadata" media "$music/clip (clean).mp4" "h264,1280,720 aac" 4
[[ $(ffprobe -v error -show_entries format_tags -of json "$music/clip (clean).mp4") != *Secret* ]] || fail "the title is still in the clean file"
# Frames of clip.mp4: one a second as PNG, then three as JPG. Folders come first in the list.
tool 5 3; shot 06ua-frames # clip (audio).m4a, clip (clean).mp4, clip (converted).gif, clip (converted).webm, clip (trimmed).mp4, clip.mp4
keys Return; wait=30 check "frames every second" size "$music/clip (frames)/clip 0004.png" "PNG 1280x720"
[[ $(ls "$music/clip (frames)" | wc -l) == 4 ]] || fail "not one frame a second"
keys F5; sleep 1.5; tool 6 3; keys Down Tab ctrl+a; typed "3"; keys Tab Down; shot 06ub-frames-count # clip (frames) …
keys Return; wait=30 check "three frames" size "$music/clip (frames) (2)/clip 0003.jpg" "JPEG 1280x720"
[[ $(ls "$music/clip (frames) (2)" | wc -l) == 3 ]] || fail "not three frames"
# A slideshow of those three with the song: 3 seconds each, 1080p, the song cut to the pictures.
show="$music/clip (frames) (2)"
cp "$music/song.wav" "$show/"
keys ctrl+l; typed "$show"; keys Return; sleep 1.5; keys Escape
keys ctrl+a; tool 0 5; shot 06uc-slideshow # clip 0001.jpg … song.wav: convert, compress, edit, images to PDF, audio, slideshow
keys Return; wait=60 check "slideshow" media "$show/clip 0001 (slideshow).mp4" "h264,1920,1080 aac" 9
shot 06ud-slideshow-result
keys ctrl+l; typed "$music"; keys Return; sleep 1.5; keys Escape
keys BackSpace; sleep 1

# Tools on a folder and its subfolders: Trip is the last folder at home, after Documents,
# Linked, Music, New stuff and Pictures.
mkdir -p "$HOME/Trip/Day 1"
cp "$HOME/photo.jpg" "$HOME/Trip/photo.jpg"; cp "$HOME/photo.jpg" "$HOME/Trip/Day 1/photo.jpg"
cp "$HOME/Pictures/scan-1 (images).pdf" "$HOME/Trip/scans.pdf"; echo note > "$HOME/Trip/Day 1/note.txt"
keys F5; sleep 1; tool 5 2; shot 06v-folder-tools
keys Tab Tab Return; sleep 2; shot 06w-folder-compress
keys Return; check "compress in a folder" smaller "$HOME/Trip/photo (compressed).jpg" "$HOME/photo.jpg"
check "compress in a subfolder" smaller "$HOME/Trip/Day 1/photo (compressed).jpg" "$HOME/photo.jpg"

# Different kinds selected together: Compress takes all of them, and says what it skips.
mv "$HOME/Trip/Day 1" "$work/day"; rm "$HOME/Trip/photo (compressed).jpg"
cp "$music/song.wav" "$HOME/Trip/"; echo note > "$HOME/Trip/note.txt"
click 500 160; keys Home Down Down Down Down Down Return; sleep 1 # note.txt, photo.jpg, scans.pdf, song.wav
click 500 160; keys ctrl+a; click 500 198 3; shot 06x-mixed-menu
keys Escape; tool 1 1; shot 06y-mixed-compress
keys Return; check "compress a photo with others" smaller "$HOME/Trip/photo (compressed).jpg" "$HOME/photo.jpg"
check "compress audio with others" media "$HOME/Trip/song (compressed).m4a" "aac" 3
shot 06z-mixed-results
# Many names at once: numbered in the order of their names, the extensions stay.
count=$(ls "$HOME/Trip" | wc -l)
click 500 160; keys ctrl+a F2; typed "Trip"; keys Tab Tab Tab Tab Tab space; shot 06za-rename-many
keys shift+Tab shift+Tab shift+Tab shift+Tab shift+Tab Return
check "rename many" test -s "$HOME/Trip/Trip 001.txt" # note.txt comes first
[[ $(ls "$HOME/Trip" | wc -l) == "$count" && -z $(ls "$HOME/Trip" | grep -v '^Trip 00[1-9]\.') ]] || fail "not every file got a new name"
shot 06zb-renamed
keys BackSpace; sleep 1
mv "$HOME/Trip" "$work/trip"; keys F5; sleep 1

click 500 260 3; shot 06-menu
keys Escape End Delete; shot 07-delete
keys Tab Return; check "delete" gone "$HOME/renamed.txt"
keys ctrl+4; shot 08-trash
keys ctrl+3; click 500 145; shot 09-history

keys ctrl+comma; shot 10-settings
xdotool mousemove 500 500 click --repeat 20 5; shot 10a-settings-end
xdotool click --repeat 20 4; sleep 0.5
click 290 422; click 290 258; shot 11-settings-dark-id
colour=$(import -window root -crop 1x1+100+620 -depth 8 txt:- | grep -o '#[0-9A-F]\{6\}' | head -1)
[[ $colour == "#1B1B1B" ]] || fail "dark theme (the page is $colour)"
keys ctrl+3; click 500 145; shot 11-history-dark-id
keys ctrl+1; shot 12-home-dark-id
keys ctrl+2; shot 13-files-dark-id
keys ctrl+l; typed "$scans"; keys Return; sleep 1.5
click 500 160; tool 2 7; shot 13c-ocr-dark-id # words (OCR).pdf, words (OCR).txt, words.png
keys Escape; keys ctrl+l; typed "$music"; keys Return; sleep 1.5; keys Escape
tool 7 3; shot 13d-frames-dark-id # clip (frames), clip (frames) (2), clip (audio).m4a, clip (clean).mp4, … clip.mp4
keys Escape; keys ctrl+l; typed "$show"; keys Return; sleep 1.5; keys Escape
keys ctrl+a; tool 0 7; shot 13e-slideshow-dark-id # clip 0001 (slideshow).mp4, clip 0001.jpg …: … audio, video, frames, slideshow
keys Escape; keys ctrl+l; typed "$look"; keys Return; sleep 1.5; keys Escape
keys Home Down Down Down Down Return; sleep 3; shot 14h-song-dark-id
keys Escape Home Down Down Return; sleep 1; shot 14i-broken-dark-id
keys Escape; keys ctrl+l; typed "$docs"; keys Return; sleep 1.5; keys Escape
# Codes, Marks, Pages, report, Scans, a letter (converted).odt, a letter (converted).pdf, a letter.docx
click 500 160; tool 7 3; shot 13i-office-convert-dark-id
keys Escape; keys ctrl+l; typed "$HOME"; keys Return; sleep 1.5; keys Escape # back to the list
keys ctrl+l; typed "$paper"; keys Return; sleep 1.5
click 500 160; tool 2 8; sleep 2; shot 13f-scan-dark-id # table (scan) (2).pdf, table (scan).pdf, table.jpg
keys Escape; keys ctrl+l; typed "$HOME"; keys Return; sleep 1.5; keys Escape # back to the list
keys ctrl+l; typed "$codes/Photos"; keys Return; sleep 1.5; keys Escape
click 500 160; tool 0 9; sleep 2; shot 13g-codes-dark-id
keys Escape; keys ctrl+1; click 97 620; sleep 1.5; shot 13h-create-code-dark-id
keys Escape; keys ctrl+2; keys ctrl+l; typed "$HOME"; keys Return; sleep 1.5; keys Escape # back to the list

# Send and receive with another program that speaks the same protocol, over this machine's own network.
if [[ -n ${PEER:-} ]]; then
    peer=$(realpath "$PEER"); mkdir -p "$HOME/Inbox" "$work/there" "$work/back"
    head -c 3000000 /dev/urandom > "$work/there/data.bin"
    host() { FILEKIT_LAN=1 "$peer" "$1" "$2" > "$work/code" & pids+=($!); check "the other device has a code" test -s "$work/code"; }
    keys ctrl+l; typed "$HOME/Inbox"; keys Return; sleep 1.5; keys Escape
    click 600 500 3; keys Down Return; sleep 1; shot 15a-receive
    host host-send "$work/there"; typed "$(cat "$work/code")"; keys Return
    sleep 2; shot 15c-offer; keys Return
    check "receive" same "$work/there/data.bin" "$HOME/Inbox/data.bin"
    sleep 1; shot 15d-received
    keys Escape; click 500 160; click 500 160 3; keys Up Up Return; sleep 1; shot 15e-send
    host host-receive "$work/back"; typed "$(cat "$work/code")"; keys Return
    check "send" same "$HOME/Inbox/data.bin" "$work/back/data.bin"
    sleep 1; shot 15f-sent
    keys Escape; click 500 160; click 500 160 3; keys Up Up Return; sleep 1
    keys shift+Tab Return; sleep 2; shot 15g-code
    keys Escape; sleep 1; keys ctrl+l; typed "$HOME"; keys Return; sleep 1.5; keys Escape
fi

# Everything FileKit remembers goes, the files stay.
data=$(dirname "$(find "$XDG_DATA_HOME" -name history.json)")
[[ -s $data/recents.json && -s $data/codes.json && -n $(ls "$data/trash") ]] || fail "there is nothing to clear"
keys ctrl+comma; xdotool mousemove 500 500 click --repeat 20 5; sleep 0.5
click 728 309; shot 13a-clear-data
keys Tab Return
cleared() { [[ $(cat "$data/history.json") == "[]" && ! -e $data/recents.json && ! -e $data/codes.json && -z $(ls "$data/trash") ]]; }
check "clear all data" cleared
shot 13b-cleared
keys ctrl+2

# Closing in the middle of a job asks first, then leaves no half file behind.
fallocate -l 4G "$HOME/zz-large.bin"
keys F5 End ctrl+c Home Return ctrl+v; shot 14-running
[[ -e $HOME/Documents/zz-large.bin ]] || fail "the large copy did not start, or was over too soon"
keys alt+F4; shot 15-close-while-running
keys Tab Return; check "closed" stopped
gone "$HOME/Documents/zz-large.bin" || fail "a half file was left behind"
echo "all good"
