# QR codes and barcodes

Reading and making QR codes and barcodes, on Android (`core/codes/Codes.kt`, with ZXing core
3.5.3) and on desktop (`src-tauri/src/codes.rs`, with rxing 0.9.4, the Rust port of ZXing).
Both follow these rules, and their tests check the same samples.

## Reading

- **Where from:** Android scans live with the back camera (asked for only when the scanner
  opens) and reads pictures picked in Files. Desktop reads pictures picked in Files.
- **Formats read:** QR, EAN-13, EAN-8, UPC-A, UPC-E, Code 128, Code 39, Code 93, ITF, Codabar,
  Data Matrix, PDF417 and Aztec. Several codes in one picture are all found, each once.
- **How:** the picture becomes grey values (a picture over 2400 px on its longer side is made
  smaller first), then ZXing's multiple-code reader runs with "try harder" and UTF-8.
  The camera passes the Y plane of its frames; every other frame is read the harder way.
- **What is shown:** the format and what the code holds, before anything else. Nothing opens
  by itself.

| Content | Recognised by | Buttons |
| --- | --- | --- |
| Link | starts with `http://` or `https://` | Open link (after a dialog with the whole address), Copy |
| Wi-Fi | `WIFI:` with `S`, `T`, `P`, `H` | Android: Join Wi-Fi (a network suggestion), Copy password. Desktop: Copy password |
| Contact | `BEGIN:VCARD` or `MECARD:` | Android: Add contact. Desktop: Copy contact as a vCard |
| E-mail | `mailto:` with subject and body | Android: Write e-mail. Desktop: Copy address |
| Phone | `tel:` | Android: Call (the dialler, not a call). Desktop: Copy number |
| Text | anything else | Copy (and Share on Android) |

- **History:** codes read are kept newest first, each once (reading one again moves it up),
  at most 200. Android keeps them in its preferences; desktop in `codes.json` in the app's data
  folder. "Clear all FileKit data" removes them.

## Making

| Kind | Holds | Check |
| --- | --- | --- |
| QR | any text, up to 2000 bytes; four error-correction levels L, M (default), Q, H | UTF-8 |
| EAN-13 | 12 digits, or 13 with the check digit | check digit added or checked |
| EAN-8 | 7 or 8 digits | the same |
| UPC-A | 11 or 12 digits | the same |
| Code 128 | up to 80 printable ASCII characters | |
| Code 39 | up to 80 of `0-9 A-Z space - . $ / + %` | |

- **Check digit** (EAN and UPC): from the right, the digits count 3, 1, 3, 1…; the check digit
  is `(10 − sum mod 10) mod 10`.
- **Problems** are explained before anything is made, by code: `empty`, `digits`,
  `length` (with the number of digits needed), `check` (with the right digit), `chars` (with the
  first wrong character) and `too_long`. In a list, the line number is named. A job keeps going
  past a wrong line and lists it as `code_<problem>`.
- **QR contents** made from the form:
  - Link: `https://` is added when the address has no scheme.
  - Wi-Fi: `WIFI:T:<WPA|WEP|nopass>;S:<name>;P:<password>;H:true;;`, with `\ ; , : "` escaped.
    Without a password the type is `nopass`.
  - Contact: vCard 3.0 with `N`, `FN`, and `ORG`, `TEL`, `EMAIL` when given.
  - E-mail: `mailto:<address>?subject=…&body=…`, percent-encoded.
  - Phone: `tel:` with digits, `+`, `*` and `#` only.
- **Many at once:** one code a line, or CSV lines of `name,content` (a `name,content` header is
  skipped; quotes as in CSV). The name, or else the start of the content, names the file: at
  most 40 characters, without `\ / : * ? " < > |`, `https`/`http` left out. A name that is
  taken gets " (2)", " (3)".
- **Shape:** a quiet zone of 4 modules around a QR code and 10 on each side of a barcode;
  bars are 0.4 of the code's width high.
- **Files:**
  - PNG: whole pixels for each module, at most the chosen width (300, 600, 1200 or 2400 px).
  - SVG: the chosen width, one path of rectangles, `shape-rendering="crispEdges"`.
  - PDF: one page, the chosen width at 300 dpi, rectangles only.
- **Colours:** code black, navy `#1b3a6b`, green `#1e5631`, maroon `#7a1f1f` or gold `#fed001`;
  background white, cream `#fff6c2`, grey `#ececea` or black. A warning shows when the contrast
  (as WCAG counts it) is under 3, or when the code is lighter than its background.

## Tests

- A second reader that shares no code with ZXing, ZBar's `zbarimg`, reads back every format made
  as PNG; on Android also SVG (through `rsvg-convert`) and PDF (through `pdftoppm`). In CI the
  tests fail when ZBar is missing (`CI` on Android, `FILEKIT_NEEDS_ZBAR` on desktop).
- ZXing and rxing read back what they made, and find two codes in one picture.
- `desktop/tests/ui.sh` makes a QR code and an EAN-13 barcode in the app, has ZBar read them,
  shows a wrong check digit, and reads both from one picture in the app.
