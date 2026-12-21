// Compress: one tool for images, PDFs, audio and video. A selection of only images or only PDFs
// gets the dialog with their own options; anything else shares one level.
import { invoke } from "@tauri-apps/api/core";
import { number, pick, radio, sheet, start, toggle } from "./forms.js";
import { formatSize, t } from "./i18n.js";
import { fitting, isAudio, isCompressible, isCompressibleImage, isPdf, isVideo } from "./kinds.js";
import { el } from "./ui.js";

/** The tool, as a menu item, if it fits at least one of `files`. */
export function compressTools(files) {
  const [mine, note] = fitting(files, isCompressible, "compress");
  if (!mine.length) return [];
  const dialog = mine.every(isCompressibleImage) ? imagesDialog : mine.every(isPdf) ? pdfsDialog : mixedDialog;
  return [["tool_compress", t("tool_compress"), () => dialog(mine, note)]];
}

const paths = (files) => files.map((f) => f.path);
const now = (files) => el("p", { class: "note" }, t("compress_original", formatSize(files.reduce((sum, f) => sum + f.size, 0))));
const switches = (stripHint) => el("div", { class: "options" },
  stripHint && toggle("strip", t("strip_metadata"), stripHint),
  toggle("keep", t("compress_keep"), t("compress_keep_hint")));

function mixedDialog(files, note) {
  const count = (kind, is) => {
    const n = files.filter(is).length;
    return n > 0 && t(`folders_${kind}`, n);
  };
  const documents = [count("images", isCompressibleImage), count("pdfs", isPdf)].filter(Boolean);
  const media = [count("audio", isAudio), count("videos", isVideo)].filter(Boolean);
  sheet({
    title: t("job_compress", files.length),
    note,
    body: [
      el("p", { class: "note" }, [...documents, ...media].join(" · ")),
      now(files),
      el("div", { class: "options" },
        ["high", "medium", "low"].map((id) => radio("level", id, t(`compress_${id}`), t(`compress_${id}_hint`), id === "medium"))),
      media.length > 0 && el("p", { class: "note" }, t("compress_media_note")),
      switches(documents.length > 0 && t("compress_strip_hint")),
    ],
    yes: t("tool_compress"),
    submit: (form) => {
      start("compress_files", {
        sources: paths(files), level: form.get("level"),
        keepMetadata: documents.length > 0 && !form.get("strip"), keepOriginal: !!form.get("keep"),
      });
    },
  });
}

function imagesDialog(files, note) {
  const target = el("div", { class: "fields", hidden: true },
    number("size", t("compress_target_input"), { value: "1", step: "any", min: "0" }),
    pick("unit", t("compress_unit"), [["1048576", "MB"], ["1024", "KB"]]),
    el("p", { class: "note" }, t("compress_target_note")));
  const quality = el("input", { type: "range", name: "quality", min: "1", max: "100", value: "75" });
  const label = el("span", {}, t("compress_quality", 75));
  quality.addEventListener("input", () => (label.textContent = t("compress_quality", quality.value)));
  const custom = el("div", { class: "fields", hidden: true },
    el("label", { class: "field" }, label, quality),
    number("side", t("compress_side_input")),
    number("colors", t("compress_colors_input"), { min: "2", max: "256" }));
  const levels = ["high", "medium", "low", "target", "custom"];
  const sizes = Object.fromEntries(levels.map((id) => [id, el("span", { class: "meta" })]));
  const option = (id) => {
    const label = radio("level", id, t(`compress_${id}`), t(`compress_${id}_hint`), id === "medium");
    label.append(sizes[id]);
    return label;
  };
  const body = [
    now(files),
    el("div", { class: "options", onchange: (e) => {
      if (e.target.name !== "level") return;
      target.hidden = e.target.value !== "target";
      custom.hidden = e.target.value !== "custom";
    } }, levels.map(option)),
    target, custom,
    switches(t("strip_metadata_hint")),
  ];
  invoke("estimate_images", { paths: files.map((f) => f.path) })
    .then((found) => found?.forEach((bytes, i) => (sizes[levels[i]].textContent = t("compress_estimate", formatSize(bytes)))))
    .catch(() => {}); // the sizes are only a hint
  sheet({
    title: t("compress_title", files.length),
    note,
    body,
    yes: t("tool_compress"),
    submit: (form) => {
      const level = form.get("level");
      let how = { level };
      if (level === "target") {
        const bytes = Math.round(Number(form.get("size")) * Number(form.get("unit")));
        if (!(bytes > 0)) return t("compress_target_error");
        how = { target: bytes };
      } else if (level === "custom") {
        how = { custom: { quality: Number(form.get("quality")), longestSide: Number(form.get("side")), colors: Number(form.get("colors")) } };
      }
      start("compress_images", { sources: files.map((f) => f.path), how, keepMetadata: !form.get("strip"), keepOriginal: !!form.get("keep") });
    },
  });
}

function pdfsDialog(files, note) {
  const grey = el("div", { class: "options", hidden: true }, toggle("grey", t("pdf_greyscale"), null, false));
  sheet({
    title: t("pdf_compress_title", files.length),
    note,
    body: [
      now(files),
      el("p", { class: "note" }, t("pdf_compress_note")),
      el("div", { class: "options", onchange: (e) => (grey.hidden = e.target.value !== "low") },
        ["high", "medium", "low"].map((id) => radio("level", id, t(`compress_${id}`), t(`pdf_compress_${id}`), id === "medium"))),
      grey,
      switches(t("pdf_strip_hint")),
    ],
    yes: t("tool_compress"),
    submit: (form) => {
      const level = form.get("level");
      start("compress_pdf", {
        sources: paths(files), level, greyscale: level === "low" && !!form.get("grey"),
        keepMetadata: !form.get("strip"), keepOriginal: !!form.get("keep"),
      });
    },
  });
}
