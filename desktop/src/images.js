// Convert, compress and edit images: the dialogs that start a job for the selected files.
import { invoke } from "@tauri-apps/api/core";
import { formatSize, t } from "./i18n.js";
import { button, el, toast, toastError } from "./ui.js";

const IMAGE = /\.(jpe?g|png|webp|gif|bmp|tiff?|ico|svg)$/i;
const COMPRESSIBLE = /\.(jpe?g|png|webp)$/i;

/** The tools that fit all of `files`, as menu items. */
export function imageTools(files) {
  const all = (pattern) => files.length > 0 && files.every((f) => !f.is_dir && pattern.test(f.name));
  return [
    all(IMAGE) && ["tool_convert", t("tool_convert"), () => convertDialog(files)],
    all(COMPRESSIBLE) && ["tool_compress", t("tool_compress"), () => compressDialog(files)],
    all(IMAGE) && ["tool_image", t("tool_images"), () => editDialog(files)],
  ].filter(Boolean);
}

const start = (command, args) => invoke(command, args).catch(toastError);

/** A dialog with a form. `submit` returns a problem to show, or nothing to close it. */
function sheet({ title, body, yes, submit }) {
  const problem = el("p", { class: "problem", role: "alert" });
  const form = el("form", {}, el("h2", {}, title), body, problem,
    el("div", { class: "actions" }, button(t("cancel"), () => dialog.close()), el("button", { class: "btn primary" }, yes)));
  const dialog = el("dialog", { class: "dialog sheet" }, form);
  form.addEventListener("submit", (event) => {
    event.preventDefault();
    const wrong = submit(new FormData(form));
    if (wrong) problem.textContent = wrong;
    else dialog.close();
  });
  dialog.addEventListener("close", () => dialog.remove());
  document.body.append(dialog);
  dialog.showModal();
  return dialog;
}

const radio = (name, value, label, hint, checked = false) =>
  el("label", { class: "option" }, el("input", { type: "radio", name, value, checked }),
    el("span", {}, label, hint && el("span", { class: "note" }, hint)));

const toggle = (name, label, hint) =>
  el("label", { class: "option" }, el("input", { type: "checkbox", name, checked: true }),
    el("span", {}, label, el("span", { class: "note" }, hint)));

const number = (name, label, props = {}) =>
  el("label", { class: "field" }, label, el("input", { class: "input", type: "number", name, min: "1", step: "1", ...props }));

const pick = (name, label, options) =>
  el("label", { class: "field" }, label,
    el("select", { class: "input", name }, options.map(([value, text]) => el("option", { value }, text))));

// --- Convert --------------------------------------------------------------------

/** targets: [{ id, name, lossy, warnings }], sorted by the Rust side. */
async function convertDialog(files) {
  const paths = files.map((f) => f.path);
  let targets;
  try {
    targets = await invoke("convert_targets", { paths });
  } catch (e) {
    return toastError(e);
  }
  if (!targets.length) return toast(t("convert_none"));
  const notes = el("ul", { class: "warnings" });
  const showNotes = (id) => {
    const target = targets.find((x) => x.id === id);
    notes.replaceChildren(...target.warnings.map((w) => el("li", {}, t(`warn_${w}`))));
  };
  // The most useful formats first, instead of the first in the alphabet.
  const first = ["jpg", "png", "webp"].find((id) => targets.some((x) => x.id === id)) ?? targets[0].id;
  const list = el("div", { class: "options grid-options", onchange: (e) => showNotes(e.target.value) },
    targets.map((target) => radio("to", target.id, target.name, target.lossy && t("convert_lossy_tag"), target.id === first)));
  sheet({
    title: t("convert_to"),
    body: [list, notes],
    yes: t("tool_convert"),
    submit: (form) => { start("convert_images", { sources: paths, to: form.get("to") }); },
  });
  showNotes(first);
}

// --- Compress -------------------------------------------------------------------

function compressDialog(files) {
  const total = files.reduce((sum, f) => sum + f.size, 0);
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
    el("p", { class: "note" }, t("compress_original", formatSize(total))),
    el("div", { class: "options", onchange: (e) => {
      if (e.target.name !== "level") return;
      target.hidden = e.target.value !== "target";
      custom.hidden = e.target.value !== "custom";
    } }, levels.map(option)),
    target, custom,
    el("div", { class: "options" },
      toggle("strip", t("strip_metadata"), t("strip_metadata_hint")),
      toggle("keep", t("compress_keep"), t("compress_keep_hint"))),
  ];
  invoke("estimate_images", { paths: files.map((f) => f.path) })
    .then((found) => found?.forEach((bytes, i) => (sizes[levels[i]].textContent = t("compress_estimate", formatSize(bytes)))))
    .catch(() => {}); // the sizes are only a hint
  sheet({
    title: t("compress_title", files.length),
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

// --- Edit -----------------------------------------------------------------------

const ASPECTS = ["1:1", "4:3", "3:4", "3:2", "2:3", "16:9", "9:16"];

function editDialog(files) {
  sheet({
    title: t("edit_title", files.length),
    body: el("div", { class: "fields" },
      pick("rotate", t("edit_rotate"), [["0", t("edit_none")], ["90", t("edit_right")], ["270", t("edit_left")], ["180", "180°"]]),
      pick("flip", t("edit_flip"), [["", t("edit_none")], ["h", t("edit_flip_h")], ["v", t("edit_flip_v")]]),
      pick("aspect", t("edit_crop"), [["", t("edit_none")], ...ASPECTS.map((a) => [a, a])]),
      number("side", t("compress_side_input")),
      number("percent", t("edit_percent"), { max: "400" }),
      toggle("strip", t("strip_metadata"), t("strip_metadata_hint"))),
    yes: t("edit_apply"),
    submit: (form) => {
      const aspect = form.get("aspect");
      const [side, percent] = [Number(form.get("side")), Number(form.get("percent"))];
      if (side && percent) return t("edit_one_size");
      const edit = {
        rotate: Number(form.get("rotate")),
        flipH: form.get("flip") === "h",
        flipV: form.get("flip") === "v",
        aspect: aspect ? aspect.split(":").map(Number) : null,
        longestSide: side,
        percent,
      };
      const same = !edit.rotate && !edit.flipH && !edit.flipV && !aspect && !side && (!percent || percent === 100);
      if (same) return t("edit_nothing");
      start("edit_images", { sources: files.map((f) => f.path), edit, keepMetadata: !form.get("strip") });
    },
  });
}
