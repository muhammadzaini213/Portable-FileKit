# Viewer

Pictures, audio and video open inside FileKit (since `v1.22.0`,
[#120](https://github.com/muhammadzaini213/Portable-FileKit/issues/120)). The viewer only looks and
plays: it never changes a file. On Android it also reads [EPUB books](#books) (since `v1.26.0`).

| | Pictures | Audio | Video |
|---|---|---|---|
| Shows | the picture upright, moving GIFs | title, artist and cover, or the file name | the film as large as fits |
| Controls | zoom up to 8×, move, turn (not saved) | play, pause, position, ±10 s, speed 0.5–2× | the same, and full screen |
| Neighbours | the other pictures of the folder, in its order | the next song follows by itself | the other films, by hand |

- **What opens:** the kinds `image`, `audio` and `video` of [formats.json](formats.json). On Android,
  PDFs open in the [reader](READER.md) and EPUBs in the plugin. Every other file opens in another app, as before.
- **Open with another app** is in the viewer and in the menu of the file.
- **A file that cannot be shown** gets a message and that same button. There is no conversion behind
  the user's back.
- **Nothing is kept:** no history, no thumbnails, no last position. For books the plugin keeps only the
  size of the text; the last place is with FileKit.

## Android: a plugin

`FileKit-Viewer.apk` (`id.filekit.app.plugin.viewer`, below 1 MB) holds two screens and no engine: it
uses the decoders of the phone, so what plays depends on the phone. Without the plugin a tap opens
another app as before, and the menu of the file offers the plugin ("View in FileKit").

- **Found** like every plugin ([PLUGINS.md](PLUGINS.md#discovery-and-versions)): a service with
  `plugin.api` and no converters. The service runs no jobs.
- **Protected:** each screen needs `id.filekit.permission.PLUGIN` (signature), so only FileKit can
  open it. The plugin has no launcher entry and asks for no permission.
- **Files:** FileKit sends `content://` URIs in the intent's `ClipData` with a read grant that ends
  with the screen: the picked file and up to 100 of the same kind before and after it. More would not
  fit in one message between apps. Language and theme of FileKit come along.
- **From other apps** (since `v1.25.0`, [#137](https://github.com/muhammadzaini213/Portable-FileKit/issues/137)):
  Android offers FileKit under "Open with" for pictures, audio, video, PDFs and EPUBs. The screen behind it
  (`OpenActivity`) only passes the file on, and gives nothing back to the other app. If the file lies in the
  shared storage, its neighbours come along; private files of apps are never opened by their path.
- **Sound** pauses for a call, when the headphones are pulled out, and when the screen is left; with
  the phone's screen off a song goes on to its end. Playing in the background needs a permission,
  and a plugin with a permission would get an icon in the app drawer.
- **Memory:** pictures are read at most 4096 pixels wide or high, 2048 on small phones.

## Books

A tap on an EPUB opens it in the plugin (`BookActivity`, plugin 1.2.0 and newer;
[#139](https://github.com/muhammadzaini213/Portable-FileKit/issues/139)), at the place where it was
left. It has the same bars, swipes and list of books as the [PDF reader](READER.md). With an older plugin,
or none, a tap opens another app, and the menu of the file offers the plugin.

- **Set for the screen:** the text is divided into pages for this screen, in five sizes (A−, A+) and in
  FileKit's theme, so the number of pages changes with them.
- **Contents:** the list of the book (EPUB 3 and EPUB 2), or its headings if it has none, with the page of each
  chapter.
- **Links and footnotes** go to their place in the book. After a jump a button, and Back, return to the page
  before; it is given up after three more turns. Links out of the book stay plain text.
- **Search** goes through the whole book, large and small letters alike, and shows up to 200 places with the text
  around them. The one that is picked is marked on its page.
- **What is shown:** paragraphs, headings, lists, quotes, bold and italic (also from simple rules of the
  book's CSS), raised and lowered text, code, and pictures. A table becomes lines of text; for an SVG its
  description is shown. Fonts, colours and scripts of the book are not used.
- **The parser is our own** (`Epub.kt`, `Markup.kt`), no library and no web view: it goes on after mistakes in
  the markup, loads nothing from outside the file, and refuses files in it above 32 MB and
  books above 128 MB of chapters. The work grows with the size of the book, not faster, whatever is in it, and
  ends when the book is closed.
- **The place** is counted in letters, not pages, so it stays when the phone is turned or the text gets
  larger. The plugin tells it to FileKit at every turn, through an address of `FilesProvider` that is lent
  for this one book (`EXTRA_PLACE` in [Protocol.kt](../android/plugin-api/src/id/filekit/plugin/Protocol.kt)).
  The small cover for the list goes the same way.
- **Copy protection:** a book with encrypted chapters gets a message. Books that only scramble their
  fonts open.
- **Bookmarks** (plugin 1.4.0 and newer, [#147](https://github.com/muhammadzaini213/Portable-FileKit/issues/147)): FileKit
  keeps them ([READER.md](READER.md#bookmarks)). It gives them to the plugin with the book (`EXTRA_MARKS`), and the
  plugin tells each change to the address of the place. An older FileKit gives none, and then the button is not there.
- **Not there yet:** notes.

## Desktop: built in

The web view shows and plays; [`viewer.rs`](../desktop/src-tauri/src/viewer.rs) gives it the files.

- **Links, not paths:** opening a file makes a link with a random 128-bit name
  (`viewer://localhost/<name>`) that works for this one file. Only the last three links work, and none
  once the viewer is closed. A path in a request is never looked at. Nothing listens on the network.
- **Pieces:** players ask for byte ranges; one answer holds at most 4 MB.
- **Linux:** WebKitGTK plays nothing from a scheme of the app, so the window fetches audio and video
  into memory first, up to 512 MB; larger files open in another app. It plays through GStreamer: the
  `.deb` and `.rpm` recommend the packages with the common codecs. Without them the message appears.
- **HEIC, AVIF and TIFF** are read by FileKit and shown as JPEG (WebP if transparent), at most
  4096 pixels.
- **Keys:** arrows for the next picture or ±10 s, Page Up / Page Down for the next file, Space to
  play, F for full screen, R to turn, + and − to zoom, Esc to close.

## Checks

- `cargo test`: a link gives its own file and nothing else, old links stop working, byte ranges,
  long files in pieces, damaged files.
- `desktop/tests/ui.sh`: PNG and TIFF are on the screen, turning and zooming, a song that ends and
  goes on to the next, a film that shows its picture, damaged files.
- `android/tests/viewer`: the EPUB parser with well-made, sloppy, protected and damaged books, contents, links and
  search, and small files made to keep a reader busy. `shots.py` reads one on emulators with Android 5 and 14.
- `android/tests/jvm`: which neighbours go along. CI builds the plugin and checks its key, that it
  asks for no permission, has no launcher entry, and that its screen is protected.
- `shots.py` on the emulators opens a picture, a song, a film and a PDF the way another app does.

## Not planned

Playlists, subtitles, equaliser, playing in the background, streams from the network, and editing.
