# Page numbers, watermarks and signatures

Text, pictures and drawn signatures on the pages of PDFs (#40), many PDFs in one job. Redaction is
in [REDACT.md](REDACT.md). Android
(`android/…/core/pdf/PdfStamp.kt`) and desktop (`desktop/src-tauri/src/stamp.rs`) follow these
rules with the same numbers, so a PDF looks the same whichever app stamped it.

## Result

Each PDF gets a new file next to it: `name (numbered).pdf`, `name (watermarked).pdf` or
`name (signed).pdf`. The rest
of the file stays as it was: pages, links, bookmarks, form fields, metadata. A PDF with a password
is refused (`pdf_encrypted`); unlock it first.

## Options and defaults

| Page numbers | Default | | Watermark | Default |
|---|---|---|---|---|
| Position: top or bottom × left, centre, right | bottom centre | | Text (up to 200 characters) | DRAFT / DRAF |
| Format: `1`, `1 / N`, `Page 1 of N` | `1` | | Size, 6–300 pt | 60 |
| Start at, 0–99 999 | 1 | | Opacity, 5–100 % | 30 % |
| Text size, 6–72 pt | 11 | | Angle: diagonal (45°) or flat | diagonal |
| Margin, 0–100 mm | 10 | | Colour: grey, red, blue, green, black | grey |
| Skip the first page | off | | Pages: empty for all, or `1-3,5` | all |

N is the last number shown. With "skip the first page" the second page gets the start number.
Pages past the end of a short PDF are left out; a PDF with none of the chosen pages gets the
error `stamp_no_pages`. The colours are `#808080`, `#D32F2F`, `#1E5AA8`, `#2E7D32` and `#000000`.

## Drawing

- **Font:** Helvetica, one of the standard PDF fonts, so nothing is embedded. Encoding is
  WinAnsiEncoding: other characters become `?`. Widths come from the Helvetica metrics; capital
  letters are 0.718 of the size high.
- **The page as it is shown:** the crop box (else the media box, else Letter), turned by
  `/Rotate`. Text is placed in that view, so it is upright and at the chosen edge however the
  page is turned.
- **Page numbers:** left starts at the margin, right ends at it, centre is in the middle. At the
  bottom the baseline is at the margin; at the top the capitals end at it.
- **Watermark:** centred on the page and turned by the angle. If its width is more than 90 % of
  the line through the middle of the page at that angle, it gets smaller to fit. Opacity is an
  `ExtGState` with `/ca` and `/CA`.
- **Content:** the page's own content is wrapped in `q … Q`, so whatever it leaves changed does
  not move the stamp, which is drawn last, on top. The font and the opacity are added to the
  page's resources as `FKStamp` (or `FKStamp1`, … if that name is taken).
- **Numbers** in content streams have at most three decimals and no exponent.

## Picture watermark

A picture chosen together with the PDFs (in the Files view) can be the watermark instead of a
text; the dialog then starts with the picture.

| Option | Default |
|---|---|
| Width, 5–100 % of the shown page | 50 % |
| Opacity, 5–100 % | 30 % |
| Angle: diagonal (45°) or flat | diagonal |
| Pages: empty for all, or `1-3,5` | all |

- The picture is read once for the whole job; one larger than 2000 pixels on its longest side is
  made smaller first. It goes in as RGB with Flate, and its transparency, if it has any, as a soft
  mask (`/SMask`, DeviceGray).
- It is centred on the page and turned by the angle. If the box around the turned picture is wider
  or higher than 90 % of the page, it gets smaller to fit. Its height keeps the picture's ratio.
- The opacity is the same `ExtGState` as for text; the picture is the `XObject` `FKStamp`.

## Drawn signature

A signature is drawn with the mouse or a finger on a pad 440 × 150 units wide, line by line. It can
be kept for next time (on by default): the desktop app in its local storage, the Android app in its
settings, both under `signature`, as text: lines split by `;`, points by a space, each `x,y` in
whole units. "Clear all FileKit data" on the desktop removes it.

| Option | Default |
|---|---|
| Position: top or bottom × left, centre, right | bottom right |
| Width, 10–200 mm | 50 |
| Margin, 0–100 mm | 15 |
| Ink: black or blue (`#1E5AA8`) | black |
| Pages: empty for the last page, or `1-3,5` | last |

- The box around all points is scaled to the width; its height keeps the ratio (a line with no
  width is scaled by its height / 100). It is placed like page numbers: left starts at the margin,
  right ends at it, bottom is at the margin, top ends at it.
- Point (x, y) of the pad, with the box starting at (x0, y0), goes to
  `(left + (x − x0) · scale, bottom + height − (y − y0) · scale)` in the shown page.
- Each line is a path of straight segments, stroked with round caps and joins, `width / 80`
  points thick (at least 0.5). A line of one point is drawn to itself, which shows a dot.
- It is a picture of a signature, not a digital signature with a certificate.

