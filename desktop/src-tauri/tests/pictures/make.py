#!/usr/bin/env python3
"""Makes the HEIC and AVIF pictures that the desktop tests read (picture.rs).

Needs Pillow, an ffmpeg with libx265 and ImageMagick with AVIF (libheif). The files are checked
in, so this only runs again when they should change.

Every picture is 128 x 96 with four coloured quarters: red, green / blue, white. grid.heic is
made of 2 x 2 tiles of 64 x 48, the way phones store their photos, so a wrong order of the tiles
shows up as wrong colours in the corners.
"""
import os
import struct
import subprocess
import sys
import tempfile

from PIL import Image

HERE = os.path.dirname(os.path.abspath(__file__))
W, H = 128, 96
COLOURS = [(220, 30, 30), (30, 200, 60), (30, 60, 220), (250, 250, 250)]


def quarters(w, h):
    img = Image.new("RGB", (w, h))
    for i, c in enumerate(COLOURS):
        x, y = (i % 2) * w // 2, (i // 2) * h // 2
        img.paste(c, (x, y, x + w // 2, y + h // 2))
    return img


def hevc(img, tmp):
    src, out = os.path.join(tmp, "in.png"), os.path.join(tmp, "out.hevc")
    img.save(src)
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", src, "-frames:v", "1", "-pix_fmt", "yuv420p",
                    "-c:v", "libx265", "-x265-params", "log-level=none:keyint=1", "-f", "hevc", out], check=True)
    data = open(out, "rb").read()
    nals, i = [], 0
    starts = [j for j in range(len(data) - 3) if data[j:j + 3] == b"\0\0\1"]
    for k, s in enumerate(starts):
        end = starts[k + 1] if k + 1 < len(starts) else len(data)
        nal = data[s + 3:end].rstrip(b"\0")
        nals.append(nal)
    return nals


def unescape(nal):
    out, zeros = bytearray(), 0
    for b in nal:
        if zeros >= 2 and b == 3:
            zeros = 0
            continue
        out.append(b)
        zeros = zeros + 1 if b == 0 else 0
    return bytes(out)


def hvcc(nals):
    kinds = {32: [], 33: [], 34: []}
    for n in nals:
        t = (n[0] >> 1) & 0x3F
        if t in kinds:
            kinds[t].append(n)
    sps = unescape(kinds[33][0])
    ptl = sps[3:15]  # after the NAL header and the first byte: profile, flags, constraints, level
    rec = bytes([1]) + ptl[:1] + ptl[1:5] + ptl[5:11] + ptl[11:12]
    rec += bytes([0xF0, 0x00, 0xFC, 0xFD, 0xF8, 0xF8, 0, 0, 0x0F, 3])
    for t in (32, 33, 34):
        rec += bytes([0x80 | t]) + struct.pack(">H", len(kinds[t]))
        for n in kinds[t]:
            rec += struct.pack(">H", len(n)) + n
    return rec


def slices(nals):
    return b"".join(struct.pack(">I", len(n)) + n for n in nals if ((n[0] >> 1) & 0x3F) < 32)


def box(kind, body):
    return struct.pack(">I", 8 + len(body)) + kind + body


def full(kind, version, flags, body):
    return box(kind, struct.pack(">I", (version << 24) | flags) + body)


def heif(items, primary, props, assoc, refs, path):
    """items: (id, type, hidden, data); props: property boxes; assoc: id -> property numbers."""
    def meta(offsets):
        infe = b"".join(full(b"infe", 2, 1 if hidden else 0, struct.pack(">HH", i, 0) + t + b"\0")
                        for i, t, hidden, _ in items)
        iloc = struct.pack(">BBH", 0x44, 0x00, len(items))
        for (i, _, _, data), off in zip(items, offsets):
            iloc += struct.pack(">HHHII", i, 0, 1, off, len(data))
        iref = b"".join(box(kind, struct.pack(">HH", src, len(dst)) + b"".join(struct.pack(">H", d) for d in dst))
                        for kind, src, dst in refs)
        ipma = struct.pack(">I", len(assoc))
        for i, numbers in assoc.items():
            ipma += struct.pack(">HB", i, len(numbers)) + bytes(0x80 | n for n in numbers)
        body = full(b"hdlr", 0, 0, b"\0" * 4 + b"pict" + b"\0" * 12 + b"\0")
        body += full(b"pitm", 0, 0, struct.pack(">H", primary))
        body += full(b"iinf", 0, 0, struct.pack(">H", len(items)) + infe)
        body += full(b"iloc", 0, 0, iloc)
        if refs:
            body += full(b"iref", 0, 0, iref)
        body += box(b"iprp", box(b"ipco", b"".join(props)) + full(b"ipma", 0, 0, ipma))
        return full(b"meta", 0, 0, body)

    ftyp = box(b"ftyp", b"heic" + struct.pack(">I", 0) + b"mif1heic")
    size = len(ftyp) + len(meta([0] * len(items))) + 8
    offsets, at = [], size
    for _, _, _, data in items:
        offsets.append(at)
        at += len(data)
    mdat = box(b"mdat", b"".join(d for _, _, _, d in items))
    open(path, "wb").write(ftyp + meta(offsets) + mdat)


def ispe(w, h):
    return full(b"ispe", 0, 0, struct.pack(">II", w, h))


def main():
    with tempfile.TemporaryDirectory() as tmp:
        whole = hevc(quarters(W, H), tmp)
        heif([(1, b"hvc1", False, slices(whole))], 1, [box(b"hvcC", hvcc(whole)), ispe(W, H)],
             {1: [1, 2]}, [], os.path.join(HERE, "plain.heic"))

        img, tiles = quarters(W, H), []
        for r in range(2):
            for c in range(2):
                tiles.append(hevc(img.crop((c * 64, r * 48, c * 64 + 64, r * 48 + 48)), tmp))
        grid = struct.pack(">BBBBHH", 0, 0, 1, 1, W, H)  # 2 rows, 2 columns
        items = [(1, b"grid", False, grid)] + [(i + 2, b"hvc1", True, slices(t)) for i, t in enumerate(tiles)]
        props = [box(b"hvcC", hvcc(tiles[0])), ispe(64, 48), ispe(W, H)]
        assoc = {1: [3], **{i: [1, 2] for i in range(2, 6)}}
        heif(items, 1, props, assoc, [(b"dimg", 1, [2, 3, 4, 5])], os.path.join(HERE, "grid.heic"))

        src = os.path.join(tmp, "q.png")
        quarters(W, H).save(src)
        subprocess.run(["convert", src, "-quality", "80", os.path.join(HERE, "picture.avif")], check=True)


if __name__ == "__main__":
    sys.exit(main())
