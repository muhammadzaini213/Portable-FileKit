// Convert and edit images: the dialogs that start a job for the selected files.
import { invoke } from "@tauri-apps/api/core";
import { compressTools } from "./compress.js";
import { number, pick, radio, sheet, start, toggle } from "./forms.js";
import { t } from "./i18n.js";
import { fitting, isImage } from "./kinds.js";
import { el, toast, toastError } from "./ui.js";

/** The tools for the images among `files`, as menu items. */
export function imageTools(files) {
  const [images, note] = fitting(files, isImage, "images");
  if (!images.length) return [];
  return [
    ["tool_convert", t("tool_convert"), () => convertDialog(images, note)],
    ...compressTools(files),
    ["tool_image", t("tool_images"), () => editDialog(images, note)],
  ];
}

// --- Convert --------------------------------------------------------------------

/** targets: [{ id, name, lossy, warnings }], sorted by the Rust side. */
async function convertDialog(files, note) {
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
    note,
    body: [list, notes],
    yes: t("tool_convert"),
    submit: (form) => { start("convert_images", { sources: paths, to: form.get("to") }); },
  });
  showNotes(first);
}

// --- Edit -----------------------------------------------------------------------

const ASPECTS = ["1:1", "4:3", "3:4", "3:2", "2:3", "16:9", "9:16"];

function editDialog(files, note) {
  sheet({
    title: t("edit_title", files.length),
    note,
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
