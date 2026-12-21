// Shows what files give away about their maker, and makes clean copies.
import { invoke } from "@tauri-apps/api/core";
import { sheet, start } from "./forms.js";
import { errorText, t } from "./i18n.js";
import { el } from "./ui.js";

/** The formats of How::of in metadata.rs. */
const CLEANABLE = /\.(pdf|jpe?g|png|webp|m4a|aac|mp3|ogg|oga|opus|flac|wav|mp4|m4v|mkv|mov|webm|3gp)$/i;
const MAX_SHOWN = 20;

export const isCleanable = (file) => !file.is_dir && CLEANABLE.test(file.name);

/** The tool, as a menu item, if it fits at least one of `files`. */
export function metadataTools(files) {
  return files.some(isCleanable) && files.every((f) => !f.is_dir) ? [["tool_metadata", t("tool_metadata"), () => metadataDialog(files)]] : [];
}

function metadataDialog(files) {
  const list = el("div", { class: "found" }, el("p", { class: "note" }, t("meta_reading")));
  const dialog = sheet({
    title: t("meta_title", files.length),
    body: [list, el("p", { class: "note" }, t("meta_hint"))],
    yes: t("tool_metadata"),
    submit: () => { start("clean_metadata", { sources: files.filter(isCleanable).map((f) => f.path) }); },
  });
  fill(list, files, dialog);
}

/** One file after the other, so that a large selection does not keep the computer busy. */
async function fill(list, files, dialog) {
  const rows = [];
  for (const file of files.slice(0, MAX_SHOWN)) {
    if (!dialog.isConnected) return;
    rows.push(el("section", {}, el("h3", { title: file.name }, file.name), await about(file)));
    list.replaceChildren(...rows);
  }
  if (files.length > MAX_SHOWN) list.append(el("p", { class: "note" }, t("meta_more", files.length - MAX_SHOWN)));
}

async function about(file) {
  if (!isCleanable(file)) return el("p", { class: "note" }, t("meta_unsupported"));
  try {
    const found = await invoke("find_metadata", { path: file.path });
    if (!found.length) return el("p", { class: "note" }, t("meta_nothing"));
    return el("dl", {}, found.map(({ key, value }) => [el("dt", {}, t(`meta_k_${key}`)), el("dd", {}, value || t("meta_there"))]));
  } catch (e) {
    return el("p", { class: "err" }, errorText(e));
  }
}
