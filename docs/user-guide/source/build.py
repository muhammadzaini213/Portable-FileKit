"""Builds the FileKit user guide in English or Indonesian.

    python build.py <en|id> <shots_dir> <cover_image> <output.pdf>

<shots_dir> holds the PNG files made by shots.py in the same language. See README.md."""

import re
import shutil
import sys
from pathlib import Path

from PIL import Image

import manual_kit as mk
from labels import fill, load

lang, shots, cover, out = sys.argv[1], Path(sys.argv[2]), sys.argv[3], Path(sys.argv[4])
L = load(lang)
VERSION = (Path(__file__).resolve().parents[3] / "VERSION").read_text().split("+")[0]
DESKTOP = (Path(__file__).resolve().parents[3] / "desktop" / "src" / "i18n.js").read_text()
work = shots / "_composed"
work.mkdir(exist_ok=True)
for name in ("home", "office"):  # from desktop/tests/ui.sh
    shutil.copy(Path(__file__).parent / "desktop" / f"{name}-{lang}.png", work / f"desktop-{name}.png")


def t(en, id_):
    return id_ if lang == "id" else en


def esc(s):
    return s.replace("&", "&amp;").replace("<", "&lt;")


def U(key, *args):
    """A label exactly as the app shows it."""
    return mk.ui(esc(fill(L[key], *args)))


def B(key):
    """A dialog button: Android prints those in capitals."""
    return mk.ui(esc(L[key].upper()))


def Q(key, *args):
    """A message, in quotes."""
    return "“" + esc(fill(L[key], *args)) + "”"


C = mk.code_inline
CANCEL = mk.ui(t("CANCEL", "BATAL"))
MENU = '<font name="Symbol" color="#1c1c1c">⋮</font>'


# ---- Phone screenshots ---------------------------------------------------------------
def load_shot(name, dialog, top, bottom):
    im = Image.open(shots / f"{name}.png").convert("RGB")
    if not dialog:
        return im.crop((0, top, 1080, bottom)), (0, top)
    # the dialog is the only pure white area over the dimmed screen
    rows = [y for y in range(130, 2260) if im.getpixel((84, y)) == (255, 255, 255)]
    y0, y1 = min(rows), max(rows) + 1
    return im.crop((70, y0, 1010, y1)), (70, y0)


def fig(caption, *names, dialog=False, marks=(), legend=None, width=None, top=0, bottom=2270):
    """One screenshot or two side by side. marks: (shot number, x, y) in screen pixels.
    dialog: show only the dialog. top, bottom: show only this part of the screen."""
    parts = [load_shot(n, dialog, top, bottom) for n in names]
    scale, gap = 0.5, 36
    sized = [im.resize((round(im.width * scale), round(im.height * scale)), Image.LANCZOS) for im, _ in parts]
    sheet = Image.new("RGB", (sum(i.width for i in sized) + gap * (len(sized) - 1), max(i.height for i in sized)), "white")
    x, origin = 0, []
    for im in sized:
        sheet.paste(im, (x, 0))
        origin.append(x)
        x += im.width + gap
    name = "_".join(names) + ("_d" if dialog else "") + ".png"
    sheet.save(work / name)
    pts = [(round((mx - parts[i][1][0]) * scale + origin[i]), round((my - parts[i][1][1]) * scale)) for i, mx, my in marks]
    if width is None:
        width = (0.8 if len(names) == 2 else 0.42) if dialog else (0.66 if len(names) == 2 else 0.33)
    return mk.figure(name, caption, marks=pts, legend=legend, width=width)


def D(key):
    """A label of the desktop application."""
    texts = re.search(rf'^  {key}: \["(.*?)", "(.*?)"\]', DESKTOP, re.M)
    return mk.ui(esc(texts[2 if lang == "id" else 1]))


mk.WORDS.update(t({}, {"figure": "Gambar", "contents": "Daftar Isi", "edition": "Edisi"}))
if lang == "id":
    mk.NOTE_LABELS.update(note="CATATAN", tip="TIPS", warn="PENTING", caution="HATI-HATI")

mk.setup(
    title="Portable FileKit", subtitle=t("User Guide", "Panduan Pengguna"), shots=work, cover_image=cover, out=out,
    series=t("Offline file tools", "Alat file offline"),
    tagline=t(["Convert, compress and edit your files", "on your own device, without the internet"],
              ["Mengonversi, mengompres, dan mengedit file", "di perangkat sendiri, tanpa internet"]),
    edition="2.4", date=t("December 2026", "Desember 2026"),
    url="muhammadzaini213.github.io/Portable-FileKit", author="Muhammad Zaini",
    subject=t("User Guide for Portable FileKit", "Panduan Pengguna Portable FileKit"))

mk.CFG["work"] = work  # annotated figures: one folder per language, or the two books mix them up

story = mk.cover_and_front_matter(imprint=[
    t("<b>Portable FileKit — User Guide</b><br/>Edition 2.4, December 2026",
      "<b>Portable FileKit — Panduan Pengguna</b><br/>Edisi 2.4, Desember 2026"),
    t(f"This edition describes FileKit {VERSION} for Android with its four plugins, and for Windows, macOS and Linux in chapter 15. New since edition 1.0: tools for folders and mixed selections, renaming many files, page numbers, watermarks, redaction, signatures, frames, slideshows, the document scanner, text recognition, QR codes and barcodes, the viewer, reading PDF and EPUB books with bookmarks, sending and receiving, and the desktop application.",
      f"Edisi ini menjelaskan FileKit {VERSION} untuk Android dengan keempat pluginnya, dan untuk Windows, macOS, dan Linux di bab 15. Yang baru sejak edisi 1.0: alat untuk folder dan pilihan campuran, ganti nama banyak file, nomor halaman, watermark, sensor, tanda tangan, frame, slideshow, pemindai dokumen, pengenalan teks, kode QR dan barcode, penampil, pembaca PDF dan EPUB dengan penanda, kirim dan terima, serta aplikasi desktop."),
    t("The screenshots show sample files. Photographs: “Monument Valley” and “Province of the South of France” by OrbiteLambda, “Clouds” by Tibor Mokánszki, licensed under CC BY-SA 4.0; resized and cropped. The camera and location shown for them are made up.",
      "Tangkapan layar memakai file contoh. Foto: “Monument Valley” dan “Province of the South of France” karya OrbiteLambda, “Clouds” karya Tibor Mokánszki, berlisensi CC BY-SA 4.0; diubah ukurannya dan dipotong. Kamera dan lokasi yang tampil pada foto itu rekaan."),
    t("FileKit is free software under the GNU General Public License, version 3.",
      "FileKit adalah perangkat lunak bebas berlisensi GNU General Public License versi 3."),
])

# ---- 1 ---------------------------------------------------------------------------------
story += mk.chapter("1", t("Introduction", "Pendahuluan"),
                    t("What FileKit does, and how this guide is arranged.", "Apa yang dilakukan FileKit, dan bagaimana panduan ini disusun."),
                    t("Before you begin", "Sebelum mulai"))
story += [
    mk.H2(t("What FileKit does", "Apa itu FileKit")),
    mk.P(t("FileKit is a file manager with a set of <i>tools</i>: it converts, compresses and edits images, PDFs, audio, video and archives. All work is done on the phone. FileKit has no internet permission. Files leave the device only when you share them, or send them to another device of your own choice with an optional plugin; see chapter 12.",
           "FileKit adalah pengelola file dengan sejumlah <i>alat</i>: mengonversi, mengompres, dan mengedit gambar, PDF, audio, video, dan arsip. Semua dikerjakan di ponsel. FileKit tidak punya izin internet. File hanya keluar dari perangkat kalau kamu membagikannya, atau mengirimnya ke perangkat pilihanmu dengan plugin opsional; lihat bab 12.")),
    mk.P(t("Every piece of work is a <i>job</i>. A job runs in the background and writes its result as a new file next to the original.",
           "Setiap pekerjaan disebut <i>tugas</i>. Tugas berjalan di latar belakang dan menulis hasilnya sebagai file baru di samping file asli.")),
    mk.H2(t("How this guide is organised", "Susunan panduan ini")),
    mk.table([[t("You want to", "Kamu ingin"), t("Chapter", "Bab")],
              [t("Install FileKit and find your way around", "Memasang FileKit dan mengenal layarnya"), "2"],
              [t("Copy, move, rename, share or delete files, or look at them", "Menyalin, memindahkan, mengganti nama, membagikan, menghapus, atau melihat file"), "3"],
              [t("Follow a running job or look up an old one", "Memantau tugas yang berjalan atau melihat tugas lama"), "4"],
              [t("Change a file to another format", "Mengubah file ke format lain"), "5"],
              [t("Make files smaller", "Memperkecil file"), "6"],
              [t("Resize, crop or rotate images", "Mengubah ukuran, memotong, atau memutar gambar"), "7"],
              [t("Make, merge, split, stamp, redact, sign or lock PDFs", "Membuat, menggabung, memisah, menandai, menyensor, menandatangani, atau mengunci PDF"), "8"],
              [t("Pack and unpack archives", "Membuat dan mengekstrak arsip"), "9"],
              [t("Work with audio and video", "Mengolah audio dan video"), "10"],
              [t("Scan paper, recognise text, read or make codes", "Memindai kertas, mengenali teks, membaca atau membuat kode"), "11"],
              [t("Send files to another phone or computer", "Mengirim file ke ponsel atau komputer lain"), "12"],
              [t("Remove personal details from files", "Menghapus data pribadi dari file"), "13"],
              [t("Add what FileKit cannot do alone", "Menambah hal yang belum bisa dilakukan FileKit sendiri"), "14"],
              [t("Use FileKit on a computer", "Memakai FileKit di komputer"), "15"],
              [t("Understand a message", "Memahami sebuah pesan"), "16"]], [60, 10]),
    mk.H2(t("A typical job", "Alur yang umum")),
    mk.P(t(f"Open {U('files')}, go to a folder, and select one or more files by holding the first one. Choose a tool from the {MENU} menu, set its options, and confirm. A notification shows the progress; the result appears in the same folder.",
           f"Buka {U('files')}, masuk ke sebuah folder, lalu pilih satu file atau lebih dengan menahan file pertama. Pilih alat dari menu {MENU}, atur pilihannya, lalu konfirmasi. Notifikasi menampilkan kemajuannya; hasilnya muncul di folder yang sama.")),
    mk.H2(t("Conventions", "Konvensi")),
    *mk.bullets([
        t(f"Labels on the screen are printed in a bold sans-serif face, for example {U('settings')}.", f"Label di layar dicetak dengan huruf tebal tanpa kait, misalnya {U('settings')}."),
        t("Numbered steps are to be carried out in order.", "Langkah bernomor dikerjakan berurutan."),
        t("Numbered markers on a screenshot match the numbered list beneath it.", "Penanda bernomor pada gambar cocok dengan daftar bernomor di bawahnya."),
        t("<i>Important</i> points out something that prevents wrong results; <i>Caution</i> something that prevents losing data.", "<i>Penting</i> menandai hal yang mencegah hasil keliru; <i>Hati-hati</i> menandai hal yang mencegah kehilangan data."),
        t(f"File names and formats typed by you or made by FileKit are set in {C('monospace')}.", f"Nama file, baik yang kamu ketik maupun yang dibuat FileKit, dicetak dengan huruf {C('monospace')}."),
    ]),
]

# ---- 2 ---------------------------------------------------------------------------------
story += mk.chapter("2", t("Getting Started", "Memulai"),
                    t("Install FileKit, give it access to your files, and get to know the two main screens.", "Pasang FileKit, beri akses ke file, dan kenali dua layar utamanya."),
                    t("Installation and orientation", "Pemasangan dan pengenalan"))
story += [
    mk.H2(t("Requirements", "Kebutuhan")),
    mk.P(t("FileKit runs on Android 5.0 or newer. Making videos, 7Z, TAR, GZ and BZ2 archives, and the plugins Media and OCR need Android 8.0. The application is about 3 MB. Four optional plugins add between 1 and 13 MB each; see chapter 14. For a computer, see chapter 15.",
           "FileKit berjalan di Android 5.0 atau lebih baru. Membuat video, arsip 7Z, TAR, GZ, dan BZ2, serta plugin Media dan OCR butuh Android 8.0. Ukuran aplikasinya sekitar 3 MB. Empat plugin opsional menambah masing-masing 1 sampai 13 MB; lihat bab 14. Untuk komputer, lihat bab 15.")),
    mk.H2(t("Installing", "Memasang")),
    *mk.steps([
        t(f"On the phone, open {C('muhammadzaini213.github.io/Portable-FileKit')} and download {C('FileKit.apk')}.", f"Di ponsel, buka {C('muhammadzaini213.github.io/Portable-FileKit')} lalu unduh {C('FileKit.apk')}."),
        t("Open the downloaded file. If Android asks, allow your browser or file manager to install apps from this source.", "Buka file yang sudah diunduh. Kalau Android bertanya, izinkan browser atau pengelola file memasang aplikasi dari sumber ini."),
        t("Confirm the installation and open FileKit.", "Setujui pemasangan, lalu buka FileKit."),
    ]),
    mk.P(t("To update, install the newer file over the old one. Settings, history and trash are kept.", "Untuk memperbarui, pasang file yang lebih baru di atas yang lama. Pengaturan, riwayat, dan sampah tetap ada.")),
    mk.H2F(t("Allowing file access", "Memberi akses file"), fig(t("FileKit asks for file access at the first start.", "FileKit meminta akses file saat pertama dibuka."), "permission", top=800, bottom=1480, width=0.5)),
    *mk.steps([
        t(f"Tap {U('grant_access')}.", f"Ketuk {U('grant_access')}."),
        t("On Android 11 and newer, turn on the switch for FileKit on the system screen that opens, then go back. On older versions, allow access in the question that appears.", "Di Android 11 ke atas, nyalakan sakelar untuk FileKit di layar sistem yang terbuka, lalu kembali. Di versi yang lebih lama, izinkan akses pada pertanyaan yang muncul."),
    ]),
    mk.P(t("Android may also ask to allow notifications. FileKit uses them to show the progress of a job. Jobs also run without them.", "Android mungkin juga meminta izin notifikasi. FileKit memakainya untuk menampilkan kemajuan tugas. Tugas tetap berjalan tanpa izin ini.")),
    mk.H2F(t("The main screens", "Layar utama"), fig(
        t("The Home screen (left) and the Files screen (right).", "Layar Beranda (kiri) dan layar File (kanan)."), "home", "files",
        marks=[(0, 330, 366), (0, 870, 130), (0, 995, 130), (0, 850, 1978), (0, 540, 2190), (1, 890, 357), (1, 1007, 280)],
        legend=[
            t("<b>Tools.</b> One tile per tool. Tapping a tile opens the Files screen and tells you what to select. Below the tools, the latest results are listed; tap one to open it.", "<b>Alat.</b> Satu kotak untuk tiap alat. Mengetuk kotak membuka layar File dan memberi tahu apa yang harus dipilih. Di bawahnya ada hasil terbaru; ketuk untuk membukanya."),
            t(f"{U('history')}. Running and finished jobs; see chapter 4.", f"{U('history')}. Tugas yang berjalan dan yang sudah selesai; lihat bab 4."),
            t(f"{U('settings')}. Language, theme, plugins and privacy.", f"{U('settings')}. Bahasa, tema, plugin, dan privasi."),
            t(f"{U('new_job')}. The same tools as a list.", f"{U('new_job')}. Alat yang sama dalam bentuk daftar."),
            t(f"<b>Screen tabs.</b> Switch between {U('home')} and {U('files')}.", f"<b>Tab layar.</b> Berpindah antara {U('home')} dan {U('files')}."),
            t("<b>Current folder.</b> The folder whose contents are listed.", "<b>Folder saat ini.</b> Folder yang isinya sedang ditampilkan."),
            t(f"{U('trash')}. Deleted files; see section 3.6.", f"{U('trash')}. File yang dihapus; lihat bagian 3.6."),
        ])),
    mk.H2F(t("Language and theme", "Bahasa dan tema"), fig(t("The Settings screen.", "Layar Pengaturan."), "settings")),
    mk.P(t(f"Open {U('settings')} and choose a language and a theme. With {U('follow_system')}, FileKit uses the phone’s language (English unless the phone is set to Indonesian) and switches between light and dark with the phone.",
           f"Buka {U('settings')}, lalu pilih bahasa dan tema. Dengan {U('follow_system')}, FileKit memakai bahasa ponsel (Inggris, kecuali ponsel diatur ke bahasa Indonesia) dan berganti terang atau gelap mengikuti ponsel.")),
]

# ---- 3 ---------------------------------------------------------------------------------
story += mk.chapter("3", t("Managing Files", "Mengelola File"),
                    t("Browse folders, select files, and copy, move, rename, share or delete them.", "Menjelajah folder, memilih file, lalu menyalin, memindahkan, mengganti nama, membagikan, atau menghapusnya."),
                    t("The Files screen", "Layar File"))
story += [
    mk.H2(t("Browsing", "Menjelajah")),
    mk.P(t("Tap a folder to open it, and use the phone’s Back button to go up one level. Tap a file to open it: PDFs open in FileKit’s reader, pictures, audio, video and EPUB books in the Viewer plugin if it is installed, and other files in another application on the phone. The round button at the lower right makes a new folder in the current one.",
           "Ketuk folder untuk membukanya, dan pakai tombol Kembali ponsel untuk naik satu tingkat. Ketuk file untuk membukanya: PDF terbuka di pembaca FileKit, gambar, audio, video, dan buku EPUB di plugin Viewer kalau terpasang, dan file lain di aplikasi lain. Tombol bundar di kanan bawah membuat folder baru di folder saat ini.")),
    mk.H2F(t("Selecting files", "Memilih file"), fig(
        t("Two selected files, and the tools for them.", "Dua file dipilih, dan alat yang tersedia untuknya."), "select", "menu",
        marks=[(0, 103, 1890), (0, 475, 1890), (0, 601, 1890), (0, 726, 1890), (0, 851, 1890), (0, 976, 1890)],
        legend=[
            t(f"{U('close')}. Ends the selection.", f"{U('close')}. Mengakhiri pemilihan."),
            U("copy") + ".", U("move") + ".", U("convert") + t(". See chapter 5.", ". Lihat bab 5."), U("delete") + ".",
            t(f"{U('more')}. The other tools. A tool is listed as soon as one selected file suits it; it tells you how many files it skips.", f"{U('more')}. Alat lainnya. Sebuah alat ditampilkan kalau ada satu saja file terpilih yang cocok; alat itu memberi tahu berapa file yang dilewati."),
        ])),
    *mk.steps([
        t("Hold a file until it is marked.", "Tahan sebuah file sampai tertandai."),
        t(f"Tap other files to add or remove them, or choose {MENU} › {U('select_all')}.", f"Ketuk file lain untuk menambah atau melepasnya, atau pilih {MENU} › {U('select_all')}."),
        t("Choose an action from the yellow bar.", "Pilih tindakan dari bilah kuning."),
    ]),
    mk.H2(t("Copying and moving", "Menyalin dan memindahkan")),
    *mk.steps([
        t(f"Select the files or folders and tap {U('copy')} or {U('move')}.", f"Pilih file atau folder, lalu ketuk {U('copy')} atau {U('move')}."),
        t("Open the destination folder.", "Buka folder tujuan."),
        t(f"Tap {U('paste_here')}.", f"Ketuk {U('paste_here')}."),
    ]),
    mk.P(t(f"If a name is already taken, the new file gets a number: {C('photo (2).jpg')}. FileKit never overwrites a file.", f"Kalau nama sudah dipakai, file baru diberi nomor: {C('photo (2).jpg')}. FileKit tidak pernah menimpa file.")),
    mk.H2F(t("Renaming and sharing", "Mengganti nama dan membagikan"), fig(t("Renaming three photos at once.", "Mengganti nama tiga foto sekaligus."), "rename_many", dialog=True, width=0.4)),
    mk.P(t(f"Both are in the {MENU} menu of a selection. {U('share')} hands the files to another application of your choice. {U('rename')} asks for a new name; with several items selected it opens the dialog in the figure.",
           f"Keduanya ada di menu {MENU} saat ada yang dipilih. {U('share')} menyerahkan file ke aplikasi lain pilihanmu. {U('rename')} meminta nama baru; kalau beberapa item dipilih, yang terbuka dialog pada gambar.")),
    mk.table([[t("Option", "Pilihan"), t("Meaning", "Arti")],
              [U("rename_name"), t("One name for all, told apart by a number. Leave it empty to keep the old names.", "Satu nama untuk semua, dibedakan dengan nomor. Kosongkan untuk mempertahankan nama lama.")],
              [U("rename_before") + ", " + U("rename_after"), t("Text in front of or behind each name.", "Teks di depan atau di belakang tiap nama.")],
              [U("rename_find") + ", " + U("rename_replace"), t("Changes a part of each name.", "Mengganti sebagian dari tiap nama.")],
              [U("rename_number"), t("Counts by name, date or size, from the number and with the digits you set.", "Memberi nomor menurut nama, tanggal, atau ukuran, dengan angka awal dan jumlah digit yang kamu atur.")]], [38, 62]),
    mk.P(t(f"{U('rename_preview')} shows the new names before anything happens. Extensions stay, and no file is overwritten. {B('undo')} in the message at the end brings all old names back.",
           f"{U('rename_preview')} menampilkan nama baru sebelum ada yang diubah. Ekstensi tetap, dan tidak ada file yang tertimpa. {B('undo')} pada pesan di akhir mengembalikan semua nama lama.")),
    mk.H2F(t("Tools for whole folders", "Alat untuk seluruh folder"), fig(t("The tools for a folder.", "Alat untuk sebuah folder."), "folders", dialog=True, width=0.4)),
    mk.P(t(f"Select one or more folders and choose {MENU} › {U('tool_folders')}. FileKit counts the files, with those in subfolders if {U('folders_sub')} is on, and offers the tools for each kind. Every result is saved next to its original.",
           f"Pilih satu folder atau lebih, lalu pilih {MENU} › {U('tool_folders')}. FileKit menghitung filenya, termasuk yang di subfolder kalau {U('folders_sub')} aktif, dan menawarkan alat untuk tiap jenis. Setiap hasil disimpan di samping file aslinya.")),
    mk.H2F(t("Deleting and restoring", "Menghapus dan memulihkan"), fig(t("The trash, with one deleted video.", "Sampah, dengan satu video yang dihapus."), "trash", bottom=760, width=0.5,
        marks=[(0, 1004, 130), (0, 840, 595), (0, 963, 595)],
        legend=[
            t(f"{U('empty_trash')}. Deletes everything in the trash for good.", f"{U('empty_trash')}. Menghapus permanen semua isi sampah."),
            t(f"{U('restore')}. Puts the item back where it was.", f"{U('restore')}. Mengembalikan item ke tempat semula."),
            t(f"{U('delete_forever')}. Deletes this item only.", f"{U('delete_forever')}. Menghapus item ini saja."),
        ])),
    mk.P(t("Deleted items go to FileKit’s own trash and still take up space there. They are removed for good after 30 days.", "Item yang dihapus masuk ke sampah milik FileKit dan masih memakan ruang. Setelah 30 hari, item dihapus permanen.")),
    mk.note("caution", t(f"The trash is a hidden folder, {C('.FileKit')}, in the phone’s storage. If you delete that folder with another file manager, its contents cannot be restored.",
                         f"Sampah adalah folder tersembunyi, {C('.FileKit')}, di penyimpanan ponsel. Kalau folder itu dihapus lewat pengelola file lain, isinya tidak bisa dipulihkan.")),
    mk.H2F(t("Looking and listening", "Melihat dan mendengarkan"), fig(t("A picture (left) and a recording (right) in the viewer.", "Gambar (kiri) dan rekaman (kanan) di penampil."), "viewer_picture", "viewer_audio", width=0.6, bottom=2340)),
    mk.P(t("With the Viewer plugin (chapter 14), tap a picture, a song or a film to open it. Swipe a picture sideways for the next one in the folder, spread two fingers to enlarge it, and use the button to turn it; the file does not change. Audio and video have a position bar, steps of 10 seconds and a speed from 0.5 to 2. Songs of a folder play one after another.",
           "Dengan plugin Viewer (bab 14), ketuk gambar, lagu, atau film untuk membukanya. Geser gambar ke samping untuk melihat gambar berikutnya di folder, renggangkan dua jari untuk memperbesar, dan pakai tombolnya untuk memutar; filenya tidak berubah. Audio dan video punya bilah posisi, lompatan 10 detik, dan kecepatan 0,5 sampai 2. Lagu di satu folder diputar bergantian.")),
    mk.P(t(f"What plays depends on the phone. If a file does not open, choose {MENU} › {U('open_with')} to use another application.", f"Yang bisa diputar bergantung pada ponsel. Kalau sebuah file tidak terbuka, pilih {MENU} › {U('open_with')} untuk memakai aplikasi lain.")),
    mk.P(t("Other applications can show their files in FileKit too: when Android asks which application to use for a picture, a recording, a film, a PDF or an EPUB, choose FileKit, once or always.",
           "Aplikasi lain juga bisa menampilkan filenya di FileKit: saat Android bertanya aplikasi mana yang dipakai untuk gambar, rekaman, film, PDF, atau EPUB, pilih FileKit, sekali saja atau selalu.")),
    mk.H2F(t("Reading a PDF book", "Membaca buku PDF"), fig(t("A page with the bars shown (left), and the list of books (right).", "Satu halaman dengan bilahnya (kiri), dan daftar buku (kanan)."), "reader_bars", "books", width=0.6, bottom=2340)),
    mk.P(t("Tap a PDF to read it. Swipe sideways or tap the left or right edge to turn the page, and spread two fingers or tap twice to enlarge it. Tap the middle to show the bars: drag the slider, or tap the page number to type one.",
           "Ketuk PDF untuk membacanya. Geser ke samping atau ketuk tepi kiri atau kanan untuk pindah halaman, dan renggangkan dua jari atau ketuk dua kali untuk memperbesar. Ketuk bagian tengah untuk menampilkan bilah: geser penggesernya, atau ketuk nomor halaman untuk mengetikkannya.")),
    mk.P(t(f"FileKit saves the page at every turn. Next time the book opens there, even if you moved or renamed the file. The last book is at the top of the Home screen; all of them are under {U('tool_books')}.",
           f"FileKit menyimpan halaman setiap kali kamu pindah halaman. Lain kali buku terbuka di sana, walaupun filenya sudah dipindah atau diganti nama. Buku terakhir ada di bagian atas layar Beranda; semuanya ada di {U('tool_books')}.")),
    mk.H2F(t("Contents and bookmarks", "Daftar isi dan penanda"), fig(t("The contents of a PDF (left), and its bookmarks (right).", "Daftar isi sebuah PDF (kiri), dan penandanya (kanan)."), "reader_contents", "reader_marks", width=0.6, bottom=2340)),
    mk.P(t(f"Many books have a page of contents whose lines can be tapped: a tap takes you to that page. The first button at the bottom, {U('book_lists')}, lists the chapters if the PDF has such a list. After a jump, the yellow button or the phone’s Back button returns to the page you came from.",
           f"Banyak buku punya halaman daftar isi yang barisnya bisa diketuk: ketuk untuk pergi ke halaman itu. Tombol pertama di bawah, {U('book_lists')}, menampilkan bab-babnya kalau PDF itu punya daftarnya. Setelah berpindah, tombol kuning atau tombol Kembali ponsel membawamu ke halaman sebelumnya.")),
    mk.P(t(f"To mark a page, tap the middle and then the ribbon at the top; tap it again to remove the mark. All marks of the book are under {U('book_lists')} › {U('book_marks')}: tap one to go there, or the cross beside it to remove it. This works in EPUB books too, with version 1.4 of the Viewer plugin.",
           f"Untuk menandai halaman, ketuk bagian tengah lalu pita di atas; ketuk sekali lagi untuk menghapus tandanya. Semua tanda di buku itu ada di {U('book_lists')} › {U('book_marks')}: ketuk salah satu untuk ke sana, atau tanda silang di sampingnya untuk menghapusnya. Ini juga berlaku di buku EPUB, dengan plugin Viewer versi 1.4.")),
    mk.H2F(t("Reading an EPUB book", "Membaca buku EPUB"), fig(t("The contents of a book (left), and the word “lamp” found in it (right).", "Daftar isi sebuah buku (kiri), dan kata “lamp” yang ditemukan di dalamnya (kanan)."), "epub_contents", "epub_search", width=0.6, bottom=2340)),
    mk.P(t(f"EPUB books open in the Viewer plugin (chapter 14), version 1.3 or newer. Turn the pages as in a PDF. The text is set for your screen: tap the middle of the page, then {mk.ui('A−')} or {mk.ui('A+')}, to choose one of five sizes. The number of pages changes with it, but you stay at the same place, also when you turn the phone.",
           f"Buku EPUB terbuka di plugin Viewer (bab 14), versi 1.3 atau lebih baru. Halamannya dibalik seperti di PDF. Teksnya disusun untuk layarmu: ketuk bagian tengah halaman, lalu {mk.ui('A−')} atau {mk.ui('A+')}, untuk memilih satu dari lima ukuran. Jumlah halamannya ikut berubah, tetapi kamu tetap di tempat yang sama, juga saat ponsel diputar.")),
    mk.P(t(f"The bar at the bottom has two buttons. {U('viewer_book_lists')} lists the chapters and your marks. {U('viewer_book_search')} finds words in the whole book and marks the one you pick. A tap on the number of a footnote, or on another link inside the book, goes there. The yellow button, or the phone’s Back button, returns to the page you came from.",
           f"Bilah di bawah punya dua tombol. {U('viewer_book_lists')} menampilkan bab-babnya dan penandamu. {U('viewer_book_search')} mencari kata di seluruh buku dan menandai hasil yang kamu pilih. Ketuk nomor catatan kaki, atau tautan lain di dalam buku, untuk membukanya. Tombol kuning, atau tombol Kembali ponsel, membawamu ke halaman sebelumnya.")),
    mk.P(t(f"EPUBs are listed under {U('tool_books')} beside your PDFs. A book with copy protection opens only in the application of the shop it comes from. Links to websites do nothing, because the plugin has no internet.",
           f"Buku EPUB ada di {U('tool_books')} bersama PDF-mu. Buku yang dilindungi dari penyalinan hanya bisa dibuka di aplikasi toko asalnya. Tautan ke situs web tidak berfungsi, karena plugin ini tidak punya internet.")),
]

# ---- 4 ---------------------------------------------------------------------------------
story += mk.chapter("4", t("Jobs and History", "Tugas dan Riwayat"),
                    t("Follow the work in progress, cancel it, and find the results later.", "Memantau pekerjaan, membatalkannya, dan menemukan hasilnya nanti."),
                    t("All tools", "Semua alat"))
story += [
    mk.H2(t("While a job runs", "Saat tugas berjalan")),
    mk.P(t(f"You can keep using FileKit or switch to another application. The progress is shown in a notification, on the Home screen and under {U('history')}. Jobs run one after another; a new one waits as {U('state_queued')}.",
           f"Kamu bisa terus memakai FileKit atau pindah ke aplikasi lain. Kemajuannya tampil di notifikasi, di layar Beranda, dan di {U('history')}. Tugas berjalan bergantian; tugas baru menunggu dengan status {U('state_queued')}.")),
    mk.P(t(f"{U('cancel_job')} stops a job and removes its unfinished file. Your original files are not touched.", f"{U('cancel_job')} menghentikan tugas dan menghapus file yang belum jadi. File aslimu tidak tersentuh.")),
    mk.H2F(t("Looking up a result", "Melihat hasil"), fig(t("The history, and the details of one job.", "Riwayat, dan rincian satu tugas."), "history", "job", bottom=1580)),
    mk.P(t(f"Tap a job to see how many files succeeded, how much space was saved, and the names of the results. {B('show_in_files')} opens their folder. If some files had a problem, they are listed first, each with its reason; chapter 16 explains the messages.",
           f"Ketuk sebuah tugas untuk melihat berapa file yang berhasil, berapa ruang yang dihemat, dan nama hasilnya. {B('show_in_files')} membuka foldernya. File yang bermasalah ditampilkan paling atas beserta alasannya; bab 16 menjelaskan pesan-pesannya.")),
    mk.P(t(f"The bin at the top right is {U('clear_history')}. It clears the list, not the files.", f"Ikon tempat sampah di kanan atas adalah {U('clear_history')}. Yang dihapus hanya daftarnya, bukan filenya.")),
    mk.H2(t("Names of the results", "Nama hasil")),
    mk.P(t("Results are saved in the folder of the original, with a word that tells what was done. If the name is taken, a number is added.", "Hasil disimpan di folder file asli, dengan tambahan kata yang menunjukkan apa yang dilakukan. Kalau nama sudah dipakai, ditambahkan nomor.")),
    mk.table([[t("Tool", "Alat"), t("Result for photo.jpg or report.pdf", "Hasil untuk photo.jpg atau report.pdf")],
              [U("tool_convert"), C("photo (converted).png")],
              [U("tool_compress"), C("photo (compressed).jpg")],
              [U("tool_images"), C("photo (edited).jpg")],
              [U("tool_images_to_pdf"), C("photo.pdf") + ", " + C("photo (images).pdf")],
              [U("tool_merge_pdf"), C("report (merged).pdf")],
              [U("tool_split_pdf"), C("report-part-1.pdf") + ", " + C("report (extracted).pdf")],
              [U("tool_pdf_pages"), C("report (edited).pdf")],
              [U("tool_pdf_to_images"), C("report-page-1.png")],
              [U("tool_protect_pdf"), C("report (protected).pdf")],
              [U("tool_unlock_pdf"), C("report (unlocked).pdf")],
              [U("tool_number_pdf") + ", " + U("tool_watermark_pdf"), C("report (numbered).pdf") + ", " + C("report (watermarked).pdf")],
              [U("tool_redact_pdf") + ", " + U("tool_sign_pdf"), C("report (redacted).pdf") + ", " + C("report (signed).pdf")],
              [U("tool_ocr"), C("report (OCR).pdf")],
              [U("tool_scan"), C("photo (scan).pdf")],
              [U("tool_frames") + ", " + U("tool_slideshow"), t("the folder ", "folder ") + C("video (frames)") + ", " + C("photo (slideshow).mp4")],
              [U("tool_metadata"), C("photo (clean).jpg")]], [36, 60]),
]

# ---- 5 ---------------------------------------------------------------------------------
story += mk.chapter("5", t("Converting Files", "Mengonversi File"),
                    t("Turn a file into another format, or many files at once.", "Mengubah file ke format lain, satu atau banyak sekaligus."), t("Tool · Convert", "Alat · Konversi"))
story += [
    mk.H2F(t("Converting", "Melakukan konversi"), fig(t("The formats offered for two JPG photos, and a warning before converting to PNG.", "Format yang tersedia untuk dua foto JPG, dan peringatan sebelum mengonversi ke PNG."), "convert", "convert_warn", dialog=True, width=0.62)),
    *mk.steps([
        t(f"Select one or more files and tap {U('convert')} in the yellow bar.", f"Pilih satu file atau lebih, lalu ketuk {U('convert')} di bilah kuning."),
        t(f"Choose a format under {U('convert_to')} Only formats that every selected file can be turned into are listed.", f"Pilih format di {U('convert_to')} Hanya format yang bisa dicapai semua file terpilih yang ditampilkan."),
        t(f"If {U('warn_title')} appears, read it and tap {B('convert')}, or {CANCEL} to choose another format.", f"Kalau {U('warn_title')} muncul, baca isinya lalu ketuk {B('convert')}, atau {CANCEL} untuk memilih format lain."),
    ]),
    mk.P(t("Files already in the chosen format are skipped. When several images are converted to PDF, each becomes a PDF of its own; to put them into one PDF, see section 8.1.", "File yang sudah berformat itu dilewati. Kalau beberapa gambar dikonversi ke PDF, masing-masing menjadi PDF sendiri; untuk menyatukannya, lihat bagian 8.1.")),
    mk.H2(t("What the marks mean", "Arti tandanya")),
    mk.table([[t("On the screen", "Di layar"), t("Meaning", "Arti")],
              [U("convert_lossy_tag"), t("The format saves space by leaving out detail. The loss is usually hard to see or hear.", "Format ini menghemat ruang dengan membuang sebagian detail. Penurunannya biasanya sulit dilihat atau didengar.")],
              [U("convert_locked", "Media"), t("The format becomes available once the plugin is installed; see chapter 14.", "Format ini tersedia setelah plugin dipasang; lihat bab 14.")],
              [Q("warn_no_gain"), t("Detail that is already lost, as in a JPG, does not come back in a PNG.", "Detail yang sudah hilang, misalnya di JPG, tidak kembali di PNG.")],
              [Q("warn_transparency"), t("The new format has no transparency.", "Format tujuan tidak mengenal transparansi.")],
              [Q("warn_animation"), t("An animated GIF becomes a still picture.", "GIF animasi menjadi gambar diam.")],
              [Q("warn_many"), t("A PDF with ten pages becomes ten images.", "PDF sepuluh halaman menjadi sepuluh gambar.")]], [40, 60]),
    mk.P(t("Appendix A lists every format that FileKit reads and writes.", "Lampiran A memuat semua format yang bisa dibaca dan ditulis FileKit.")),
]

# ---- 6 ---------------------------------------------------------------------------------
story += mk.chapter("6", t("Compressing Files", "Mengompres File"),
                    t("Make photos, PDFs, audio and video smaller for sending or storing.", "Memperkecil foto, PDF, audio, dan video untuk dikirim atau disimpan."), t("Tool · Compress", "Alat · Kompres"))
story += [
    mk.H2F(t("Compressing images", "Mengompres gambar"), fig(t("Compressing two photos by level (left) or to a target size (right).", "Mengompres dua foto menurut tingkat (kiri) atau ke ukuran tertentu (kanan)."), "compress", "compress_target", dialog=True, width=0.7)),
    *mk.steps([
        t(f"Select JPG, PNG or WebP images and choose {MENU} › {U('tool_compress')}.", f"Pilih gambar JPG, PNG, atau WebP, lalu pilih {MENU} › {U('tool_compress')}."),
        t("Choose a quality. The size at the right is an estimate for all selected files together.", "Pilih kualitas. Ukuran di sebelah kanan adalah perkiraan untuk semua file terpilih."),
        t(f"Tap {B('compress')}.", f"Ketuk {B('compress')}."),
    ]),
    mk.table([[t("Option", "Pilihan"), t("Meaning", "Arti")],
              [", ".join(U(k) for k in ("compress_high", "compress_medium", "compress_low")), t("Ready-made levels. Medium is the default and suits most uses.", "Tingkat siap pakai. Sedang adalah bawaan dan cocok untuk kebanyakan keperluan.")],
              [U("compress_target"), t("The largest size each file may have, in MB or KB. Useful for forms with an upload limit.", "Ukuran terbesar untuk tiap file, dalam MB atau KB. Berguna untuk formulir dengan batas unggahan.")],
              [U("compress_custom"), t("Your own quality, longest side in pixels, and number of colours for PNG.", "Kualitas, sisi terpanjang dalam piksel, dan jumlah warna PNG sesuai keinginanmu.")],
              [U("image_strip"), t("Also removes location, camera and other hidden details. On by default.", "Sekaligus menghapus lokasi, kamera, dan data tersembunyi lain. Bawaannya aktif.")],
              [U("compress_keep"), t("On: the result is a new file. Off: the result takes the name of the original, and the original goes to the trash.", "Aktif: hasilnya file baru. Mati: hasil memakai nama file asli, dan file asli masuk ke sampah.")]], [34, 66]),
    mk.P(t("If the result would not be smaller, FileKit leaves the file as it is and says so.", "Kalau hasilnya tidak lebih kecil, FileKit membiarkan file itu dan memberi tahu.")),
    mk.H2F(t("Compressing PDFs", "Mengompres PDF"), fig(t("Compressing a PDF.", "Mengompres PDF."), "compress_pdf", dialog=True)),
    mk.P(t(f"Select PDFs and choose {MENU} › {U('tool_compress')}. Only the images inside are made smaller; text stays sharp and searchable. A PDF with little more than text hardly shrinks. With {U('compress_low')}, the switch {U('pdf_greyscale')} appears; it saves more when colour is not needed.",
           f"Pilih PDF, lalu pilih {MENU} › {U('tool_compress')}. Hanya gambar di dalamnya yang diperkecil; teks tetap tajam dan bisa dicari. PDF yang isinya hampir hanya teks sulit mengecil. Dengan {U('compress_low')}, muncul sakelar {U('pdf_greyscale')}; ini lebih menghemat kalau warna tidak dibutuhkan.")),
    mk.H2(t("Audio, video and mixed selections", "Audio, video, dan pilihan campuran")),
    mk.P(t(f"Images, PDFs, audio and video can be selected together. {U('tool_compress')} then offers one level, {U('compress_high')}, {U('compress_medium')} or {U('compress_low')}, for all of them. Audio becomes M4A and video becomes MP4, both without their metadata. For more control over a recording or a clip, use the tools in chapter 10.",
           f"Gambar, PDF, audio, dan video bisa dipilih bersamaan. {U('tool_compress')} lalu menawarkan satu tingkat, {U('compress_high')}, {U('compress_medium')}, atau {U('compress_low')}, untuk semuanya. Audio menjadi M4A dan video menjadi MP4, keduanya tanpa metadata. Untuk pengaturan lebih rinci, pakai alat di bab 10.")),
    mk.note("tip", t("For a photo to send by chat or e-mail, Medium is a good start. Use Target size only when a form gives a limit.", "Untuk foto yang dikirim lewat chat atau email, mulai dari Sedang. Pakai Target ukuran hanya kalau ada batas ukuran.")),
]

# ---- 7 ---------------------------------------------------------------------------------
story += mk.chapter("7", t("Editing Images", "Mengedit Gambar"),
                    t("Resize, crop, rotate and flip one image or a whole batch in the same way.", "Mengubah ukuran, memotong, memutar, dan membalik satu gambar atau banyak sekaligus."), t("Tool · Edit images", "Alat · Edit gambar"))
story += [
    mk.H2F(t("Editing", "Mengedit"), fig(t("The Edit images dialog. Swipe a row sideways to see more choices.", "Dialog Edit gambar. Geser barisnya ke samping untuk melihat pilihan lain."), "images", dialog=True)),
    *mk.steps([
        t(f"Select the images and choose {MENU} › {U('tool_images')}.", f"Pilih gambar, lalu pilih {MENU} › {U('tool_images')}."),
        t("Set one or more changes. They apply to every selected image.", "Atur satu perubahan atau lebih. Perubahan berlaku untuk semua gambar terpilih."),
        t(f"Tap {B('apply')}.", f"Ketuk {B('apply')}."),
    ]),
    mk.table([[t("Option", "Pilihan"), t("Meaning", "Arti")],
              [U("image_resize"), t(f"{U('image_resize_side')} sets the longer edge in pixels; {U('image_resize_percent')} scales by a percentage. The proportions stay the same.", f"{U('image_resize_side')} mengatur sisi yang lebih panjang dalam piksel; {U('image_resize_percent')} memakai persentase. Perbandingan sisinya tetap.")],
              [U("image_crop"), t("Cuts to a fixed ratio around the middle of the picture, for example 1:1 for a square.", "Memotong ke perbandingan tertentu dari tengah gambar, misalnya 1:1 untuk persegi.")],
              [U("image_rotate"), t("Turns the picture in steps of 90°, or mirrors it.", "Memutar gambar per 90°, atau mencerminkannya.")],
              [U("image_strip"), t("Removes location, camera details and comments.", "Menghapus lokasi, detail kamera, dan komentar.")]], [34, 66]),
    mk.P(t("The result keeps the format of the original. Pictures in a format FileKit only reads are saved as JPG.", "Hasilnya tetap berformat sama dengan aslinya. Gambar dengan format yang hanya bisa dibaca FileKit disimpan sebagai JPG.")),
]

# ---- 8 ---------------------------------------------------------------------------------
story += mk.chapter("8", t("Working with PDFs", "Mengolah PDF"),
                    t("Make PDFs from pictures, rearrange their pages, and lock them with a password.", "Membuat PDF dari gambar, menata halamannya, dan menguncinya dengan kata sandi."), t("PDF tools", "Alat PDF"))
story += [
    mk.H2F(t("Images to PDF, and PDF to images", "Gambar ke PDF, dan PDF ke gambar"), fig(t("Placing photos on a sheet (left) and images from a PDF (right).", "Menata foto di satu lembar (kiri) dan gambar dari PDF (kanan)."), "sheets", "pdf_to_images", dialog=True)),
    mk.P(t(f"To put pictures into one PDF, select them and choose {MENU} › {U('tool_images_to_pdf')}. Choose the paper and tap {B('pdf_create')}. {U('pdf_size_fit')} makes each page as large as its picture, without margins.",
           f"Untuk menyatukan gambar dalam satu PDF, pilih gambarnya lalu pilih {MENU} › {U('tool_images_to_pdf')}. Pilih kertasnya, lalu ketuk {B('pdf_create')}. {U('pdf_size_fit')} membuat tiap halaman seukuran gambarnya, tanpa tepi.")),
    mk.P(t(f"{U('sheet_per_sheet')} places up to 30 pictures on a page, for example four photos on a sheet of A4. The preview shows the result as you change it. {U('sheet_more')} holds the layout, the margins, the gap between pictures, the quality and the file name, and {U('sheet_arrange')} changes their order.",
           f"{U('sheet_per_sheet')} menaruh sampai 30 gambar di satu halaman, misalnya empat foto di selembar A4. Pratinjau menampilkan hasilnya saat kamu mengubah pilihan. {U('sheet_more')} berisi tata letak, tepi, jarak antargambar, kualitas, dan nama file, dan {U('sheet_arrange')} mengubah urutannya.")),
    mk.P(t(f"To turn pages into pictures, select one PDF and choose {MENU} › {U('tool_pdf_to_images')}. {U('pdf_dpi')} 150 is enough for the screen; choose 300 for printing. Each page becomes a PNG file.",
           f"Untuk mengubah halaman menjadi gambar, pilih satu PDF lalu pilih {MENU} › {U('tool_pdf_to_images')}. {U('pdf_dpi')} 150 cukup untuk layar; pilih 300 untuk dicetak. Tiap halaman menjadi satu file PNG.")),
    mk.H2F(t("Merging and splitting", "Menggabung dan memisah"), fig(t("Merging two PDFs (left) and splitting one (right).", "Menggabung dua PDF (kiri) dan memisah satu PDF (kanan)."), "merge", "split", dialog=True)),
    mk.P(t(f"Select two or more PDFs and choose {MENU} › {U('tool_merge_pdf')}. They are joined in the order shown, which is the order in the folder. To change it, rename the files first, for example with {C('1')}, {C('2')} and {C('3')} at the front.",
           f"Pilih dua PDF atau lebih, lalu pilih {MENU} › {U('tool_merge_pdf')}. PDF digabung sesuai urutan yang tampil, yaitu urutan di folder. Untuk mengubahnya, ganti dulu nama filenya, misalnya dengan {C('1')}, {C('2')}, dan {C('3')} di depan.")),
    mk.P(t(f"To split, select one PDF, choose {MENU} › {U('tool_split_pdf')}, and pick a style:", f"Untuk memisah, pilih satu PDF, pilih {MENU} › {U('tool_split_pdf')}, lalu tentukan caranya:")),
    mk.table([[U("pdf_split_mode"), t("Result", "Hasil")],
              [U("pdf_split_each"), t("One PDF for each page.", "Satu PDF untuk tiap halaman.")],
              [U("pdf_split_every"), t("PDFs of the same number of pages; the last one may be shorter.", "Beberapa PDF dengan jumlah halaman sama; yang terakhir bisa lebih pendek.")],
              [U("pdf_split_extract"), t(f"One PDF with only the pages you type, for example {C('1-3,5')}.", f"Satu PDF berisi halaman yang kamu ketik saja, misalnya {C('1-3,5')}.")]], [34, 66]),
    mk.H2F(t("Editing pages", "Mengedit halaman"), fig(t("The pages of a PDF, ready to be rearranged.", "Halaman PDF, siap ditata ulang."), "pages", dialog=True,
        marks=[(0, 555, 627), (0, 669, 627), (0, 783, 627), (0, 900, 627)],
        legend=[U("pdf_rotate") + ".", U("pdf_move_up") + ".", U("pdf_move_down") + ".", U("pdf_delete_page") + "."], width=0.46)),
    mk.P(t(f"Select one PDF and choose {MENU} › {U('tool_pdf_pages')}. Make the changes and tap {B('pdf_apply')}. The original stays as it was, so a page deleted by mistake is not lost.",
           f"Pilih satu PDF lalu pilih {MENU} › {U('tool_pdf_pages')}. Lakukan perubahan, lalu ketuk {B('pdf_apply')}. File asli tidak berubah, jadi halaman yang terhapus tanpa sengaja tidak hilang.")),
    mk.H2F(t("Page numbers and watermarks", "Nomor halaman dan watermark"), fig(t("Numbering pages (left) and adding a watermark (right).", "Memberi nomor halaman (kiri) dan watermark (kanan)."), "number_pdf", "watermark", dialog=True, width=0.72)),
    mk.P(t(f"Select one or more PDFs. {MENU} › {U('tool_number_pdf')} prints a number at one of six positions, as {C('1')}, {C('1 / 12')} or a full phrase. {U('stamp_skip_first')} leaves a cover without a number. The links and bookmarks of the PDF stay.",
           f"Pilih satu PDF atau lebih. {MENU} › {U('tool_number_pdf')} mencetak nomor di salah satu dari enam posisi, sebagai {C('1')}, {C('1 / 12')}, atau kalimat lengkap. {U('stamp_skip_first')} membiarkan sampul tanpa nomor. Tautan dan penanda di PDF tetap ada.")),
    mk.P(t(f"{MENU} › {U('tool_watermark_pdf')} prints a word such as DRAFT across the pages. Set its size, opacity, angle and colour, and the pages if not all of them should have it. To use a logo, select a picture together with the PDFs.",
           f"{MENU} › {U('tool_watermark_pdf')} mencetak kata seperti DRAF melintang di halaman. Atur ukuran, kepekatan, sudut, dan warnanya, serta halamannya kalau tidak semua perlu diberi. Untuk memakai logo, pilih sebuah gambar bersama PDF-nya.")),
    mk.H2F(t("Redacting", "Menyensor"), fig(t("Redacting a name in a letter (left), and the signature dialog (right).", "Menyensor nama di sebuah surat (kiri), dan dialog tanda tangan (kanan)."), "redact", "sign", dialog=True, width=0.72)),
    mk.P(t("<i>Redacting</i> removes what others should not read: the text, the pictures and the lines are taken out of the file, not only covered.", "<i>Menyensor</i> membuang hal yang tidak boleh dibaca orang lain: teks, gambar, dan garisnya dikeluarkan dari file, bukan hanya ditutupi.")),
    *mk.steps([
        t(f"Select the PDF and choose {MENU} › {U('tool_redact_pdf')}.", f"Pilih PDF, lalu pilih {MENU} › {U('tool_redact_pdf')}."),
        t("Type the words to remove, one per line. Every place where they occur is redacted.", "Ketik kata yang harus dibuang, satu per baris. Semua tempat yang memuatnya disensor."),
        t(f"Drag over the page to draw boxes over anything else. {U('redact_every_page')} repeats them, for example for a letterhead.", f"Seret di halaman untuk menggambar kotak di atas hal lain. {U('redact_every_page')} mengulanginya, misalnya untuk kop surat."),
        t(f"Tap {B('redact_go')} and check the copy before you pass it on.", f"Ketuk {B('redact_go')}, lalu periksa salinannya sebelum diberikan ke orang lain."),
    ]),
    mk.note("warn", t("Words are found only in real text. In a scanned page the words are part of a picture; draw boxes over them. The original PDF still holds everything, so pass on the copy.", "Kata hanya ditemukan di teks sungguhan. Di halaman hasil pindai, kata adalah bagian dari gambar; gambar kotak di atasnya. PDF asli masih memuat semuanya, jadi berikan salinannya.")),
    mk.H2(t("Signing", "Menandatangani")),
    mk.P(t(f"{MENU} › {U('tool_sign_pdf')} places a drawn signature on a PDF; Figure 8.5 shows the dialog. Draw it with a finger, choose the position and the width, and tap {B('sign_go')}. Without a page number it goes on the last page. {U('sign_remember')} keeps it on this phone for the next time. It is a picture of your signature, not a digital signature with a certificate.",
           f"{MENU} › {U('tool_sign_pdf')} menaruh tanda tangan yang digambar di PDF; dialognya ada di Gambar 8.5. Gambar dengan jari, pilih posisi dan lebarnya, lalu ketuk {B('sign_go')}. Tanpa nomor halaman, tanda tangan ditaruh di halaman terakhir. {U('sign_remember')} menyimpannya di ponsel ini untuk lain kali. Ini gambar tanda tanganmu, bukan tanda tangan digital dengan sertifikat.")),
    mk.H2F(t("Protecting and unlocking", "Mengunci dan membuka kunci"), fig(t("Locking a PDF (left) and removing a known password (right).", "Mengunci PDF (kiri) dan menghapus kata sandi yang diketahui (kanan)."), "protect", "unlock", dialog=True)),
    *mk.steps([
        t(f"Select the PDFs and choose {MENU} › {U('tool_protect_pdf')}.", f"Pilih PDF, lalu pilih {MENU} › {U('tool_protect_pdf')}."),
        t(f"Type a password in {U('pdf_password_open')}. Turn on {U('pdf_password_show')} to check it.", f"Ketik kata sandi di {U('pdf_password_open')}. Nyalakan {U('pdf_password_show')} untuk memeriksanya."),
        t(f"Under {U('pdf_password_allow')}, clear what readers should not do. A field for an owner password then appears; that password opens the PDF without the limits.", f"Di {U('pdf_password_allow')}, hilangkan centang pada hal yang tidak boleh dilakukan pembaca. Kolom kata sandi pemilik lalu muncul; kata sandi itu membuka PDF tanpa batasan."),
        t(f"Tap {B('pdf_protect')}.", f"Ketuk {B('pdf_protect')}."),
    ]),
    mk.note("caution", t("FileKit does not store passwords and cannot recover them. The original without a password also stays in the folder; delete it yourself if nobody should read it.", "FileKit tidak menyimpan kata sandi dan tidak bisa memulihkannya. File asli tanpa kata sandi juga tetap ada di folder; hapus sendiri kalau tidak boleh dibaca orang lain.")),
    mk.P(t(f"To remove a password, choose {MENU} › {U('tool_unlock_pdf')} and type it. FileKit cannot open a PDF whose password you do not know. The limits on printing, copying and editing are a request to the reading application, and some applications ignore them.",
           f"Untuk menghapus kata sandi, pilih {MENU} › {U('tool_unlock_pdf')} lalu ketik kata sandinya. FileKit tidak bisa membuka PDF yang kata sandinya tidak kamu ketahui. Batasan mencetak, menyalin, dan mengedit hanya berupa permintaan ke aplikasi pembaca, dan sebagian aplikasi mengabaikannya.")),
]

# ---- 9 ---------------------------------------------------------------------------------
story += mk.chapter("9", t("Archives", "Arsip"),
                    t("Pack files and folders into one file, and unpack archives you receive.", "Mengemas file dan folder menjadi satu file, dan membuka arsip yang kamu terima."), t("Tools · Archive and Extract", "Alat · Arsip dan Ekstrak"))
story += [
    mk.H2F(t("Creating an archive", "Membuat arsip"), fig(t("Creating an archive (left) and extracting one (right).", "Membuat arsip (kiri) dan mengekstrak arsip (kanan)."), "archive", "extract", dialog=True)),
    *mk.steps([
        t(f"Select files or folders and choose {MENU} › {U('archive_menu')}", f"Pilih file atau folder, lalu pilih {MENU} › {U('archive_menu')}"),
        t("Choose a format and how strongly to compress.", "Pilih format dan kekuatan kompresinya."),
        t(f"Type a password if the archive should be locked, then tap {B('archive_create')}.", f"Ketik kata sandi kalau arsip perlu dikunci, lalu ketuk {B('archive_create')}."),
    ]),
    mk.table([[U("archive_format"), t("Use it for", "Dipakai untuk")],
              [mk.ui("ZIP"), t("Sending to anyone; every computer opens it. Password possible, but Windows Explorer cannot open a locked one; use 7-Zip there.", "Dikirim ke siapa saja; semua komputer bisa membukanya. Bisa diberi kata sandi, tetapi Windows Explorer tidak bisa membuka yang terkunci; pakai 7-Zip di sana.")],
              [mk.ui("7Z"), t("The smallest file, but slow to make. Password possible. The other side needs a program such as 7-Zip.", "File paling kecil, tetapi lama dibuat. Bisa diberi kata sandi. Penerima butuh program seperti 7-Zip.")],
              [mk.ui("TAR.GZ") + ", " + mk.ui("TAR.XZ"), t("Linux and servers. No password.", "Linux dan server. Tanpa kata sandi.")]], [26, 74]),
    mk.H2(t("Extracting", "Mengekstrak")),
    mk.P(t(f"Select one or more archives and choose {MENU} › {U('tool_extract')}. Leave the password empty if there is none. Each archive is unpacked into a new folder of the same name. FileKit extracts ZIP, 7Z, TAR, TAR.GZ, TAR.XZ, GZ and BZ2. RAR is not supported.",
           f"Pilih satu arsip atau lebih, lalu pilih {MENU} › {U('tool_extract')}. Kosongkan kata sandi kalau tidak ada. Tiap arsip dibuka ke folder baru dengan nama yang sama. FileKit bisa mengekstrak ZIP, 7Z, TAR, TAR.GZ, TAR.XZ, GZ, dan BZ2. RAR tidak didukung.")),
    mk.P(t("FileKit refuses archives that try to write outside their folder, and stops when a small archive grows into an unreasonable amount of data.", "FileKit menolak arsip yang mencoba menulis di luar foldernya, dan berhenti kalau arsip kecil mengembang menjadi data yang tidak wajar besarnya.")),
]

# ---- 10 --------------------------------------------------------------------------------
story += mk.chapter("10", t("Audio and Video", "Audio dan Video"),
                    t("Convert and compress recordings, trim a clip, or take the sound out of a video.", "Mengonversi dan mengompres rekaman, memotong klip, atau mengambil suara dari video."), t("Tools · Audio and Video", "Alat · Audio dan Video"))
story += [
    mk.H2F(t("The two dialogs", "Kedua dialognya"), fig(t("The options for audio (left) and video (right).", "Pilihan untuk audio (kiri) dan video (kanan)."), "audio", "video", dialog=True, width=0.72)),
    mk.H2(t("Audio", "Audio")),
    mk.P(t(f"Select audio files and choose {MENU} › {U('tool_audio')}. M4A gives small files at the chosen quality. WAV is uncompressed and much larger; use it for editing. For MP3 and other formats, use {U('convert')} with the Media plugin.",
           f"Pilih file audio, lalu pilih {MENU} › {U('tool_audio')}. M4A menghasilkan file kecil sesuai kualitas yang dipilih. WAV tidak dikompres dan jauh lebih besar; pakai untuk penyuntingan. Untuk MP3 dan format lain, pakai {U('convert')} dengan plugin Media.")),
    mk.H2(t("Video", "Video")),
    mk.P(t(f"Select videos and choose {MENU} › {U('tool_video')}. The quality sets the largest picture size: 1080p, 720p or 480p. A smaller video is never enlarged. Video takes longer than any other job; the phone may get warm.",
           f"Pilih video, lalu pilih {MENU} › {U('tool_video')}. Kualitas menentukan ukuran gambar terbesar: 1080p, 720p, atau 480p. Video yang lebih kecil tidak diperbesar. Video butuh waktu paling lama dibanding tugas lain; ponsel bisa menghangat.")),
    mk.H3(t("Trimming a clip", "Memotong klip")),
    mk.P(t(f"Under {U('video_trim')}, type the start and the end in seconds. To keep from 0:30 to 1:15, type {C('30')} and {C('75')}. An empty field means the beginning or the end of the clip.",
           f"Di {U('video_trim')}, ketik awal dan akhir dalam detik. Untuk mengambil 0:30 sampai 1:15, ketik {C('30')} dan {C('75')}. Kolom kosong berarti awal atau akhir klip.")),
    mk.H3(t("Taking out the sound", "Mengambil suaranya")),
    mk.P(t(f"Under {U('video_output')}, choose {U('video_audio_m4a')} or {U('video_audio_wav')}. The video itself is not changed.", f"Di {U('video_output')}, pilih {U('video_audio_m4a')} atau {U('video_audio_wav')}. Videonya sendiri tidak berubah.")),
    mk.H2F(t("Frames and slideshows", "Frame dan slideshow"), fig(t("Exporting frames (left) and making a slideshow (right).", "Mengekspor frame (kiri) dan membuat slideshow (kanan)."), "frames", "slideshow", dialog=True, width=0.52)),
    mk.P(t(f"{MENU} › {U('tool_frames')} saves pictures from videos: one every few seconds, a number of them spread over the video, or every frame of a short part. Each video gets a folder of its own.",
           f"{MENU} › {U('tool_frames')} menyimpan gambar dari video: satu setiap beberapa detik, sejumlah gambar yang tersebar merata, atau semua frame dari satu bagian pendek. Tiap video mendapat folder sendiri.")),
    mk.P(t(f"{MENU} › {U('tool_slideshow')} turns selected pictures into a video. Set their order, the seconds per picture and the size; for music, select a song together with the pictures.",
           f"{MENU} › {U('tool_slideshow')} mengubah gambar terpilih menjadi video. Atur urutannya, lama tiap gambar, dan ukurannya; untuk musik, pilih sebuah lagu bersama gambarnya.")),
]

# ---- 11 --------------------------------------------------------------------------------
story += mk.chapter("11", t("Scanning, Text and Codes", "Pindai, Teks, dan Kode"),
                    t("Turn paper into a PDF, make scans searchable, and read or make QR codes and barcodes.", "Mengubah kertas menjadi PDF, membuat hasil pindai bisa dicari, serta membaca atau membuat kode QR dan barcode."), t("Camera and pictures", "Kamera dan gambar"))
story += [
    mk.H2F(t("Scanning a document", "Memindai dokumen"), fig(t("The corners of a photographed letter (left), and saving the straightened page (right).", "Sudut surat yang difoto (kiri), dan menyimpan halaman yang sudah diluruskan (kanan)."), "scan_corners", "scan_save", width=0.54, bottom=2340)),
    *mk.steps([
        t(f"On the Home screen, tap {U('tool_scan')} and photograph a page. Or select photos of pages and choose {MENU} › {U('tool_scan')}.", f"Di layar Beranda, ketuk {U('tool_scan')} lalu foto satu halaman. Atau pilih foto halaman, lalu pilih {MENU} › {U('tool_scan')}."),
        t(f"FileKit marks the corners of the page. Drag any that are wrong, then tap {U('scan_keep')}.", f"FileKit menandai sudut halaman. Seret yang belum tepat, lalu ketuk {U('scan_keep')}."),
        t("Continue with the next page, or finish.", "Lanjutkan ke halaman berikutnya, atau selesaikan."),
        t(f"Choose a name, a colour mode and the paper, and tap {U('scan_save')}. {U('scan_colour_bw')} suits text and keeps it readable where a shadow falls on the page.", f"Tentukan nama, mode warna, dan kertasnya, lalu ketuk {U('scan_save')}. {U('scan_colour_bw')} cocok untuk teks dan tetap terbaca walau halamannya terkena bayangan."),
    ]),
    mk.note("tip", t("Lay a white page on a dark table. The more it stands out, the better its corners are found.", "Taruh kertas putih di meja gelap. Makin kontras kertasnya, makin tepat sudutnya ditemukan.")),
    mk.H2F(t("Recognising text", "Mengenali teks"), fig(t("The OCR dialog.", "Dialog OCR."), "ocr", dialog=True, width=0.4)),
    mk.P(t(f"A scanned page is only a picture. {U('tool_ocr')} reads its text and lays it invisibly over the page, so that the PDF can be searched and its text copied; the page looks the same. It needs the OCR plugin; see chapter 14.",
           f"Halaman hasil pindai hanyalah gambar. {U('tool_ocr')} membaca teksnya dan menaruhnya tak terlihat di atas halaman, sehingga PDF bisa dicari dan teksnya bisa disalin; tampilannya tetap sama. Alat ini butuh plugin OCR; lihat bab 14.")),
    *mk.steps([
        t(f"Select PDFs or pictures and choose {MENU} › {U('tool_ocr')}.", f"Pilih PDF atau gambar, lalu pilih {MENU} › {U('tool_ocr')}."),
        t(f"Choose the language of the text. {U('ocr_both')} takes longer.", f"Pilih bahasa teksnya. {U('ocr_both')} butuh waktu lebih lama."),
        t(f"Turn on {U('ocr_txt')} if you also want a plain text file, then tap {B('ocr_start')}.", f"Nyalakan {U('ocr_txt')} kalau perlu file teks juga, lalu ketuk {B('ocr_start')}."),
    ]),
    mk.P(t("Printed text in a sharp, straight picture gives the best result. Handwriting is not recognised reliably. Check numbers and names before you rely on them.", "Teks cetak pada gambar yang tajam dan lurus memberi hasil terbaik. Tulisan tangan tidak dikenali dengan andal. Periksa angka dan nama sebelum dipakai.")),
    mk.H2F(t("Reading codes", "Membaca kode"), fig(t("A Wi-Fi code read from a picture (left), and making a code (right).", "Kode Wi-Fi yang dibaca dari gambar (kiri), dan membuat kode (kanan)."), "codes_read", "codes_create", dialog=True, width=0.72)),
    mk.P(t(f"Tap {U('tool_scan_code')} on the Home screen and point the camera at a QR code or barcode, or select pictures and choose {MENU} › {U('tool_read_codes')}. FileKit first shows what the code holds. Nothing opens by itself: a link opens only after you have seen its whole address.",
           f"Ketuk {U('tool_scan_code')} di layar Beranda lalu arahkan kamera ke kode QR atau barcode, atau pilih gambar lalu pilih {MENU} › {U('tool_read_codes')}. FileKit menampilkan dulu isi kodenya. Tidak ada yang terbuka sendiri: tautan baru terbuka setelah kamu melihat alamat lengkapnya.")),
    mk.P(t(f"Wi-Fi networks, contacts, e-mail addresses and phone numbers get buttons of their own. {U('codes_history')} keeps what you scanned.",
           f"Jaringan Wi-Fi, kontak, alamat email, dan nomor telepon punya tombol sendiri. {U('codes_history')} menyimpan yang pernah dipindai.")),
    mk.H2(t("Making codes", "Membuat kode")),
    *mk.steps([
        t(f"On the Home screen, tap {U('tool_create_code')}.", f"Di layar Beranda, ketuk {U('tool_create_code')}."),
        t("Choose the kind and type the content. For EAN and UPC barcodes FileKit adds or checks the last digit.", "Pilih jenisnya, lalu ketik isinya. Untuk barcode EAN dan UPC, FileKit menambahkan atau memeriksa digit terakhirnya."),
        t(f"Choose the size, the colours and PNG, SVG or PDF, and tap {B('codes_create')}. The file is saved in the folder open in {U('files')}.", f"Pilih ukuran, warna, dan PNG, SVG, atau PDF, lalu ketuk {B('codes_create')}. Filenya disimpan di folder yang terbuka di {U('files')}."),
    ]),
    mk.P(t(f"{U('codes_many')} makes one code for each line you type or paste. Print a code once and scan it before you print many.", f"{U('codes_many')} membuat satu kode untuk tiap baris yang diketik atau ditempel. Cetak satu dulu dan coba pindai sebelum mencetak banyak.")),
]

# ---- 12 --------------------------------------------------------------------------------
story += mk.chapter("12", t("Sending and Receiving", "Kirim dan Terima"),
                    t("Move files straight to another phone or computer on the same Wi-Fi, without the internet.", "Memindahkan file langsung ke ponsel atau komputer lain di Wi-Fi yang sama, tanpa internet."), t("Tool · Send and receive", "Alat · Kirim dan terima"))
story += [
    mk.H2(t("Before you start", "Sebelum mulai")),
    *mk.bullets([
        t("Both devices need FileKit 1.23 or newer. On Android the Transfer plugin must be installed too (chapter 14); on a computer it is built in.", "Kedua perangkat butuh FileKit 1.23 atau lebih baru. Di Android, plugin Transfer juga harus terpasang (bab 14); di komputer sudah bawaan."),
        t("Both must be on the same Wi-Fi, or one must use the hotspot of the other. Many guest networks keep devices apart; use a hotspot there.", "Keduanya harus di Wi-Fi yang sama, atau yang satu memakai hotspot yang lain. Banyak jaringan tamu memisahkan perangkat; pakai hotspot di sana."),
    ]),
    mk.H2F(t("Sending", "Mengirim"), fig(t("The start of a transfer (left), and the code for the other device (right).", "Awal pengiriman (kiri), dan kode untuk perangkat lain (kanan)."), "transfer_send", "transfer_code", width=0.6)),
    *mk.steps([
        t(f"Select files or folders and choose {MENU} › {U('transfer_send')}.", f"Pilih file atau folder, lalu pilih {MENU} › {U('transfer_send')}."),
        t(f"Tap {U('transfer_show_code')}.", f"Ketuk {U('transfer_show_code')}."),
        t(f"On the other device, open {U('tool_transfer')} › {U('transfer_receive_files')} and scan the code, or type it.", f"Di perangkat lain, buka {U('tool_transfer')} › {U('transfer_receive_files')}, lalu pindai atau ketik kodenya."),
        t("Wait until the other side has accepted, and keep the screen open until the end.", "Tunggu sampai pihak lain menerima, dan biarkan layarnya terbuka sampai selesai."),
    ]),
    mk.P(t("It also works the other way round: the receiving device shows the code and the sending one scans it. That helps when only one of them has a camera.", "Sebaliknya juga bisa: perangkat penerima menampilkan kode dan pengirim memindainya. Ini berguna kalau hanya satu yang punya kamera.")),
    mk.H2F(t("Receiving", "Menerima"), fig(t("The question before anything is saved (left), and the end of the transfer (right).", "Pertanyaan sebelum ada yang disimpan (kiri), dan akhir pengiriman (kanan)."), "transfer_offer", "transfer_done", width=0.6)),
    mk.P(t(f"On the Home screen, tap {U('tool_transfer')} › {U('transfer_receive_files')}. The files go to the folder open in {U('files')}. After the devices have found each other, FileKit shows who sends, how many files and how large they are. Nothing is saved before you tap {B('transfer_accept')}, and no file of yours is overwritten.",
           f"Di layar Beranda, ketuk {U('tool_transfer')} › {U('transfer_receive_files')}. File masuk ke folder yang terbuka di {U('files')}. Setelah kedua perangkat terhubung, FileKit menampilkan siapa pengirimnya, berapa filenya, dan berapa besarnya. Tidak ada yang disimpan sebelum kamu mengetuk {B('transfer_accept')}, dan tidak ada filemu yang tertimpa.")),
    mk.P(t("If the connection breaks, the files that arrived whole stay and the unfinished one is removed. Start again to send the rest.", "Kalau sambungan putus, file yang sudah utuh tetap ada dan yang belum selesai dihapus. Mulai lagi untuk mengirim sisanya.")),
    mk.H2(t("Safety", "Keamanan")),
    mk.P(t("Everything between the two devices is encrypted, with a new key each time. A code works once and for five minutes. FileKit connects only to addresses in the local network and uses no server.", "Semua yang lewat di antara kedua perangkat dienkripsi, dengan kunci baru setiap kali. Satu kode berlaku sekali dan selama lima menit. FileKit hanya terhubung ke alamat di jaringan lokal dan tidak memakai server.")),
    mk.note("warn", t("Show the code only to the device that should connect; whoever reads it first can take its place. Accept files only if you expect them, and open programs you receive only if you trust the sender.", "Tunjukkan kodenya hanya ke perangkat yang dituju; siapa pun yang membacanya lebih dulu bisa mengambil tempatnya. Terima file hanya kalau memang kamu tunggu, dan buka program yang kamu terima hanya kalau kamu percaya pengirimnya.")),
]

# ---- 13 --------------------------------------------------------------------------------
story += mk.chapter("13", t("Privacy", "Privasi"),
                    t("See what a file tells about you, remove it, and clear what FileKit remembers.", "Melihat apa yang dibocorkan sebuah file, menghapusnya, dan membersihkan catatan FileKit."), t("Metadata and FileKit data", "Metadata dan data FileKit"))
story += [
    mk.H2F(t("Removing metadata", "Menghapus metadata"), fig(t("Details hidden in a photo and a PDF.", "Data tersembunyi di sebuah foto dan PDF."), "metadata", dialog=True)),
    mk.P(t("<i>Metadata</i> is information stored inside a file beside its visible content: where a photo was taken, with which camera, or who wrote a document.", "<i>Metadata</i> adalah informasi di dalam file selain isinya yang terlihat: di mana foto diambil, dengan kamera apa, atau siapa penulis dokumennya.")),
    *mk.steps([
        t(f"Select files and choose {MENU} › {U('tool_metadata')}. FileKit lists what it finds.", f"Pilih file, lalu pilih {MENU} › {U('tool_metadata')}. FileKit menampilkan apa yang ditemukan."),
        t(f"Tap {B('meta_remove')}. A clean copy is made; share that one.", f"Ketuk {B('meta_remove')}. Salinan bersih dibuat; bagikan yang itu."),
    ]),
    mk.P(t("This works for PDF, JPG, PNG, WebP, MP3, FLAC, WAV, M4A, MP4, MOV, 3GP and WebM. The quality does not change. To only look, tap", "Ini berlaku untuk PDF, JPG, PNG, WebP, MP3, FLAC, WAV, M4A, MP4, MOV, 3GP, dan WebM. Kualitasnya tidak berubah. Kalau hanya ingin melihat, ketuk") + f" {CANCEL}."),
    mk.note("warn", t("Only metadata is removed. A name, address or face that is visible in the picture or text stays.", "Yang dihapus hanya metadata. Nama, alamat, atau wajah yang terlihat di gambar atau teks tetap ada.")),
    mk.H2(t("What FileKit remembers", "Yang diingat FileKit")),
    mk.table([[t("Data", "Data"), t("Where", "Tempat"), t("Kept", "Disimpan")],
              [t("Job history and recent files", "Riwayat tugas dan file terbaru"), t("Inside the application", "Di dalam aplikasi"), t("Until you clear it", "Sampai kamu hapus")],
              [t("Books, their last pages and bookmarks, scanned codes, saved signature", "Buku, halaman terakhir dan penandanya, kode yang dipindai, tanda tangan tersimpan"), t("Inside the application", "Di dalam aplikasi"), t("Until you clear it", "Sampai kamu hapus")],
              [U("trash"), C(".FileKit"), t("30 days", "30 hari")],
              [t("Temporary files", "File sementara"), t("Inside the application", "Di dalam aplikasi"), t("Until the job ends", "Sampai tugas selesai")],
              [t("Language and theme", "Bahasa dan tema"), t("Inside the application", "Di dalam aplikasi"), t("Until FileKit is uninstalled", "Sampai FileKit dihapus")],
              [t("Passwords", "Kata sandi"), "–", t("Never stored", "Tidak pernah disimpan")]], [36, 34, 30]),
    mk.P(t(f"{U('settings')} › {U('clear_data')} removes the history, recent files, the last pages and bookmarks of your books, scanned codes, the saved signature and temporary files, and empties the trash. Your other files and all results stay.",
           f"{U('settings')} › {U('clear_data')} menghapus riwayat, file terbaru, halaman terakhir dan penanda bukumu, kode yang dipindai, tanda tangan tersimpan, dan file sementara, serta mengosongkan sampah. File lain dan semua hasil tetap ada.")),
    mk.note("caution", t("Clear the data before you uninstall FileKit if files in the trash should not remain on the phone.", "Hapus data dulu sebelum mencopot FileKit kalau file di sampah tidak boleh tertinggal di ponsel.")),
]

# ---- 14 --------------------------------------------------------------------------------
story += mk.chapter("14", "Plugin" if lang == "id" else "Plugins",
                    t("Add formats and functions that FileKit does not have on its own.", "Menambah format dan fungsi yang tidak dimiliki FileKit sendiri."), t("Optional", "Opsional"))
story += [
    mk.H2(t("What a plugin is", "Apa itu plugin")),
    mk.P(t("A plugin is a separate small application without an icon. FileKit accepts only plugins signed by its own developer. There are four, for any Android phone with a 64-bit or 32-bit ARM processor:",
           "Plugin adalah aplikasi kecil terpisah tanpa ikon. FileKit hanya menerima plugin yang ditandatangani developernya sendiri. Ada empat, untuk semua ponsel Android dengan prosesor ARM 64-bit atau 32-bit:")),
    mk.table([[t("Plugin", "Plugin"), t("Size", "Ukuran"), t("Adds", "Menambah")],
              [mk.ui("Media"), "13 MB", t("Android 8.0. Writes MP3, Ogg Vorbis, Opus, FLAC, MKV, MOV, WebM and animated GIF; reads WMA, AIFF, AVI and FLV.", "Android 8.0. Menulis MP3, Ogg Vorbis, Opus, FLAC, MKV, MOV, WebM, dan GIF animasi; membaca WMA, AIFF, AVI, dan FLV.")],
              [mk.ui("OCR"), "6 MB", t("Android 8.0. Text recognition in English and Indonesian; see section 11.2.", "Android 8.0. Pengenalan teks bahasa Inggris dan Indonesia; lihat bagian 11.2.")],
              [mk.ui("Viewer"), "1 MB", t("Pictures, audio, video and EPUB books inside FileKit; see chapter 3.", "Gambar, audio, video, dan buku EPUB di dalam FileKit; lihat bab 3.")],
              [mk.ui("Transfer"), "1 MB", t("Sending and receiving; see chapter 12.", "Kirim dan terima; lihat bab 12.")]], [16, 14, 70]),
    mk.P(t("Only the Transfer plugin has a network permission, which it needs to reach devices on your Wi-Fi. FileKit and the other plugins have none.", "Hanya plugin Transfer yang punya izin jaringan, karena harus menjangkau perangkat di Wi-Fi kamu. FileKit dan plugin lain tidak punya.")),
    mk.H2F(t("Installing a plugin", "Memasang plugin"), fig(t("Choosing a locked format (left) opens the plugin sheet (right).", "Memilih format terkunci (kiri) membuka lembar plugin (kanan)."), "convert_locked", "plugin_sheet")),
    *mk.steps([
        t(f"In {U('convert_to')} choose a format marked {U('convert_locked', 'Media')}. Or open {U('settings')} › {U('plugins_manage')} and tap {U('plugin_get')}.", f"Di {U('convert_to')} pilih format bertanda {U('convert_locked', 'Media')}. Atau buka {U('settings')} › {U('plugins_manage')}, lalu ketuk {U('plugin_get')}."),
        t(f"Tap {U('plugin_download')} and open the downloaded file, for example {C('FileKit-Media.apk')}, to install it. If you already have the file, tap {U('plugin_install_file')}.", f"Ketuk {U('plugin_download')}, lalu buka file yang diunduh, misalnya {C('FileKit-Media.apk')}, untuk memasangnya. Kalau filenya sudah ada, ketuk {U('plugin_install_file')}."),
        t("Return to FileKit. The conversion you started continues by itself.", "Kembali ke FileKit. Konversi yang tadi dimulai berlanjut sendiri."),
    ]),
    mk.P(t(f"For a phone without internet, {U('plugin_show_qr')} lets another device download the file.", f"Untuk ponsel tanpa internet, {U('plugin_show_qr')} membantu perangkat lain mengunduh filenya.")),
    mk.H2F(t("Managing plugins", "Mengelola plugin"), fig(t("The Plugins screen.", "Layar Plugin."), "plugins", bottom=2140)),
    mk.P(t(f"{U('plugin_check_updates')} opens the download page in the browser, since FileKit itself cannot go online. {U('plugin_remove')} uninstalls a plugin; your files are not affected.",
           f"{U('plugin_check_updates')} membuka halaman unduhan di browser, karena FileKit sendiri tidak bisa terhubung ke internet. {U('plugin_remove')} mencopot plugin; file kamu tidak terpengaruh.")),
]

# ---- 15 --------------------------------------------------------------------------------
def desk(name, caption, width):
    return mk.figure(f"desktop-{name}.png", caption, width=width)


story += mk.chapter("15", t("FileKit on a Computer", "FileKit di Komputer"),
                    t("The same tools on Windows, macOS and Linux, and Office files as well.", "Alat yang sama di Windows, macOS, dan Linux, ditambah file Office."), t("Desktop application", "Aplikasi desktop"))
story += [
    mk.H2(t("Installing", "Memasang")),
    mk.table([[t("System", "Sistem"), t("File", "File"), t("Needs", "Butuh")],
              ["Windows", C("…-setup.exe") + t(" or ", " atau ") + C(".msi"), t("Windows 10 or newer, 64-bit", "Windows 10 atau lebih baru, 64-bit")],
              ["macOS", C(".dmg"), t("Intel (macOS 10.15) or Apple silicon (macOS 11)", "Intel (macOS 10.15) atau Apple silicon (macOS 11)")],
              ["Linux", C(".AppImage") + ", " + C(".deb") + t(" or ", " atau ") + C(".rpm"), t("64-bit, WebKitGTK 4.1", "64-bit, WebKitGTK 4.1")]], [18, 42, 46]),
    mk.P(t("The files are on the same website as the Android application. They are not signed, so Windows and macOS warn before the first start.", "Filenya ada di situs yang sama dengan aplikasi Android. File itu tidak ditandatangani, jadi Windows dan macOS memberi peringatan sebelum pertama kali dijalankan.")),
    mk.H2F(t("What is different", "Yang berbeda"), desk("home", t("The Home screen on a computer.", "Layar Beranda di komputer."), 0.72)),
    *mk.bullets([
        t(f"Click a file to select it, hold Ctrl or Shift for more, and right-click for the tools. {D('transfer_receive_here')} is in the menu of a folder.", f"Klik file untuk memilihnya, tahan Ctrl atau Shift untuk menambah, dan klik kanan untuk membuka alatnya. {D('transfer_receive_here')} ada di menu folder."),
        t("No plugins are needed: MP3, WebM, text recognition, the viewer and sending are built in.", "Tidak perlu plugin: MP3, WebM, pengenalan teks, penampil, dan pengiriman sudah bawaan."),
        t("The camera is not used. Scan and read codes from pictures.", "Kamera tidak dipakai. Pindai dokumen dan baca kode dari gambar."),
        t("HEIC and AVIF can be read but not written. PDF pages can also become JPG or WebP.", "HEIC dan AVIF bisa dibaca tetapi tidak bisa ditulis. Halaman PDF juga bisa menjadi JPG atau WebP."),
    ]),
    mk.H2(t("Keys", "Tombol pintas")),
    mk.table([[t("Key", "Tombol"), t("Action", "Tindakan")],
              [C("Ctrl+1") + " – " + C("Ctrl+4"), t("Home, Files, History, Trash", "Beranda, File, Riwayat, Sampah")],
              [C("Ctrl+C") + ", " + C("Ctrl+X") + ", " + C("Ctrl+V"), t("Copy, move, paste here", "Salin, pindahkan, tempel di sini")],
              [C("F2") + ", " + C("Delete") + ", " + C("Ctrl+N"), t("Rename, delete, new folder", "Ganti nama, hapus, folder baru")],
              [C("Backspace"), t("Up one folder", "Naik satu folder")]], [40, 60]),
    mk.H2F(t("Office files", "File Office"), desk("office", t("Converting a Word document.", "Mengonversi dokumen Word."), 0.72)),
    mk.P(t(f"{D('tool_office_to_pdf')} turns Word, Excel, PowerPoint, OpenDocument, RTF and CSV files into PDF. {D('tool_office_convert')} changes them to another format of the same kind, such as DOCX to ODT or XLSX to CSV. Both need LibreOffice, a free office suite, installed on the computer. FileKit only converts Office files; it does not edit them, and there is no such tool on Android.",
           f"{D('tool_office_to_pdf')} mengubah file Word, Excel, PowerPoint, OpenDocument, RTF, dan CSV menjadi PDF. {D('tool_office_convert')} mengubahnya ke format lain yang sejenis, misalnya DOCX ke ODT atau XLSX ke CSV. Keduanya butuh LibreOffice, aplikasi kantor gratis, yang terpasang di komputer. FileKit hanya mengonversi file Office, tidak menyuntingnya, dan alat ini tidak ada di Android.")),
    mk.note("tip", t("The layout may shift a little, as when a document is opened in another office program. Look through the result before you send it.", "Tata letaknya bisa sedikit bergeser, seperti saat dokumen dibuka di program kantor lain. Periksa hasilnya sebelum dikirim.")),
]

# ---- 16 --------------------------------------------------------------------------------
story += mk.chapter("16", t("Troubleshooting", "Mengatasi Masalah"),
                    t("What the messages mean and what to do about them.", "Arti pesan yang muncul dan apa yang harus dilakukan."), t("Reference", "Rujukan"))
H = [t("Message or symptom", "Pesan atau gejala"), t("Meaning", "Arti"), t("What to do", "Yang dilakukan")]
story += [
    mk.H2(t("Any file", "Semua file")),
    mk.table([H,
              [Q("job_error_unreadable"), t("The file is damaged, or its contents do not match its name.", "File rusak, atau isinya tidak sesuai namanya."), t("Open it in another application. If that fails too, get a new copy.", "Buka di aplikasi lain. Kalau gagal juga, ambil salinan baru.")],
              [Q("job_error_too_large"), t("The phone has too little free memory for this file.", "Memori ponsel tidak cukup untuk file ini."), t("Close other applications and try again, or use a smaller file.", "Tutup aplikasi lain lalu coba lagi, atau pakai file yang lebih kecil.")],
              [Q("job_error_interrupted"), t("Android closed FileKit, often to save battery.", "Android menutup FileKit, sering kali untuk menghemat baterai."), t("Start the job again. Exclude FileKit from battery saving if it happens often.", "Mulai lagi tugasnya. Kecualikan FileKit dari penghemat baterai kalau sering terjadi.")],
              [Q("convert_none"), t("No tool can turn these files into a common format.", "Tidak ada format yang bisa dicapai semua file itu."), t("Select files of one kind only, for example only images.", "Pilih file sejenis saja, misalnya hanya gambar.")],
              ], [40, 32, 34]),
    mk.H2(t("Compressing", "Kompres")),
    mk.table([H,
              [Q("job_error_not_smaller"), t("The file cannot shrink at this quality.", "File tidak bisa mengecil pada kualitas ini."), t("Choose a lower quality, or keep the file.", "Pilih kualitas lebih rendah, atau biarkan filenya.")],
              [Q("job_error_target_missed", "180 KB"), t("Even the lowest quality is larger than the target.", "Kualitas terendah pun masih lebih besar dari target."), t(f"Set a larger target, or make the picture smaller with {U('tool_images')}.", f"Naikkan target, atau perkecil gambarnya dengan {U('tool_images')}.")],
              ], [40, 32, 34]),
    mk.H2("PDF"),
    mk.table([H,
              [Q("job_error_pdf_encrypted"), t("The tool cannot read a locked PDF.", "Alat ini tidak bisa membaca PDF terkunci."), t(f"Make an unlocked copy with {U('tool_unlock_pdf')} and use that.", f"Buat salinan tanpa kunci dengan {U('tool_unlock_pdf')}, lalu pakai yang itu.")],
              [Q("job_error_pdf_wrong_password"), t("The password does not match.", "Kata sandi tidak cocok."), t(f"Check capitals and spaces with {U('pdf_password_show')}.", f"Periksa huruf besar dan spasi dengan {U('pdf_password_show')}.")],
              [Q("job_error_pdf_bad_range", 5), t("A page number is outside the PDF.", "Nomor halaman di luar isi PDF."), t(f"Type pages such as {C('1-3,5')}.", f"Ketik halaman seperti {C('1-3,5')}.")],
              ], [40, 32, 34]),
    mk.H2(t("Archives", "Arsip")),
    mk.table([H,
              [Q("job_error_archive_password"), t("The archive is locked.", "Arsip terkunci."), t("Extract again with the right password.", "Ekstrak lagi dengan kata sandi yang benar.")],
              [Q("job_error_archive_unsafe", "../x"), t("The archive was built to place files elsewhere on the phone.", "Arsip dibuat untuk menaruh file di tempat lain di ponsel."), t("Do not trust it. Ask the sender about it.", "Jangan dipercaya. Tanyakan ke pengirimnya.")],
              [Q("job_error_archive_bomb"), t("A tiny archive holds a huge amount of data.", "Arsip kecil berisi data yang sangat besar."), t("Delete it, unless you made it yourself.", "Hapus, kecuali kamu sendiri yang membuatnya.")],
              ], [40, 32, 34]),
    mk.H2(t("Audio, video and plugins", "Audio, video, dan plugin")),
    mk.table([H,
              [Q("job_error_media_unsupported"), t("The phone has no decoder or encoder for this kind of file.", "Ponsel tidak punya decoder atau encoder untuk jenis file ini."), t(f"Try {U('convert')} with the Media plugin installed.", f"Coba {U('convert')} dengan plugin Media terpasang.")],
              [Q("job_error_media_no_audio"), t("The video is silent.", "Videonya tanpa suara."), t("Nothing can be taken out.", "Tidak ada suara yang bisa diambil.")],
              [Q("job_error_plugin_missing"), t("The plugin was removed before the job began.", "Plugin dicopot sebelum tugas dimulai."), t("Install it again; see section 14.2.", "Pasang lagi; lihat bagian 14.2.")],
              [Q("plugin_wrong_key"), t("The file does not come from FileKit’s developer.", "File itu bukan dari developer FileKit."), t("Download it from the FileKit website.", "Unduh dari situs FileKit.")],
              [t("HEIC or AVIF is not offered as a target", "HEIC atau AVIF tidak ditawarkan"), t("The phone cannot write that format. HEIC needs Android 9, AVIF Android 14, and a suitable encoder.", "Ponsel tidak bisa menulis format itu. HEIC butuh Android 9, AVIF butuh Android 14, dan encoder yang sesuai."), t("Use WebP or JPG.", "Pakai WebP atau JPG.")],
              ], [40, 32, 34]),
    mk.H2(t("Codes and redaction", "Kode dan penyensoran")),
    mk.table([H,
              [Q("codes_none"), t("The code is blurred, cut off or too small in the picture.", "Kodenya buram, terpotong, atau terlalu kecil di gambar."), t("Take the picture closer and straight from the front.", "Ambil gambar lebih dekat dan lurus dari depan.")],
              [Q("job_error_redact_nothing"), t("The words are not in the PDF as text.", "Kata itu tidak ada di PDF sebagai teks."), t("Check the spelling, or draw boxes over them.", "Periksa ejaannya, atau gambar kotak di atasnya.")],
              ], [40, 32, 34]),
    mk.H2(t("Sending and receiving", "Kirim dan terima")),
    mk.table([H,
              [Q("transfer_no_network"), t("There is no network to use.", "Tidak ada jaringan yang bisa dipakai."), t("Connect both devices to the same Wi-Fi.", "Sambungkan kedua perangkat ke Wi-Fi yang sama.")],
              [Q("transfer_not_reached"), t("The network does not let the devices talk to each other, or a firewall blocks FileKit.", "Jaringan tidak mengizinkan perangkat saling terhubung, atau firewall memblokir FileKit."), t("Use the hotspot of one device, or allow FileKit in the firewall.", "Pakai hotspot salah satu perangkat, atau izinkan FileKit di firewall.")],
              [Q("transfer_wrong_code"), t("The code was used already, or is older than five minutes.", "Kodenya sudah dipakai, atau lebih dari lima menit."), t("Show a new code.", "Tampilkan kode baru.")],
              [Q("transfer_both_send"), t("Both sides chose files to send.", "Kedua pihak memilih file untuk dikirim."), t(f"Open {U('transfer_receive_files')} on one of them.", f"Buka {U('transfer_receive_files')} di salah satunya.")],
              ], [40, 32, 34]),
    mk.H2(t("Reporting a problem", "Melaporkan masalah")),
    mk.P(t(f"Open an issue at {C('github.com/muhammadzaini213/Portable-FileKit')} with the FileKit version from {U('settings')}, the phone model, the Android version, and the message you saw. Do not attach private files; issues are public.",
           f"Buat issue di {C('github.com/muhammadzaini213/Portable-FileKit')} dengan versi FileKit dari {U('settings')}, tipe ponsel, versi Android, dan pesan yang muncul. Jangan lampirkan file pribadi; issue bisa dibaca siapa saja.")),
]

# ---- A ---------------------------------------------------------------------------------
yes, no = t("Yes", "Ya"), "–"
plug = t("Media plugin", "Plugin Media")
story += mk.chapter("A", t("Supported Formats", "Format yang Didukung"),
                    t("What FileKit reads and writes, and where a plugin is needed.", "Yang bisa dibaca dan ditulis FileKit, dan mana yang butuh plugin."), t("Appendix", "Lampiran"))
F = [t("Format", "Format"), t("Reads", "Membaca"), t("Writes", "Menulis")]
W = [40, 30, 36]
story += [
    mk.H3(t("Images and PDF", "Gambar dan PDF")),
    mk.table([F, ["JPG, PNG, WebP, GIF, BMP, TIFF, ICO", yes, yes],
              ["HEIC / HEIF", "Android 9+", t("Android 9+, if the phone has the encoder", "Android 9+, kalau ponsel punya encodernya")],
              ["AVIF", "Android 12+", t("Android 14+, if the phone has the encoder", "Android 14+, kalau ponsel punya encodernya")],
              ["PDF", yes, t("From images and scans", "Dari gambar dan hasil pindai")],
              [t("SVG", "SVG"), no, t("QR codes and barcodes", "Kode QR dan barcode")]], W),
    mk.H3("Audio"),
    mk.table([F, ["M4A / AAC, WAV", yes, yes], ["MP3, Ogg Vorbis, Opus, FLAC", yes, plug], ["AMR", yes, no], ["WMA, AIFF", plug, no]], W),
    mk.H3("Video"),
    mk.table([F, ["MP4", yes, yes], ["MKV, MOV, WebM", yes, plug], ["3GP", yes, no], ["AVI, FLV", plug, no], [t("Animated GIF", "GIF animasi"), plug, plug]], W),
    mk.H3(t("Archives", "Arsip")),
    mk.table([F, ["ZIP, 7Z", yes, t("Yes, with optional password", "Ya, kata sandi opsional")], ["TAR.GZ, TAR.XZ", yes, yes], ["TAR", yes, t("With Convert only", "Hanya lewat Konversi")], ["GZ, BZ2", yes, no]], W),
    mk.H3("Office"),
    mk.P(t("Only on a computer, with LibreOffice installed: DOCX, DOC, ODT, RTF, XLSX, XLS, ODS, CSV, PPTX, PPT and ODP, to PDF or to another format of the same kind.", "Hanya di komputer, dengan LibreOffice terpasang: DOCX, DOC, ODT, RTF, XLSX, XLS, ODS, CSV, PPTX, PPT, dan ODP, ke PDF atau ke format lain yang sejenis.")),
    mk.P(t("The tables in this appendix describe the Android application. On a computer, everything marked “Media plugin” is built in.", "Tabel di lampiran ini menjelaskan aplikasi Android. Di komputer, semua yang bertanda “Plugin Media” sudah bawaan.")),
    mk.note("note", t("Whether a video opens also depends on the phone: the file may use a codec that the phone does not have.", "Terbuka atau tidaknya sebuah video juga bergantung pada ponsel: file bisa memakai codec yang tidak dimiliki ponsel.")),
]

mk.build(story)
