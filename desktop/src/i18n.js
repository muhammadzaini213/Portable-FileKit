// Every text of the app, in English and Indonesian: key: [en, id].
// Counted texts are { one, other } in English; Indonesian has one form.
const TEXT = {
  home: ["Home", "Beranda"],
  files: ["Files", "File"],
  tools: ["Tools", "Alat"],
  recent: ["Recent", "Terbaru"],
  recent_empty: ["Files you make with FileKit show up here.", "File yang kamu buat dengan FileKit muncul di sini."],
  coming_in: ["Coming in v{0}", "Hadir di v{0}"],
  coming_later: ["Later", "Nanti"],
  coming_toast: ["{0} is not on desktop yet. FileKit for Android already has it.", "{0} belum ada di desktop. FileKit untuk Android sudah punya."],
  coming_toast_later: ["{0} is planned for later.", "{0} direncanakan untuk nanti."],

  tool_convert: ["Convert", "Konversi"],
  tool_compress: ["Compress", "Kompres"],
  tool_images: ["Edit images", "Edit gambar"],
  tool_images_to_pdf: ["Images to PDF", "Gambar ke PDF"],
  tool_merge_pdf: ["Merge PDF", "Gabung PDF"],
  tool_split_pdf: ["Split PDF", "Pisah PDF"],
  tool_pdf_pages: ["Edit PDF pages", "Edit halaman PDF"],
  tool_pdf_to_images: ["PDF to images", "PDF ke gambar"],
  tool_zip: ["Archive", "Arsip"],
  tool_extract: ["Extract", "Ekstrak"],
  tool_audio: ["Audio", "Audio"],
  tool_video: ["Video", "Video"],
  tool_protect_pdf: ["Protect PDF", "Kunci PDF"],
  tool_unlock_pdf: ["Unlock PDF", "Buka kunci PDF"],
  tool_metadata: ["Remove metadata", "Hapus metadata"],
  tool_office_to_pdf: ["Office to PDF", "Office ke PDF"],

  place_home: ["Home folder", "Folder utama"],
  place_desktop: ["Desktop", "Desktop"],
  place_documents: ["Documents", "Dokumen"],
  place_downloads: ["Downloads", "Unduhan"],
  place_pictures: ["Pictures", "Gambar"],
  place_music: ["Music", "Musik"],
  place_videos: ["Videos", "Video"],
  drives: ["Drives", "Drive"],
  up: ["Up one folder", "Naik satu folder"],
  path: ["Folder path", "Lokasi folder"],
  folder: ["Folder", "Folder"],
  link: ["Link", "Tautan"],
  empty_folder: ["This folder is empty", "Folder ini kosong"],

  selected: ["{0} selected", "{0} dipilih"],
  open: ["Open", "Buka"],
  reveal: ["Show in file manager", "Tampilkan di pengelola file"],
  copy: ["Copy", "Salin"],
  move: ["Move", "Pindahkan"],
  rename: ["Rename", "Ganti nama"],
  delete: ["Delete", "Hapus"],
  select_all: ["Select all", "Pilih semua"],
  new_folder: ["New folder", "Folder baru"],
  name: ["Name", "Nama"],
  close: ["Close", "Tutup"],
  cancel: ["Cancel", "Batal"],
  ok: ["OK", "OK"],
  paste_here: ["Paste here", "Tempel di sini"],
  paste_copy: [{ one: "Copy {0} item to…", other: "Copy {0} items to…" }, "Salin {0} item ke…"],
  paste_move: [{ one: "Move {0} item to…", other: "Move {0} items to…" }, "Pindahkan {0} item ke…"],
  delete_confirm: [{ one: "Move {0} item to the trash?", other: "Move {0} items to the trash?" }, "Pindahkan {0} item ke Sampah?"],
  moved_to_trash: ["Moved to the trash", "Dipindahkan ke Sampah"],

  trash: ["Trash", "Sampah"],
  trash_empty: ["The trash is empty", "Sampah kosong"],
  trash_note: ["Items deleted in FileKit stay here for {0} days, then they are removed for good.", "Item yang dihapus di FileKit disimpan di sini selama {0} hari, lalu dihapus permanen."],
  restore: ["Restore", "Pulihkan"],
  restored: ["Restored to {0}", "Dipulihkan ke {0}"],
  delete_forever: ["Delete for good", "Hapus permanen"],
  delete_forever_confirm: ["Delete “{0}” for good? This cannot be undone.", "Hapus “{0}” permanen? Tindakan ini tidak bisa dibatalkan."],
  empty_trash: ["Empty trash", "Kosongkan Sampah"],
  empty_trash_confirm: ["Delete everything in the trash for good? This cannot be undone.", "Hapus permanen semua isi Sampah? Tindakan ini tidak bisa dibatalkan."],
  deleted_from: ["From {0}", "Dari {0}"],

  jobs: ["Jobs", "Tugas"],
  history: ["History", "Riwayat"],
  history_empty: ["No jobs yet", "Belum ada tugas"],
  clear_history: ["Clear history", "Hapus riwayat"],
  clear_history_confirm: ["Clear the list of finished jobs? Your files stay where they are.", "Hapus daftar tugas yang sudah selesai? File kamu tetap di tempatnya."],
  cancel_job: ["Cancel", "Batalkan"],
  job_progress: ["{0} of {1} · {2}", "{0} dari {1} · {2}"],
  job_copy: [{ one: "Copy {0} item", other: "Copy {0} items" }, "Salin {0} item"],
  job_move: [{ one: "Move {0} item", other: "Move {0} items" }, "Pindahkan {0} item"],
  job_outputs: ["Output", "Hasil"],
  job_errors: ["Problems", "Masalah"],
  job_to: ["To {0}", "Ke {0}"],
  job_with_errors: [{ one: "Done with {0} problem", other: "Done with {0} problems" }, "Selesai dengan {0} masalah"],
  state_queued: ["Waiting", "Menunggu"],
  state_running: ["Running", "Berjalan"],
  state_done: ["Done", "Selesai"],
  state_failed: ["Failed", "Gagal"],
  state_cancelled: ["Cancelled", "Dibatalkan"],
  quit_title: ["A job is still running", "Masih ada tugas berjalan"],
  quit_text: ["Closing FileKit cancels it. Files that are not finished are removed.", "Menutup FileKit akan membatalkannya. File yang belum selesai akan dihapus."],
  quit_confirm: ["Cancel job and close", "Batalkan tugas dan tutup"],
  quit_wait: ["Keep FileKit open", "Biarkan FileKit terbuka"],

  error_invalid_name: ["This name cannot be used. Avoid / \\ : * ? \" < > | and names that are only dots.", "Nama ini tidak bisa dipakai. Hindari / \\ : * ? \" < > | dan nama yang hanya titik."],
  error_exists: ["Something with that name is already here.", "Sudah ada item dengan nama itu di sini."],
  error_missing: ["it is gone", "sudah tidak ada"],
  error_denied: ["no permission", "tidak punya izin"],
  error_disk_full: ["the drive is full", "drive penuh"],
  error_into_itself: ["a folder cannot go inside itself", "folder tidak bisa dimasukkan ke dalam dirinya sendiri"],
  error_same_folder: ["it is already in this folder", "sudah ada di folder ini"],
  error_source_kept: ["copied, but the original could not be removed", "sudah disalin, tapi file aslinya tidak bisa dihapus"],
  error_interrupted: ["FileKit was closed before the job finished", "FileKit ditutup sebelum tugas selesai"],
  error_failed: ["could not finish ({0})", "tidak bisa diselesaikan ({0})"],

  job_convert: [{ one: "Convert {0} file", other: "Convert {0} files" }, "Konversi {0} file"],
  job_compress: [{ one: "Compress {0} file", other: "Compress {0} files" }, "Kompres {0} file"],
  job_image_edit: [{ one: "Edit {0} image", other: "Edit {0} images" }, "Edit {0} gambar"],
  convert_to: ["Convert to…", "Konversi ke…"],
  convert_none: ["These files cannot be converted to anything yet.", "File ini belum bisa dikonversi ke format apa pun."],
  convert_lossy_tag: ["some quality lost", "kualitas sedikit turun"],
  warn_lossy: ["Some quality is lost in this conversion.", "Sebagian kualitas hilang dalam konversi ini."],
  warn_no_gain: ["Quality won’t improve; the file only gets bigger.", "Kualitas tidak akan membaik; file hanya jadi lebih besar."],
  warn_transparency: ["Transparent areas become white.", "Area transparan menjadi putih."],
  warn_animation: ["Only the first frame is kept.", "Hanya frame pertama yang disimpan."],
  compress_title: [{ one: "Compress {0} image", other: "Compress {0} images" }, "Kompres {0} gambar"],
  compress_original: ["Now: {0}", "Sekarang: {0}"],
  compress_high: ["High", "Tinggi"],
  compress_high_hint: ["Small saving, no visible loss", "Hemat sedikit, tanpa penurunan yang terlihat"],
  compress_medium: ["Medium", "Sedang"],
  compress_medium_hint: ["Good balance for sharing", "Seimbang untuk dibagikan"],
  compress_low: ["Low", "Rendah"],
  compress_low_hint: ["Smallest file that still looks fine", "File terkecil yang masih layak"],
  compress_target: ["Target size", "Target ukuran"],
  compress_target_hint: ["Highest quality that fits a size", "Kualitas tertinggi yang muat dalam ukuran tertentu"],
  compress_custom: ["Custom", "Kustom"],
  compress_custom_hint: ["Set quality and size yourself", "Atur kualitas dan ukuran sendiri"],
  compress_target_input: ["Size per file", "Ukuran per file"],
  compress_unit: ["Unit", "Satuan"],
  compress_target_note: ["Each file is made as good as it can be within this size.", "Setiap file dibuat sebagus mungkin dalam ukuran ini."],
  compress_target_error: ["Enter a size above 0", "Masukkan ukuran di atas 0"],
  compress_quality: ["Quality: {0}", "Kualitas: {0}"],
  compress_side_input: ["Longest side in pixels (empty: keep)", "Sisi terpanjang dalam piksel (kosong: tetap)"],
  compress_colors_input: ["PNG colours, 2–256 (empty: all)", "Warna PNG, 2–256 (kosong: semua)"],
  edit_title: [{ one: "Edit {0} image", other: "Edit {0} images" }, "Edit {0} gambar"],
  edit_none: ["No change", "Tidak diubah"],
  edit_rotate: ["Rotate", "Putar"],
  edit_right: ["90° right", "90° ke kanan"],
  edit_left: ["90° left", "90° ke kiri"],
  edit_flip: ["Flip", "Balik"],
  edit_flip_h: ["Left to right", "Kiri ke kanan"],
  edit_flip_v: ["Top to bottom", "Atas ke bawah"],
  edit_crop: ["Crop around the centre", "Potong dari tengah"],
  edit_percent: ["Size in percent (empty: keep)", "Ukuran dalam persen (kosong: tetap)"],
  edit_one_size: ["Use the longest side or percent, not both", "Pakai sisi terpanjang atau persen, jangan keduanya"],
  edit_nothing: ["Choose at least one change", "Pilih minimal satu perubahan"],
  edit_apply: ["Save copies", "Simpan salinan"],
  error_unreadable: ["not a readable image", "bukan gambar yang bisa dibaca"],
  error_not_an_image: ["not an image FileKit can read", "bukan gambar yang bisa dibaca FileKit"],
  error_too_large: ["the image is too large", "gambarnya terlalu besar"],
  error_no_route: ["cannot be converted to this format", "tidak bisa dikonversi ke format ini"],
  error_compress_unsupported: ["only JPG, PNG and WebP can be compressed", "hanya JPG, PNG, dan WebP yang bisa dikompres"],
  error_not_smaller: ["already as small as it gets", "sudah sekecil mungkin"],
  error_already_under_target: ["already smaller than the target", "sudah lebih kecil dari target"],
  error_target_missed: ["could not reach the target; the smallest result was saved", "target tidak tercapai; hasil terkecil disimpan"],
  compress_estimate: ["≈ {0}", "≈ {0}"],
  compress_keep: ["Keep original", "Simpan file asli"],
  compress_keep_hint: ["Off: the original goes to the trash and the result takes its name.", "Mati: file asli dipindah ke Sampah dan hasilnya memakai namanya."],
  strip_metadata: ["Remove metadata", "Hapus metadata"],
  strip_metadata_hint: ["Location, camera details and comments", "Lokasi, detail kamera, dan komentar"],
  images_pick: ["Select images here, then choose “{0}” in the bar below or with the right mouse button.", "Pilih gambar di sini, lalu pilih “{0}” di bilah bawah atau lewat klik kanan."],

  settings: ["Settings", "Pengaturan"],
  language: ["Language", "Bahasa"],
  theme: ["Theme", "Tema"],
  follow_system: ["Follow system", "Ikuti sistem"],
  light: ["Light", "Terang"],
  dark: ["Dark", "Gelap"],
  about: ["About", "Tentang"],
  version: ["Version {0}", "Versi {0}"],
  offline: ["Works offline. Your files never leave this computer.", "Bekerja offline. File kamu tidak pernah keluar dari komputer ini."],
  shortcuts: ["Shortcuts", "Pintasan"],
};

const systemLang = () => (/^(id|in)\b/i.test(navigator.language) ? "id" : "en");

export const langChoice = () => localStorage.getItem("lang") ?? "system";
export const lang = () => (langChoice() === "system" ? systemLang() : langChoice());

/** The text for `key`; {0}, {1} … are replaced. The first value picks the plural form. */
export function t(key, ...values) {
  const [en, id] = TEXT[key];
  let text = lang() === "id" ? id : en;
  if (typeof text !== "string") text = values[0] === 1 ? text.one : text.other;
  return text.replace(/\{(\d)\}/g, (_, i) => values[i]);
}

export const has = (key) => key in TEXT;

export function formatSize(bytes) {
  const units = ["B", "KB", "MB", "GB", "TB"];
  let i = 0;
  while (bytes >= 1024 && i < units.length - 1) {
    bytes /= 1024;
    i++;
  }
  return `${new Intl.NumberFormat(lang(), { maximumFractionDigits: i ? 1 : 0, minimumFractionDigits: i ? 1 : 0 }).format(bytes)} ${units[i]}`;
}

export const formatTime = (ms) =>
  new Intl.DateTimeFormat(lang(), { dateStyle: "medium", timeStyle: "short" }).format(ms);

/** A sentence part for an error { code, detail } from the Rust side. */
export function errorText(e) {
  if (e?.code && has(`error_${e.code}`)) return t(`error_${e.code}`, e.detail);
  return t("error_failed", e?.detail || e?.code || String(e));
}
