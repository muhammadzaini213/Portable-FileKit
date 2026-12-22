# Redaction

Redaction (#40) takes what is under the chosen areas out of the PDF, not only covers it: the
letters of the text, the pixels of pictures and the lines and shapes. Black boxes are drawn where
the areas were. Android (`android/…/core/pdf/PdfRedact.kt`) and desktop
(`desktop/src-tauri/src/redact.rs`) follow these rules, and their tests use the same page.

## Result

Each PDF gets a new file next to it: `name (redacted).pdf`. The whole file is written again, so the
old drawing, the old pictures and anything else that is no longer used are not in it. A PDF with a
password is refused (`pdf_encrypted`). A PDF where no word is found and no box falls on a page
gets the error `redact_nothing` and no file.

## Areas

- **Words:** one per line, without regard to capitals; spaces inside a phrase match any gap. Each
  term is trimmed, its spaces made single, and put in small letters. A word is found inside longer
  words too (`port` in `report`), so more goes rather than less.
- **Boxes:** dragged over a preview of a page of the first PDF. A box is kept as its page (from 1)
  and as parts (0 to 1) of the shown page from its top left corner, so it lands on the same place
  in every PDF of the job and on a turned page. "The same boxes on every page" sets the page to 0.
  A box is turned into the space of the page with the same view as the stamps (crop box and
  `/Rotate`, [STAMPS.md](STAMPS.md)).
- Each letter of a found word becomes an area: its box. Letters next to each other on a level line
  make one area.

## Reading the text

- The content streams of the page are read with the graphics state (`q`, `Q`, `cm`, line width)
  and the text state (`Tf`, `Tc`, `Tw`, `Tz`, `TL`, `Ts`, `Td`, `TD`, `Tm`, `T*`, `Tj`, `TJ`, `'`,
  `"`). Forms (`Do` of a form XObject) are followed with their `/Matrix`, 12 deep.
- **Codes:** two bytes for Type0 fonts, one byte for the others. A space (one byte, 32) gets the
  word spacing.
- **Widths:** `/Widths` from `/FirstChar` (Type1, TrueType; Type3 scaled by its `/FontMatrix`),
  `/W` and `/DW` (default 1000) for Type0, `/MissingWidth` for codes without one. A standard font
  without widths uses the Helvetica widths, or 600 for Courier.
- **Height:** `/Ascent` and `/Descent` of the font descriptor, else 0.8 and −0.2 of the size; Type3
  uses its `/FontBBox`.
- **The letter box** is (0, descent) to (width, ascent) through `[size·Tz 0 0 size 0 Ts] × Tm × CTM`.
- **Text:** `/ToUnicode` (`bfchar`, `bfrange` with a start or a list) first; else, for one-byte
  fonts, the `/Differences` of the encoding by glyph name (`uniXXXX`, `uXXXX`, letters, digits and
  common signs), else WinAnsiEncoding. Type0 fonts without `/ToUnicode` cannot be searched; boxes
  still work on them.
- **Spaces between letters:** looking along the line of the first letter, a gap of more than a
  quarter of the text height, a step back of more than the height, or a move across of more than
  half of it puts a space between them.

## What goes

- **A letter** goes when an area covers at least a quarter of its box's width and a quarter of its
  height. The text that shows it becomes a `TJ` where the letter is a number that moves on as far as
  the letter would have, so the rest stays in place. `'` and `"` become `T*` (with `Tw` and `Tc`)
  and a `TJ`.
- **A picture** (image XObject or inline image) under an area is read: Flate, LZW (desktop),
  ASCII85, ASCIIHex and RunLength (desktop), and JPEG, at 1, 2, 4, 8 or 16 bits. Each pixel whose
  middle is in an area becomes 0 (an image mask: "leave the page as it is"). Its soft mask or mask
  gets the same. The picture is written again without loss (Flate; a JPEG as 8-bit grey or RGB),
  as a new object under a new name `FKRedact0`, `FKRedact1`, …; a name nothing draws any more leaves
  the resources. A picture that cannot be read this way (JPEG 2000, JBIG2, CCITT, larger than
  60 million pixels) is taken away whole.
- **A path** is split at each move (and `re`). A part whose points all lie in one area goes. If the
  parts left still reach into an area, they are painted inside a clipping path that leaves out the
  areas. Clipping paths (`W`, `W*`, `n`) are left as they are.
- **A form** over an area is copied with its drawing redacted, under a new name like a picture.
- **Annotations** (links, comments, form fields) whose `/Rect` touches an area leave the page; a
  form field listed directly in the form's `/Fields` leaves it too.
- **Other text:** `/ActualText`, `/Alt` and `/E` of marked content on the page go, and so does the
  page's thumbnail (`/Thumb`).
- **Boxes:** the page's drawing is wrapped in `q … Q`, then each area is filled in black.

## Not covered

Shadings (`sh`) and patterns are left as they are, and so are letters drawn by Type3 glyph
procedures inside them. Text that a page shows through other means than the content stream
(for example in the metadata or in bookmarks) stays; remove metadata with the metadata tool.
