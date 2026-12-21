"""Takes every screenshot of the guide from a running emulator, with adb only.

    python shots.py <en|id> <out_dir> <data_dir> [light|dark] [name ...]

The emulator (1080x2400) needs FileKit and the Media plugin installed and file access granted.
Only the folder Download/Trip and FileKit's own data on the emulator are touched."""

import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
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


def nodes():
    for _ in range(4):
        sh("uiautomator dump /sdcard/ui.xml")
        try:
            root = ET.fromstring(adb("exec-out", "cat", "/sdcard/ui.xml"))
            return [(n.get("text") or n.get("content-desc") or "", [int(v) for v in re.findall(r"\d+", n.get("bounds"))])
                    for n in root.iter("node")]
        except ET.ParseError:
            time.sleep(0.5)
    raise SystemExit("no UI dump")


def pos(label, last=False, prefix=False):
    for _ in range(4):
        hits = [b for t, b in nodes() if (t.lower().startswith(label.lower()) if prefix else t.lower() == label.lower())]
        if hits:
            x0, y0, x1, y1 = hits[-1 if last else 0]
            return (x0 + x1) // 2, (y0 + y1) // 2
        time.sleep(0.5)
    raise LookupError(f"not on screen: {label}")


FIXED = {}  # places that never move: one slow UI dump each is enough


def tap(label, fixed=False, **k):
    x, y = FIXED.get(label) or pos(label, **k)
    if fixed:
        FIXED[label] = x, y
    sh(f"input tap {x} {y}")
    time.sleep(0.8)


def hold(label):
    x, y = pos(label)
    sh(f"input swipe {x} {y} {x} {y} 900")
    time.sleep(0.6)


def shot(name):
    time.sleep(0.4)
    (out / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p"))
    print(name, flush=True)


def start():
    sh(f"am force-stop {APP}; am start -W -n {APP}/.MainActivity")
    time.sleep(1)


def folder():
    start(); tap(L["files"], fixed=True, last=True); tap("Download", fixed=True); tap("Trip", fixed=True)


def pick(*files, menu=None):
    folder()
    hold(files[0])
    for f in files[1:]:
        tap(f)
    if menu:
        tap(L["more"], fixed=True); tap(L[menu])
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


def plugins():
    start(); tap(L["settings"]); tap(L["plugins_manage"]) if any(t == L["plugins_manage"] for t, _ in nodes()) else tap(L["plugins"], last=True)
    shot("plugins")


def permission():
    """Run by name, after: adb shell appops set id.filekit.app MANAGE_EXTERNAL_STORAGE deny"""
    start(); shot("permission")


def locked():
    """Run by name, with the Media plugin uninstalled."""
    pick("voice-note.wav"); tap(L["convert"]); shot("convert_locked")
    tap("MP3", prefix=True); shot("plugin_sheet")


SCENES = [settings, home, files, select, convert, compress, images, images_to_pdf, merge, split, pages, pdf_to_images,
          compress_pdf, protect, unlock, archive, extract, audio, video, metadata, jobs, trash, plugins]

# clean status bar
sh("settings put global sysui_demo_allowed 1")
for extra in ("enter", "clock -e hhmm 0930", "battery -e level 100 -e plugged false", "network -e wifi show -e level 4 -e mobile hide",
              "notifications -e visible false"):
    sh(f"am broadcast -a com.android.systemui.demo -e command {extra}")
sh(f"rm -r {DIR}; mkdir -p {DIR}")
for f in sorted(data.iterdir()):
    adb("push", str(f), DIR + "/")

if "permission" not in only:  # language, theme, and a clean history
    start(); sh("input tap 996 211"); time.sleep(1.2)
    tap(L["language_id" if lang == "id" else "language_en"]); time.sleep(1)
    tap(L["theme_" + theme]); time.sleep(1)
    tap(L["clear_data"]); tap(L["clear_data_confirm"]); time.sleep(4)  # until the message is gone

for scene in [globals()[n] for n in only] if only else SCENES:
    try:
        scene()
    except LookupError as e:
        print("FAILED", scene.__name__, e, flush=True)
