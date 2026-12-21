// Tools for everything inside the selected folders: counts the files, then offers the tools that
// fit each kind, with the number of files they will use.
import { invoke } from "@tauri-apps/api/core";
import { archiveTools, isArchive } from "./archives.js";
import { sheet, toggle } from "./forms.js";
import { icon } from "./icons.js";
import { errorText, t } from "./i18n.js";
import { COMPRESSIBLE, IMAGE, imageTools } from "./images.js";
import { AUDIO, VIDEO, mediaTools } from "./media.js";
import { isCleanable, metadataTools } from "./metadata.js";
import { OFFICE, officeTools } from "./office.js";
import { PDF, pdfTools } from "./pdf.js";
import { el } from "./ui.js";

const named = (pattern) => (file) => pattern.test(file.name);

/** Every kind, which files belong to it, and its tools. A file may fit two rows, such as a photo
 * that can be edited and also compressed. */
const KINDS = [
  ["images", named(IMAGE), (files) => [...imageTools(files), ...pdfTools(files)]],
  // Not every image can be compressed; the row above has the tool if all of them can.
  ["compressible", named(COMPRESSIBLE), (files, all) => (all.filter(named(IMAGE)).length > files.length ? imageTools(files).filter(([id]) => id === "tool_compress") : [])],
  ["pdfs", named(PDF), pdfTools],
  ["audio", named(AUDIO), mediaTools],
  ["videos", named(VIDEO), mediaTools],
  ["office", named(OFFICE), officeTools],
  ["archives", isArchive, (files) => archiveTools(files).filter(([id]) => id !== "tool_archive")],
  ["metadata", isCleanable, metadataTools],
];

export const folderTools = (items) =>
  items.some((f) => f.is_dir) ? [["folder", t("tool_folders"), () => foldersDialog(items)]] : [];

function foldersDialog(items) {
  const about = el("p", { class: "note", role: "status" }, t("folders_reading"));
  const kinds = el("div", { class: "kinds" });
  const dialog = sheet({
    title: t("tool_folders"),
    body: [el("div", { class: "options" }, toggle("subfolders", t("folders_sub"), t("folders_sub_hint"))), about, kinds,
      el("p", { class: "note" }, t("folders_note"))],
  });
  const subfolders = dialog.querySelector("[name=subfolders]");
  let latest = 0;
  const count = async () => {
    const turn = ++latest;
    kinds.replaceChildren();
    about.textContent = t("folders_reading");
    try {
      const found = await invoke("files_inside", { paths: items.map((f) => f.path), subfolders: subfolders.checked });
      if (turn === latest) show(found);
    } catch (e) {
      if (turn === latest) about.textContent = errorText(e);
    }
  };

  function show({ files, links, unreadable, more }) {
    const used = new Set();
    const rows = KINDS.map(([kind, fits, tools]) => {
      const mine = files.filter(fits);
      const list = mine.length ? tools(mine, files) : [];
      if (!list.length) return null;
      mine.forEach((f) => used.add(f.path));
      return el("section", {}, el("h3", { class: "label" }, t(`folders_${kind}`, mine.length)),
        el("div", { class: "chips" }, list.map(([image, label, run]) =>
          el("button", { type: "button", class: "btn", onclick: () => { dialog.close(); run(); } }, icon(image), label))));
    }).filter(Boolean);
    kinds.replaceChildren(...rows);
    const skipped = files.length - used.size;
    about.textContent = [
      files.length ? t("folders_found", files.length) : t("folders_none"),
      skipped && t("folders_skipped", skipped), links && t("folders_links", links),
      unreadable && t("folders_unreadable", unreadable), more && t("folders_more", files.length),
    ].filter(Boolean).join(" · ");
  }

  subfolders.addEventListener("change", count);
  count();
}
