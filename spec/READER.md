# Reader

A tap on a PDF opens it inside FileKit, at the page where it was left (Android, since `v1.25.0`,
[#136](https://github.com/muhammadzaini213/Portable-FileKit/issues/136)). It is made for reading
ebooks to the end, not for working on PDFs: it never changes a file.

EPUB books open in the [Viewer plugin](VIEWER.md#books) (since `v1.26.0`). FileKit finds the file and keeps its
place and cover in the same list.

- **Pages:** swipe, or tap the left or right edge. Pinch or double-tap to zoom; a zoomed page is
  drawn again, sharp. A tap in the middle shows the bars, with a slider and "3 / 240", which asks for
  a page number.
- **Continue reading:** the tool on Home lists the books with cover, page and time. The last book is
  also at the top of Home. A PDF with a single page is not listed: it has no place to go on at.
- **The screen stays on** while pages are read, until 10 minutes after the last touch.

## Contents and links

Since `v1.28.0` ([#146](https://github.com/muhammadzaini213/Portable-FileKit/issues/146)).

- **Links:** a tap on a link to another page goes there, like a line on a page of contents. Links come before
  the edges that turn the page, because such lines reach the edge; a tap up to 8 dp beside one counts.
- **Contents:** a button in the bar at the bottom lists the chapters that the PDF has in it (its outline).
  Without them the same list opens at the bookmarks.
- **Back:** after a jump a button, and Back, return to the page before; it is given up after three more turns.
- **Links to websites and other files do nothing**, as in an EPUB.
- Android's renderer knows no links, so FileKit's own PDF code reads them (`PdfNav.kt`), on a thread of its own: a
  page never waits for them. What is damaged is left out. If that code counts other pages than the renderer, it
  is not used at all.

## Bookmarks

Since `v1.28.0` ([#147](https://github.com/muhammadzaini213/Portable-FileKit/issues/147)), in PDF and EPUB books.

- The ribbon in the top bar marks the page, or takes the mark away. The list shows each with its chapter (PDF) or its
  first words (EPUB), and a cross to remove it.
- They are kept in the same line of the same file as the last page, so they follow the book to a new name or
  folder, and go away with it. At most 1000 in one book.
- In an EPUB a bookmark is a place counted in letters: it stays at its words when the text gets larger.

## The last page

- **Saved at every turn**, not when the reader is closed. The list is a small file that is replaced
  as a whole, so a killed app or an empty battery leaves the old or the new one, never half of it.
- **A book is known by its content:** its size, and a SHA-256 of its first, middle and last 64 KB. A
  copy, a new name or another folder change nothing. If the list points to a file that is gone, the
  storage is searched for it (by size first, so it takes a moment, not minutes).
- **A PDF that another app changed** has other content. If it still lies in the same place and has as
  many pages, it goes on at the same page.
- **Privacy:** the list and the covers stay in FileKit's private folder. A book can be removed from
  the list; "Clear all FileKit data" removes them all. The 500 newest books are kept.

## Drawing

Android's own `PdfRenderer`, no library. Only this page and the ones beside it are in memory, each with
at most as many pixels as the screen, and one sharp picture of the part that is on the screen while
zoomed.

**Why it is not in the Viewer plugin:** a plugin gets each file on loan, until its screen closes. It
could not open the book again tomorrow.

## What cannot be read

- **A password:** Android's renderer cannot take one (before Android 15). The message points to Unlock PDF.
- **A damaged PDF** gets a message and a button for another app.

## Checks

- `android/tests/jvm`: the id, the saved list, spoiled lines, finding a moved book, bookmarks; links on turned and cropped pages, chapters with odd names and in circles.
- `shots.py` on emulators with Android 14 and 5: reads, is killed, goes on at the same page, also after the
  file got another name and folder; a damaged PDF and one with a password. A link at the edge, the way back, the chapters, and bookmarks after
  the app was killed; the same for an EPUB with larger text.

## Not planned

Paper books, accounts or a server. Maybe later: notes, night mode, cropped margins,
volume keys, a daily reminder, moving the progress to another phone.
