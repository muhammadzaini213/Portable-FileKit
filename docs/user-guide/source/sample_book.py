"""Makes the EPUB of the screenshots: a short, made-up book with a cover, contents, footnotes and a list.

    python sample_book.py <out.epub> [photo.jpg]      (needs pillow)"""

import io
import sys
import zipfile

from PIL import Image, ImageDraw, ImageFont

TITLE, AUTHOR = "The Harbour Road", "Rina Hartono"

CHAPTERS = [
    ("The first morning", [
        "The bus left the city before the sun was up. Rina had one bag, a paper map and a pencil, and she had told nobody exactly where she was going, because she did not know it herself.",
        "“You will want the coast,” said the driver, when she showed him the map. He tapped a thin blue line with his thumb. “Everybody says the hills, but the hills are only on the way. The <i>harbour road</i>,<sup><a href=\"notes.xhtml#n1\">1</a></sup> that is the one you will remember.”",
        "Behind them the street lamps went out one after another. A boy in the back seat was asleep on a sack of rice; two women shared a flask of tea and argued quietly about the price of a boat.",
        "She drew a small cross where the city ended. It was the first mark on the map, and it already looked like the beginning of something.",
    ]),
    ("Rain at the station", [
        "By noon it rained, not in drops but in long grey ropes. The bus stopped at a station that had a roof, a bench and a clock, and the clock was wrong.",
        "“It has been ten past four since my father was a boy,” said the woman who sold noodles. “We keep it. A clock that is right twice a day is better than a clock that is always a little late.”",
        "Rina ate slowly and listened to the water. She wrote down three things: <i>the clock, the noodles, the smell of wet stone</i>. Then she crossed out the last one, because it was not a thing, and wrote it again underneath.",
        "When the rain ended nobody moved for a while. The road steamed. Somewhere behind the station a rooster, badly confused, announced the morning.",
    ]),
    ("A room with a lamp", [
        "The guest house stood where the road met the harbour. It had seven rooms and one good lamp, and the lamp went to whoever had come the longest way.",
        "“That is you tonight,” said Dewi, who owned the house and the lamp. She carried it up the stairs herself, one hand around the glass.",
        "From the window Rina could count the boats: eleven, then twelve, then eleven again. She put the lamp on the sill so that the twelfth could find its way.<sup><a href=\"notes.xhtml#n2\">2</a></sup>",
        "She fell asleep with the pencil in her hand. In the morning there was a line across the sheet, from the pillow to the edge, like a road on a map of nothing.",
    ]),
    ("What the fishermen knew", [
        "They knew the weather, of course. They also knew who owed money to whom, which dog had stolen the ham, and how to repair a net so that the repair was stronger than the net.",
        "“You start from what is still whole,” said old Tomas, and showed her. “People always start from the hole. That is why they get angry.”",
        "She tried it for an hour and made something that was not a net and not a hole either. Tomas turned it over twice, said it was interesting, and hung it on the wall beside the radio.",
        "At low tide they walked out to the old pier. Of its forty posts nineteen were left. The lamp on the last one had not burned for years, but someone had polished the glass.",
    ]),
    ("The way back", [
        "The same driver, the same bus, the same sack of rice, or one very much like it. Only the map had changed: it was soft at the folds now, and full of small crosses.",
        "“So?” he asked. “The hills or the coast?”",
        "“The clock,” said Rina. He laughed so hard that he had to stop the bus.",
        "It was ten past four when they passed the station. She looked at the clock, and for once, for exactly one minute, it was right.",
    ]),
]
NOTES = ["The harbour road was built for salt carts, long before there was a harbour worth the name.",
         "Dewi says that there were never more than eleven boats. The guests keep counting twelve."]


def cover(photo):
    im = Image.open(photo).convert("RGB") if photo else Image.new("RGB", (900, 1350), "#35505f")
    side = min(im.width / 2, im.height / 3)
    im = im.crop((round(im.width / 2 - side), 0, round(im.width / 2 + side), round(3 * side))).resize((800, 1200))
    d = ImageDraw.Draw(im)
    d.rectangle((0, 760, 800, 1200), fill="#1b1b1b")
    d.rectangle((0, 760, 800, 768), fill="#fed001")
    big, small = (ImageFont.truetype("DejaVuSans-Bold.ttf", 64), ImageFont.truetype("DejaVuSans.ttf", 34))
    d.multiline_text((60, 830), "The Harbour\nRoad", fill="white", font=big, spacing=18)
    d.text((60, 1080), AUTHOR, fill="#fed001", font=small)
    out = io.BytesIO()
    im.save(out, "JPEG", quality=88)
    return out.getvalue()


def make(path, photo=None):
    page = lambda title, body: ('<?xml version="1.0" encoding="utf-8"?><!DOCTYPE html><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">'
                                f'<head><title>{title}</title><link rel="stylesheet" href="book.css"/></head><body>{body}</body></html>')
    names = [f"chapter{i}.xhtml" for i in range(1, len(CHAPTERS) + 1)]
    files = {"cover.xhtml": page("Cover", f'<img src="cover.jpg" alt="{TITLE}"/>')}
    for i, (name, (title, lines)) in enumerate(zip(names, CHAPTERS), 1):
        files[name] = page(title, f'<p class="number">Chapter {i}</p><h1>{title}</h1>' + "".join(f"<p>{x}</p>" for x in lines))
    files["notes.xhtml"] = page("Notes", "<h1>Notes</h1>" + "".join(f'<p id="n{i}">{i}. {x}</p>' for i, x in enumerate(NOTES, 1)))
    links = [("cover.xhtml", "Cover")] + [(n, c[0]) for n, c in zip(names, CHAPTERS)] + [("notes.xhtml", "Notes")]
    files["nav.xhtml"] = page("Contents", '<nav epub:type="toc"><h1>Contents</h1><ol>' + "".join(f'<li><a href="{n}">{x}</a></li>' for n, x in links) + "</ol></nav>")
    items = "".join(f'<item id="i{i}" href="{n}" media-type="application/xhtml+xml"{" properties=\"nav\"" if n == "nav.xhtml" else ""}/>' for i, n in enumerate(files))
    spine = "".join(f'<itemref idref="i{i}"/>' for i, n in enumerate(files) if n != "nav.xhtml")
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("mimetype", "application/epub+zip", zipfile.ZIP_STORED)
        z.writestr("META-INF/container.xml", '<?xml version="1.0"?><container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles>'
                   '<rootfile full-path="OEBPS/book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>')
        z.writestr("OEBPS/book.opf", '<?xml version="1.0"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/">'
                   f'<dc:identifier id="id">filekit-sample</dc:identifier><dc:title>{TITLE}</dc:title><dc:creator>{AUTHOR}</dc:creator><dc:language>en</dc:language></metadata><manifest>{items}'
                   '<item id="cover" href="cover.jpg" media-type="image/jpeg" properties="cover-image"/><item id="css" href="book.css" media-type="text/css"/></manifest>'
                   f"<spine>{spine}</spine></package>")
        z.writestr("OEBPS/book.css", ".number { text-align: center; font-style: italic }\nh1 { text-align: center }\n")
        z.writestr("OEBPS/cover.jpg", cover(photo))
        for name, text in files.items():
            z.writestr("OEBPS/" + name, text)


if __name__ == "__main__":
    make(*sys.argv[1:3])
