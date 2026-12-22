# Page numbers and watermarks

Text drawn on the pages of PDFs (#40), many PDFs in one job. Android
(`android/…/core/pdf/PdfStamp.kt`) and desktop (`desktop/src-tauri/src/stamp.rs`) follow these
rules with the same numbers, so a PDF looks the same whichever app stamped it.

## Result

Each PDF gets a new file next to it: `name (numbered).pdf` or `name (watermarked).pdf`. The rest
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
