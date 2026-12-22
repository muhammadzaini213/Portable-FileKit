// OCR: scanned PDFs and pictures to searchable PDFs, with the tesseract inside FileKit.
import { invoke } from "@tauri-apps/api/core";
import { radio, sheet, start, toggle } from "./forms.js";
import { t } from "./i18n.js";
import { fitting, isImage, isPdf } from "./kinds.js";
import { el } from "./ui.js";

const isScannable = (file) => isPdf(file) || isImage(file);
const LANGUAGE = "filekit.ocr.language";
const TEXT = "filekit.ocr.text";

/** The tool for the PDFs and pictures among `files`, as a menu item. */
export function ocrTools(files) {
  const [mine, note] = fitting(files, isScannable, "ocr");
  return mine.length ? [["tool_ocr", t("tool_ocr"), () => ocrDialog(mine, note)]] : [];
}

function ocrDialog(files, note) {
  const language = localStorage.getItem(LANGUAGE) || "both";
  sheet({
    title: t("ocr_title", files.length),
    note,
    body: [
      el("p", { class: "note" }, t("ocr_note")),
      el("h3", { class: "label" }, t("ocr_language")),
      el("div", { class: "options" }, ["english", "indonesian", "both"].map((code) =>
        radio("language", code, t(`ocr_${code}`), null, code === language))),
      el("div", { class: "options" }, toggle("text", t("ocr_txt"), t("ocr_txt_note"), localStorage.getItem(TEXT) === "1")),
    ],
    yes: t("ocr_start"),
    submit: async (form) => {
      if (!(await invoke("ocr_available"))) return t("error_ocr_engine");
      const choice = { language: form.get("language"), text: form.get("text") === "on" };
      localStorage.setItem(LANGUAGE, choice.language);
      localStorage.setItem(TEXT, choice.text ? "1" : "0");
      start("ocr_files", { sources: files.map((f) => f.path), ...choice });
    },
  });
}
