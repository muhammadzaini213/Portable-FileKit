# Document scanner

Pages from the camera (Android) or from pictures (both apps) become one PDF. Each page goes
through the same steps on Android (`core/scan/DocScan.kt`) and desktop (`scan.rs`); the checks
of both use the same pictures and expect the same numbers.

## 1. Find the page

The picture is made small: its longest side becomes at most 256 pixels, each small pixel taking
the colour at the centre of its block. Then:

1. Grey is `(299 R + 587 G + 114 B) / 1000`.
2. Otsu's method picks the threshold that splits the grey values best.
3. Pixels brighter than the threshold are paper. The largest group of paper pixels that touch
   side by side (not across a corner) is the page.
4. Its corners are the pixels with the smallest `x + y` (top left), the largest `x − y` (top
   right), the largest `x + y` (bottom right) and the smallest `x − y` (bottom left), each at
   the centre of its pixel.
5. Nothing is found, and the corners are those of the whole picture, when the group covers less
   than 15 % or more than 98 % of the picture, or when the four corners do not make a convex
   shape of at least 15 % of the picture.

Corners are given as fractions of the width and height (0 to 1), in the order top left, top
right, bottom right, bottom left. The person can move each corner before the page is kept.

## 2. Straighten it

The page is as wide as the longer of its top and bottom edges and as high as the longer of its
left and right edges, in pixels of the picture, rounded; the longest side is at most 4000. The
four corners are moved to the corners of that rectangle: Android with `Matrix.setPolyToPoly`,
desktop with the same projective transform worked out by hand, both with bilinear smoothing.

## 3. Colour

- **Colour**: as it is.
- **Grey**: the grey value above.
- **Black and white**: for each pixel, the mean grey of the square around it, `2r + 1` pixels a
  side with `r = max(8, longest side / 32)` and clipped at the edges. The pixel is black when its
  grey is below 90 % of that mean, and white otherwise. This keeps text when one part of the
  photo is darker than another.

## 4. The PDF

Every page is a JPEG (quality 90) on a page of its own: the size of the page (Fit), A4 or
Letter, without a margin and centred. On Android a scan from the camera is saved in the folder
that Files shows as `Scan YYYY-MM-DD HH.MM.pdf`; pictures give `<first picture> (scan).pdf` next
to the first picture. A name that is taken gets " (2)", " (3)" and so on.

The camera is used only on Android, and the CAMERA permission is asked when a scan from the
camera starts, never before. Pictures need no permission.
