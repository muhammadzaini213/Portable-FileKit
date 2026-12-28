"""Takes every screenshot of the guide from a running emulator, with adb only.

    python shots.py <en|id> <out_dir> <data_dir> [light|dark] [name ...]

The emulator (1080x2400) needs FileKit and its plugins installed and file access granted; the
workflow "Guide screenshots" sets one up. Only the folder Download/Trip and FileKit's own data on
the emulator are touched. PEER is the other device of a transfer (desktop/wlan/examples/peer.rs)."""

import math
import os
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

from labels import fill, load

lang, out, data = sys.argv[1], Path(sys.argv[2]), Path(sys.argv[3])
theme = sys.argv[4] if len(sys.argv) > 4 else "light"
only = sys.argv[5:]
L = load(lang)
APP, DIR = "id.filekit.app", "/sdcard/Download/Trip"
out.mkdir(parents=True, exist_ok=True)


def adb(*a, **k):
    return subprocess.run(["adb", *a], capture_output=True, check=False, **k).stdout


def sh(cmd):
    return adb("shell", cmd).decode()


API = int(sh("getprop ro.build.version.sdk"))


def fetch(path):
    """A file from the emulator. Not with exec-out, which Android 5 may not have."""
    with tempfile.TemporaryDirectory() as there:
        to = Path(there) / "file"
        adb("pull", path, str(to))
        return to.read_bytes() if to.exists() else b""


def nodes():
    said = ""
    for _ in range(6):
        sh("rm -f /data/local/tmp/ui.xml")
        said = sh("uiautomator dump /data/local/tmp/ui.xml 2>&1")
        try:
            root = ET.fromstring(fetch("/data/local/tmp/ui.xml"))
            return [(n.get("text") or n.get("content-desc") or "", [int(v) for v in re.findall(r"\d+", n.get("bounds"))])
                    for n in root.iter("node")]
        except ET.ParseError:
            time.sleep(1)
    raise LookupError(f"UI dump: {said.strip()[-600:]}")


def crash():
    """What the last crash was, once: of Java, or of native code (libc, DEBUG)."""
    log = sh("logcat -d -v brief AndroidRuntime:E libc:F DEBUG:V '*:S'")
    sh("logcat -c")
    return "\n".join(line for line in log.splitlines() if "beginning of" not in line)[-3500:]


def plain(text):
    """The dump of an old Android spoils letters like "…"."""
    return re.sub(r"[^a-z0-9:()/-]", "", text.lower()) if API < 26 else text.lower()


def pos(label, last=False, prefix=False, inside=False):
    want = plain(label)
    for turn in range(7):
        hits = [b for t, b in nodes() if (want in plain(t) if inside else plain(t).startswith(want) if prefix else plain(t) == want)]
        if hits:
            x0, y0, x1, y1 = hits[-1 if last else 0]
            return (x0 + x1) // 2, (y0 + y1) // 2
        time.sleep(0.5)
        if turn >= 2:  # further down in a menu, a dialog or a list
            sh("input swipe 850 1650 850 1150 400")
            time.sleep(0.6)
    raise LookupError(f"not on screen: {label}")


FIXED = {}  # places that never move: one slow UI dump each is enough


def tap(label, fixed=False, **k):
    x, y = FIXED.get(label) or pos(label, **k)
    if fixed:
        FIXED[label] = x, y
    sh(f"input tap {x} {y}")
    time.sleep(0.8)


def tile(label):
    """A tool on Home, which must not lie under the bar with the tabs."""
    for _ in range(8):
        hit = next((b for t, b in nodes() if plain(t) == plain(label)), None)
        if hit and hit[3] < 1900:
            return tap(label)
        sh("input swipe 540 1600 540 1000 500")
        time.sleep(0.8)
    raise LookupError(f"no tool {label}")


def hold(label):
    x, y = pos(label)
    for _ in range(4):
        if y < 1900:
            break
        sh("input swipe 540 1600 540 1200 500")  # the last row may lie under the bars at the bottom
        time.sleep(0.8)
        x, y = pos(label)
    sh(f"input swipe {x} {y} {x} {y} 900")
    time.sleep(0.6)


def write(text):
    sh("input text " + shlex.quote(text.replace(" ", "%s")))
    time.sleep(0.6)


def write_all(text):
    """A slow emulator can lose letters of a long text."""
    bare = lambda t: re.sub(r"[^a-z0-9]", "", t.lower())
    for _ in range(3):
        write(text)
        if any(bare(t) == bare(text) for t, _ in nodes()):
            return
        sh("input keyevent MOVE_END; input keyevent " + "DEL " * (len(text) + 12))
    raise LookupError(f"all of {len(text)} letters; there is {[t for t, _ in nodes() if t]}")


def fill_in(hint, text):
    tap(hint, prefix=True)
    write(text)
    pos(text)  # all of it arrived


def shot(name):
    time.sleep(0.4)
    sh("screencap -p /data/local/tmp/shot.png")
    (out / f"{name}.png").write_bytes(fetch("/data/local/tmp/shot.png"))
    print(name, flush=True)


def start():
    sh(f"am force-stop {APP}.plugin.viewer; am force-stop {APP}; am start -W -n {APP}/.MainActivity")
    time.sleep(1)


def folder():
    """Opens the folder with the sample files. The remembered places are quick, but a tap can come before the list is there."""
    start(); tap(L["files"], fixed=True, last=True); tap("Download", fixed=True); tap("Trip", fixed=True)
    if not any(t.endswith("/Download/Trip") for t, _ in nodes()):
        for label in "Download", "Trip":
            FIXED.pop(label, None)
        start(); tap(L["files"], last=True); tap("Download", fixed=True); tap("Trip", fixed=True)


def pick(*files, menu=None, again=True):
    folder()
    hold(files[0])
    for f in files[1:]:
        tap(f)
    if menu:
        tap(L["more"], fixed=True)
        try:
            tap(L[menu])
        except LookupError:  # a slow emulator can miss a long press
            if not again:
                raise
            return pick(*files, menu=menu, again=False)
        time.sleep(0.8)


# ---- Scenes ------------------------------------------------------------------------
def settings():
    start(); tap(L["settings"]); shot("settings")


def home():
    start(); shot("home")


def files():
    folder(); shot("files")


def select():
    pick("clouds.jpg", "provence.jpg"); shot("select"); tap(L["more"], fixed=True); shot("menu")


def convert():
    pick("clouds.jpg", "provence.jpg"); tap(L["convert"]); shot("convert")
    if wrong := [t for t, _ in nodes() if t.split(" ")[0] in ("MP4", "AAC", "WAV", "MP3")]:
        raise LookupError(f"only formats for pictures, but {wrong}")
    tap("PNG")
    shot("convert_warn")


def compress():
    pick("clouds.jpg", "provence.jpg", menu="tool_compress"); shot("compress")
    tap(L["compress_target"]); shot("compress_target")


def images():
    pick("clouds.jpg", "provence.jpg", menu="tool_images"); shot("images")


def images_to_pdf():
    pick("clouds.jpg", "provence.jpg", menu="tool_images_to_pdf"); shot("images_to_pdf")


def merge():
    pick("budget.pdf", "trip-report.pdf", menu="tool_merge_pdf"); shot("merge")


def split():
    pick("trip-report.pdf", menu="tool_split_pdf"); shot("split")


def pages():
    pick("trip-report.pdf", menu="tool_pdf_pages"); time.sleep(1.5); shot("pages")


def pdf_to_images():
    pick("trip-report.pdf", menu="tool_pdf_to_images"); shot("pdf_to_images")


def compress_pdf():
    pick("trip-report.pdf", menu="tool_compress"); shot("compress_pdf")


def protect():
    pick("trip-report.pdf", menu="tool_protect_pdf"); shot("protect")


def unlock():
    pick("trip-report.pdf", menu="tool_unlock_pdf"); shot("unlock")


def archive():
    pick("budget.pdf", "trip-report.pdf", menu="archive_menu"); shot("archive")


def extract():
    pick("documents.zip", menu="tool_extract"); shot("extract")


def audio():
    pick("voice-note.wav", menu="tool_audio"); shot("audio")


def video():
    pick("valley-walk.mp4", menu="tool_video"); shot("video")


def metadata():
    pick("clouds.jpg", "trip-report.pdf", menu="tool_metadata"); time.sleep(1); shot("metadata")


def jobs():
    """Runs three real jobs, then shows Home with recent files, the history and one job."""
    pick("clouds.jpg", "provence.jpg", menu="tool_images_to_pdf"); tap(L["pdf_create"]); time.sleep(3)
    pick("budget.pdf", "trip-report.pdf", menu="tool_merge_pdf"); tap(L["pdf_merge"], last=True); time.sleep(3)
    pick("clouds.jpg", "provence.jpg", menu="tool_compress")
    tap(L["compress"], last=True); time.sleep(4)
    start(); shot("home_recent")
    tap(L["history"]); shot("history")
    tap(fill(L["job_compress"], 2)); shot("job")


def trash():
    pick("valley-walk.mp4"); tap(L["delete"]); shot("delete")
    tap(L["delete"], last=True); time.sleep(1)
    tap(L["trash"]); shot("trash")
    tap(L["restore"]); time.sleep(1)


def rename_many():
    pick("clouds.jpg", "provence.jpg", "monument-valley.jpg", menu="rename")
    fill_in(L["rename_name_hint"], "Holiday"); tap(L["rename_number"], prefix=True); time.sleep(1); shot("rename_many")


def folders():
    pick("Photos", menu="tool_folders"); time.sleep(1.5); shot("folders")


def sheets():
    pick("clouds.jpg", "provence.jpg", "monument-valley.jpg", menu="tool_images_to_pdf"); time.sleep(1)
    tap("4"); time.sleep(1.5); shot("sheets")


def number_pdf():
    pick("trip-report.pdf", menu="tool_number_pdf"); shot("number_pdf")


def watermark():
    pick("trip-report.pdf", menu="tool_watermark_pdf"); shot("watermark")


def redact():
    pick("letter.pdf", menu="tool_redact_pdf"); time.sleep(2)
    fill_in(L["redact_words_hint"], "Hartono"); time.sleep(0.6); shot("redact")


def sign():
    pick("letter.pdf", menu="tool_sign_pdf"); time.sleep(1)
    x, y = pos(L["sign_draw"].upper())
    # a signature: loops that get smaller, and a line under them
    path = [(300 + i * 7, y + 170 - 80 * math.exp(-i / 40) * math.sin(i / 3.2)) for i in range(70)]
    path += [(790 - i * 15, y + 235 + i % 3) for i in range(30)]
    events = ["DOWN"] + ["MOVE"] * (len(path) - 2) + ["UP"]
    if API < 26:  # no "input motionevent": two strokes will do
        sh(f"input swipe 300 {y + 170} 700 {y + 90} 400; input swipe 350 {y + 90} 760 {y + 200} 400")
        time.sleep(1)
        return shot("sign")
    sh("; ".join(f"input motionevent {e} {int(px)} {int(py)}" for e, (px, py) in zip(events, path)))
    time.sleep(1); shot("sign")


def ocr():
    pick("page-photo.jpg", menu="tool_ocr"); shot("ocr")


def scan():
    pick("page-photo.jpg", menu="tool_scan"); time.sleep(2); shot("scan_corners")
    tap(L["scan_keep"]); time.sleep(2.5); shot("scan_save")


def frames():
    pick("valley-walk.mp4", menu="tool_frames"); shot("frames")


def slideshow():
    pick("clouds.jpg", "provence.jpg", "voice-note.wav", menu="tool_slideshow"); time.sleep(1); shot("slideshow")


def codes():
    pick("wifi-code.png", menu="tool_read_codes"); time.sleep(2); shot("codes_read")
    start(); tile(L["tool_create_code"]); time.sleep(1)
    tap(L["codes_type_link"]); fill_in(L["codes_url"], "example.com/menu"); time.sleep(0.6); shot("codes_create")


def viewer():
    folder(); tap("monument-valley.jpg"); time.sleep(3); shot("viewer_picture")
    folder(); sh("logcat -c"); tap("valley-walk.mp4"); time.sleep(4); shot("viewer_video")
    if any("be played here" in t for t, _ in nodes()):
        lines = [x for x in sh("logcat -d -v brief").splitlines() if re.search(r"mediaserver|player|omx|codec|extractor|media|viewer", x, re.I)]
        # The media service of the Android 5 emulator itself crashes on films (>>> /system/bin/mediaserver <<<).
        known = API < 26 and any("mediaserver <<<" in x for x in lines)
        print("no film on this emulator" if known else "FAILED viewer: the film does not play\n" + "\n".join(lines[-60:]), flush=True)
    folder(); tap("voice-note.wav"); time.sleep(3); shot("viewer_audio")


def reads(page, pages):
    """The reader shows this page, and says so."""
    want = plain(fill(L["book_page"], page, pages))
    for _ in range(8):
        texts = [plain(t) for t, _ in nodes()]
        if want in texts:
            return print("reads page", page, flush=True)
        time.sleep(1)
    raise LookupError(f"page {page} of {pages}; there is {texts}")


def reader():
    """Reads, is killed, and goes on at the same page, also after the book got another name and folder."""
    folder(); tap("trip-report.pdf"); reads(1, 5); shot("reader")
    sh("input swipe 900 1200 150 1200 150"); reads(2, 5)
    sh("input tap 1000 1200"); reads(3, 5)
    sh("input swipe 150 1200 900 1200 150"); reads(2, 5)
    sh("input swipe 900 1200 150 1200 150"); reads(3, 5); time.sleep(1); shot("reader_page")
    sh(f"am force-stop {APP}")
    start(); said(fill(L["book_page"], 3, 5)); shot("home_book")
    sh(f"mkdir -p {DIR}/Shelf && mv {DIR}/trip-report.pdf '{DIR}/Shelf/A new name.pdf'")
    try:
        tap(fill(L["book_page"], 3, 5)); time.sleep(2); reads(3, 5)
        tap("3 / 5"); time.sleep(1); shot("reader_go"); write("5"); tap(L["book_go"]); reads(5, 5); shot("reader_bars")
        sh("input tap 540 700 & sleep 0.12; input tap 540 700; wait"); time.sleep(2.5); shot("reader_zoom")
        folder(); tap("Shelf"); tap("A new name.pdf"); reads(5, 5)
    finally:
        sh(f"mv '{DIR}/Shelf/A new name.pdf' {DIR}/trip-report.pdf; rm -r {DIR}/Shelf")
    start(); said("A new name")
    folder(); tap("trip-report.pdf"); reads(5, 5)
    folder(); tap("budget.pdf"); reads(1, 2)
    start()
    for _ in range(2):  # past the section at the top, which has the same name
        sh("input swipe 540 1600 540 800 400"); time.sleep(0.6)
    tile(L["tool_books"]); time.sleep(1); said("budget"); said("trip-report"); shot("books")


def reader_ways():
    """A PDF with links and chapters: there and back, and bookmarks that stay."""
    names = ["Packing", "The hills", "Rain at the pass", "The coast road", "A boat to the island", "The way home"]
    middle, ribbon = "input tap 540 1750", L["book_mark"]
    with tempfile.TemporaryDirectory() as there:
        from reportlab.lib.pagesizes import A4
        from reportlab.pdfgen import canvas
        c = canvas.Canvas(there + "/walking-notes.pdf", pagesize=A4)
        c.setFont("Helvetica-Bold", 30); c.drawString(60, 740, "Walking notes")
        for i, name in enumerate(names):
            y = 670 - 34 * i
            c.setFont("Helvetica", 17); c.drawString(60, y, name); c.drawRightString(535, y, str(i + 2))
            c.linkRect("", f"part{i}", (60, y - 8, 535, y + 20), Border="[0 0 0]")
        c.showPage()
        for i, name in enumerate(names):
            c.bookmarkPage(f"part{i}"); c.addOutlineEntry(name, f"part{i}", int(i in (2, 4)))
            c.setFont("Helvetica-Bold", 26); c.drawString(60, 740, name); c.setFont("Helvetica", 14)
            for k in range(18):
                c.drawString(60, 690 - 26 * k, "Notes about the route, the weather and the places we stopped at."[:64 - (k * 7) % 23])
            c.showPage()
        c.save()
        adb("push", there + "/walking-notes.pdf", DIR + "/")
    back = L["book_return"].split("%")[0].strip()
    folder(); tap("walking-notes.pdf"); reads(1, 7)
    x0, y0, x1, y1 = next(b for t, b in nodes() if plain(t) == plain(fill(L["book_page"], 1, 7)))
    scale = min((x1 - x0) / 595, (y1 - y0) / 842)
    # The number of the fourth line: at the edge that turns the page elsewhere.
    sh(f"input tap {round((x0 + x1) / 2 + (531 - 297.5) * scale)} {round((y0 + y1) / 2 + (842 - 574 - 421) * scale)}")
    reads(5, 7); time.sleep(1); shot("reader_link")
    tap(back, prefix=True); reads(1, 7)
    sh(middle); time.sleep(1); tap(L["book_lists"]); time.sleep(1); shot("reader_contents")
    tap("Rain at the pass"); reads(4, 7)
    sh(middle); time.sleep(1); tap(ribbon); time.sleep(0.6); said(L["book_unmark"]); shot("reader_marked")
    sh("input keyevent 4"); reads(1, 7)
    sh(middle); time.sleep(1); tap(ribbon); sh(middle); time.sleep(1); sh("input tap 1000 1750"); reads(2, 7)
    sh(f"am force-stop {APP}")
    folder(); tap("walking-notes.pdf"); reads(2, 7)
    tap(L["book_lists"]); time.sleep(1); tap(L["book_marks"]); time.sleep(1)
    said("Rain at the pass"); shot("reader_marks")
    tap(L["book_unmark"]); time.sleep(1); said("Rain at the pass")  # the first one is that of page 1
    if any(plain(t) == plain(fill(L["book_mark_page"], 1)) for t, _ in nodes()):
        raise LookupError("a bookmark that was removed is gone")
    tap("Rain at the pass"); reads(4, 7)
    sh(middle); time.sleep(1); said(L["book_unmark"])
    sh(f"rm {DIR}/walking-notes.pdf")


def leaf(words):
    """The page of the EPUB on the screen holds these words."""
    for _ in range(12):
        texts = [plain(t) for t, _ in nodes()]
        if any(t.startswith(plain(L["viewer_book_page"].split(" ")[0])) and plain(words) in t for t in texts):
            return print("reads", words, flush=True)
        time.sleep(1)
    raise LookupError(f"a page with {words}; there is {texts}")


def epub():
    """An EPUB: contents, the way back, and search."""
    middle, on = "input tap 540 1750", "input swipe 900 1200 150 1200 150"
    folder(); tap("harbour-road.epub"); leaf("The Harbour Road")
    sh(on); leaf("left the city before the sun"); time.sleep(1); shot("epub_page")
    sh(middle); time.sleep(1); tap(L["viewer_book_lists"]); time.sleep(1); shot("epub_contents")
    tap("Rain at the station"); leaf("long grey ropes")
    tap(L["viewer_book_return"].split("%")[0].strip(), prefix=True); leaf("left the city before the sun")
    sh(middle); time.sleep(1); tap(L["viewer_book_search"]); time.sleep(1); write("lamp"); time.sleep(2); sh("input keyevent 66"); time.sleep(1); shot("epub_search")
    tap("forty posts nineteen", inside=True); leaf("Of its forty posts"); time.sleep(1); shot("epub_found")


def epub_marks():
    """A bookmark in an EPUB stays at its words, with a larger text and after FileKit was killed."""
    middle = "input tap 540 1750"
    folder(); tap("harbour-road.epub"); leaf("They knew the weather")
    tap(L["viewer_book_mark"]); time.sleep(0.6); said(L["viewer_book_unmark"]); shot("epub_marked")
    tap(L["viewer_book_lists"]); time.sleep(1); tap("Rain at the station"); leaf("long grey ropes")
    sh(f"am force-stop {APP}.plugin.viewer; am force-stop {APP}")
    folder(); tap("harbour-road.epub"); leaf("long grey ropes")
    tap("A+", last=True); time.sleep(2)
    tap(L["viewer_book_lists"]); time.sleep(1); tap(L["viewer_book_marks"]); time.sleep(1); said(L["viewer_book_unmark"]); shot("epub_marks")
    x, y = pos(L["viewer_book_unmark"])
    sh(f"input tap 400 {y}"); leaf("They knew the weather")
    sh(middle); time.sleep(1); said(L["viewer_book_unmark"]); tap(L["viewer_book_unmark"]); time.sleep(0.6); said(L["viewer_book_mark"])
    tap("A−"); time.sleep(2)


def epub_again():
    """With a larger text and after it was killed, the book goes on at the same place."""
    # Android 5 says neither + nor −, so the last and the first of the two.
    folder(); tap("harbour-road.epub"); leaf(""); sh("input tap 540 1750"); time.sleep(1)
    if not any(plain(t) == plain(L["viewer_book_lists"]) for t, _ in nodes()):
        sh("input tap 540 1750"); time.sleep(1)
    tap(L["viewer_book_lists"]); time.sleep(1); tap("The way back"); leaf("The same driver")
    sh("input tap 540 1750"); time.sleep(1); tap("A+", last=True); time.sleep(2); leaf("The same driver"); shot("epub_larger")
    sh(f"am force-stop {APP}.plugin.viewer; am force-stop {APP}")
    start(); said("harbour-road"); shot("home_epub")
    tap("harbour-road"); leaf("The same driver"); tap("A−"); time.sleep(2); leaf("The same driver")


def epub_problems():
    """A damaged EPUB and one with copy protection: a message, not a crash."""
    with tempfile.TemporaryDirectory() as there:
        book = (data / "harbour-road.epub").read_bytes()
        Path(there, "a damaged book.epub").write_bytes(book[:900])
        Path(there, "a locked book.epub").write_bytes(book)
        with zipfile.ZipFile(there + "/a locked book.epub", "a") as z:
            z.writestr("META-INF/encryption.xml", '<encryption><CipherReference URI="OEBPS/chapter1.xhtml"/></encryption>')
        for name, text in ("a damaged book.epub", "book_broken"), ("a locked book.epub", "book_locked"):
            adb("push", f"{there}/{name}", DIR + "/")
            folder(); tap(name); time.sleep(2); said(L["viewer_" + text])
            sh(f"rm '{DIR}/{name}'")


def reader_problems():
    """A damaged book and one with a password: a message, not a crash."""
    with tempfile.TemporaryDirectory() as there:
        from reportlab.lib import pdfencrypt
        from reportlab.pdfgen import canvas
        locked = canvas.Canvas(there + "/a locked book.pdf", encrypt=pdfencrypt.StandardEncryption("secret", canPrint=0))
        locked.drawString(100, 700, "secret"); locked.save()
        Path(there, "a damaged book.pdf").write_bytes((data / "budget.pdf").read_bytes()[:900])
        for name, text in ("a damaged book.pdf", "book_broken"), ("a locked book.pdf", "book_locked"):
            adb("push", f"{there}/{name}", DIR + "/")
            folder(); tap(name); time.sleep(2); said(L[text]); shot("reader_" + text[5:])
            sh(f"rm '{DIR}/{name}'")


def open_from():
    """What another app does when it opens a file: FileKit is offered, and shows it."""
    for kind, name, screen in (("image/jpeg", "clouds.jpg", "ViewerActivity"), ("audio/x-wav", "voice-note.wav", "ViewerActivity"),
                               ("video/mp4", "valley-walk.mp4", "ViewerActivity"), ("application/pdf", "budget.pdf", "ReaderActivity"),
                               ("application/epub+zip", "harbour-road.epub", "BookActivity")):
        sh(f"am force-stop {APP}.plugin.viewer; am force-stop {APP}; logcat -c")
        if API >= 26 and "OpenActivity" not in (offered := sh(f"cmd package query-activities -a android.intent.action.VIEW -c android.intent.category.DEFAULT -d content://media/1 -t {kind}")):
            raise LookupError(f"FileKit among the apps for {kind}: {offered[-600:]}")
        sh(f"am start -W -a android.intent.action.VIEW -d file://{DIR}/{name} -t {kind} -n {APP}/.OpenActivity"); time.sleep(3)
        top = sh("dumpsys activity activities | grep -E 'ResumedActivity|mFocusedActivity'")
        if screen not in top:
            raise LookupError(f"{screen} for {name}: {top}")
        print("opened", name, flush=True)
    shot("open_from")
    if API < 30:  # a file that adb brought is in the media store at once only since Android 11
        return
    rows = sh("content query --uri content://media/external/images/media --projection _id:_data")
    hit = re.search(r"_id=(\d+), _data=\S*/Trip/clouds.jpg", rows)
    if not hit:
        raise LookupError(f"clouds.jpg in the media store: {rows[-400:]}")
    sh(f"am force-stop {APP}.plugin.viewer; am start -W -a android.intent.action.VIEW -d content://media/external/images/media/{hit[1]} -t image/jpeg -n {APP}/.OpenActivity")
    time.sleep(3); said("clouds.jpg")
    sh("input swipe 900 1200 150 1200 100"); time.sleep(2); said("monument-valley.jpg")
    print("opened from the gallery, with its neighbours", flush=True)


def transfer():
    """Shows a code, then takes three real files from another program over the emulator's network."""
    pick("clouds.jpg", "trip-report.pdf", menu="transfer_send"); shot("transfer_send")
    tap(L["transfer_show_code"]); time.sleep(3); shot("transfer_code")
    if "PEER" not in os.environ:
        return print("FAILED transfer: no PEER", flush=True)
    with tempfile.TemporaryDirectory() as there:
        for name in ("budget.pdf", "provence.jpg", "valley-walk.mp4"):
            shutil.copy(data / name, there)
        peer = subprocess.Popen([os.environ["PEER"], "host-send", there], stdout=subprocess.PIPE, text=True,
                                env={**os.environ, "FILEKIT_LAN": "1", "FILEKIT_NAME": "Laptop"})
        try:
            code = peer.stdout.readline().strip()
            start(); tile(L["tool_transfer"]); tap(L["transfer_receive_files"]); shot("transfer_receive")
            tap(L["transfer_type_code"]); write_all(code); tap(L["transfer_connect"]); time.sleep(3); shot("transfer_offer")
            tap(L["transfer_accept"]); time.sleep(5); shot("transfer_done")
            print("transfer: the other side ended with", peer.wait(20), flush=True)
        except subprocess.TimeoutExpired:
            print("FAILED transfer: the other side still waits", flush=True)
        finally:
            peer.kill()


def plugins():
    start(); tap(L["settings"]); tap(L["plugins_manage"]) if any(t == L["plugins_manage"] for t, _ in nodes()) else tap(L["plugins"], last=True)
    shot("plugins")


def cancel(again=True):
    """A video job that is stopped halfway ends as cancelled, not as a damaged file."""
    pick("valley-walk.mp4", menu="tool_video"); tap(L["convert"], last=True)
    tap(L["history"])  # not start(): that would end the job
    try:
        tap(L["cancel_job"])
    except LookupError:
        return print("the video was done before it could be cancelled", flush=True)
    if any(L["close"].lower() == t.lower() for t, _ in nodes()):
        return print("the video was done just before it could be cancelled", flush=True)
    began = time.time()
    while time.time() - began < 60 and not (state := ended()):
        time.sleep(2)
    if state == "done" and again:  # the tap came too late
        return cancel(again=False)
    shot("cancelled")
    print("cancelled" if state == "cancelled" else f"FAILED cancel: {state}", flush=True)


def launcher():
    """The icon as the launcher cuts it, on the home screen's list of all apps."""
    sh("input keyevent HOME"); time.sleep(2); sh("input swipe 540 1900 540 500 300"); time.sleep(2); shot("launcher")
    said("FileKit")


def permission():
    """Run by name, after: adb shell appops set id.filekit.app MANAGE_EXTERNAL_STORAGE deny"""
    start(); shot("permission")


def made(name, wait=40):
    """A file or folder that a job makes, with something in it."""
    for _ in range(wait):
        if any(int(v) > 0 for v in re.findall(r"\s(\d+)\s+\d{4}-\d\d-\d\d", sh(f"ls -l {shlex.quote(DIR + '/' + name)}"))):
            return print("made", name, flush=True)
        time.sleep(1)
    raise LookupError(f"file {name}; there is {sh(f'ls {DIR}').split(chr(10))}")


def said(text):
    if not any(plain(text) in plain(t) for t, _ in nodes()):
        raise LookupError(f"text {text}")


def password(text):
    """The dump of Android 5 leaves password fields out, but the only field of a dialog has the cursor."""
    write(text) if API < 26 else fill_in(L["archive_password"], text)


# Android 5 to 7: jobs that take another way there, and what says that it needs a newer Android.
def old_zip():
    pick("budget.pdf", "trip-report.pdf", menu="archive_menu"); said(L["archive_needs_android"]); shot("old_archive")
    password("secret"); shot("old_password"); tap(L["archive_create"]); made("budget (archive).zip")
    with tempfile.TemporaryDirectory() as there:
        adb("pull", f"{DIR}/budget (archive).zip", there + "/a.zip")
        if not all(e.flag_bits & 1 for e in zipfile.ZipFile(there + "/a.zip").infolist()):
            raise LookupError("password in the ZIP")
    pick("budget (archive).zip", menu="tool_extract"); password("secret"); tap(L["tool_extract"], last=True)
    made("budget (archive)/trip-report.pdf")


def old_unzip():
    pick("documents.zip", menu="tool_extract"); tap(L["tool_extract"], last=True); made("documents/budget.pdf")


def old_picture():
    pick("clouds.jpg"); tap(L["convert"]); tap("WebP", prefix=True); tap(L["convert"], last=True); made("clouds (converted).webp")


def old_locked():
    pick("voice-note.wav"); tap(L["convert"]); shot("old_convert")
    tap("MP3", prefix=True); said(fill(L["needs_android"], "8.0")); shot("old_plugin")


def old_audio():
    pick("voice-note.wav"); tap(L["convert"]); tap("AAC / M4A", prefix=True); tap(L["convert"], last=True); made("voice-note (converted).m4a")


def ended():
    """How the newest job in the open history ended, or nothing while it runs."""
    try:
        texts = [t for t, _ in nodes()]
    except LookupError:  # no dump while a progress bar moves
        return ""
    if any(plain(t) == plain(L["cancel_job"]) for t in texts):
        return ""
    for t in texts:
        for state in ("done", "failed", "cancelled"):
            if plain(t).startswith(plain(L["state_" + state])):
                return state
    return ""


def job(files, menu, button, name, first=()):
    """Runs a tool to its end. A phone may refuse a video, but then FileKit has to say why."""
    sh("logcat -c")
    before = sh(f"ls {DIR}").split("\n")
    pick(*files, menu=menu)
    for label in first:
        tap(L[label])
    tap(L[button], last=True)
    tap(L["history"])
    began = time.time()
    while time.time() - began < 420 and not (state := ended()):
        time.sleep(3)
    shot(f"{state or 'running'}-{name}")
    (out / f"{name}.log.txt").write_text(sh("logcat -d -v threadtime"))
    new = [x.strip() for x in sh(f"ls {DIR}").split("\n") if x not in before]
    if state == "done" and new:
        made(new[0])
        sh(f"rm -r {shlex.quote(DIR + '/' + new[0])}")
        return print(f"done {name} in {time.time() - began:.0f} s", flush=True)
    if state:
        tap(L["state_" + state], prefix=True)
    text = " / ".join(t for t, _ in nodes() if t)
    if plain(L["job_error_media_unsupported"]) in plain(text):
        return print(f"refused {name}: this emulator has no encoder for it", flush=True)
    print(f"FAILED job {name}:", state, text, flush=True)


def small_film():
    """The software codecs of old emulators read small Baseline films only; phones have codecs of their own."""
    with tempfile.TemporaryDirectory() as there:
        film = there + "/a small film.mp4"
        subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc=s=320x240:r=15:d=6", "-f", "lavfi", "-i", "sine=300:d=6",
                        "-pix_fmt", "yuv420p", "-c:v", "libx264", "-profile:v", "baseline", "-qp", "12", "-c:a", "aac", film], check=True)
        adb("push", film, DIR + "/")


def old_sound():
    """Before Android 8 the video tool only takes the sound out of a film."""
    small_film()
    pick("a small film.mp4", menu="tool_video"); said(L["video_needs_android"]); shot("old_video")
    job(["a small film.mp4"], "tool_video", "convert", "sound")
    sh(f"rm {shlex.quote(DIR + '/a small film.mp4')}")


def make_small():
    small_film()
    job(["a small film.mp4"], "tool_video", "convert", "small")
    sh(f"rm {shlex.quote(DIR + '/a small film.mp4')}")


def make_video():
    job(["valley-walk.mp4"], "tool_video", "convert", "video")


def make_slideshow():
    job(["clouds.jpg", "provence.jpg"], "tool_slideshow", "slideshow_go", "slideshow", ["slideshow_hd"])


def make_webm():
    job(["clouds.jpg", "provence.jpg"], "tool_slideshow", "slideshow_go", "webm", ["slideshow_hd", "slideshow_webm"])


def old_frames():
    job(["valley-walk.mp4"], "tool_frames", "frames_go", "frames")


def old_clean():
    """The other scenes know where their files are in the list."""
    sh(f"cd {DIR} && rm -r budget*archive* documents clouds*converted* voice-note*converted*")
    start(); tap(L["settings"]); tap(L["clear_data"]); tap(L["clear_data_confirm"]); time.sleep(4)


def locked():
    """Run by name, with the Media plugin uninstalled."""
    pick("voice-note.wav"); tap(L["convert"]); shot("convert_locked")
    tap("MP3", prefix=True); shot("plugin_sheet")


SCENES = [settings, home, files, select, convert, compress, images, images_to_pdf, merge, split, pages, pdf_to_images,
          compress_pdf, protect, unlock, archive, extract, audio, video, metadata, jobs, trash, rename_many, folders, sheets, number_pdf, watermark,
          redact, sign, ocr, scan, frames, slideshow, codes, viewer, transfer, plugins, cancel, launcher, open_from, epub_problems, epub, epub_marks, epub_again, reader_problems, reader, reader_ways]
if API < 26:  # OCR and Media cannot be installed there
    SCENES = [old_zip, old_unzip, old_picture, old_locked, old_audio, old_frames, old_sound, old_clean] + [s for s in SCENES if s not in (ocr, slideshow, cancel, launcher)]

# clean status bar
sh("settings put global sysui_demo_allowed 1")
for extra in ("enter", "clock -e hhmm 0930", "battery -e level 100 -e plugged false", "network -e wifi show -e level 4 -e mobile hide",
              "notifications -e visible false"):
    sh(f"am broadcast -a com.android.systemui.demo -e command {extra}")
sh(f"rm -r {DIR}; mkdir -p {DIR}")
for f in sorted(data.iterdir()):
    adb("push", str(f), DIR + "/")  # with the folder Photos
sh("settings put secure show_ime_with_hard_keyboard 0")  # no keyboard over the dialogs

sh("logcat -c")
if "permission" not in only:  # language, theme, and a clean history
    start()
    x, y = next(((b[0] + b[2]) // 2, (b[1] + b[3]) // 2) for t, b in nodes() if t in [load(l)["settings"] for l in ("en", "id")])
    sh(f"input tap {x} {y}"); time.sleep(1.2)
    tap(L["language_id" if lang == "id" else "language_en"]); time.sleep(1)
    tap(L["theme_" + theme]); time.sleep(1)
    sh(f"pm clear {APP}.plugin.viewer")  # the size of the text in books
    tap(L["clear_data"]); tap(L["clear_data_confirm"]); time.sleep(4)  # until the message is gone

for scene in [globals()[n] for n in only] if only else SCENES:
    try:
        scene()
    except LookupError as e:
        (out / f"failed-{scene.__name__}.log.txt").write_text(sh("logcat -d -v threadtime -b main -b system -b crash"))
        print("FAILED", scene.__name__, e, crash(), flush=True)
        shot("failed-" + scene.__name__)
print("reached the end", flush=True)
