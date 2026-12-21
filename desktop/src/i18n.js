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
