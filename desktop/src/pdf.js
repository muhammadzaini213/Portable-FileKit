// The PDF dialogs: PDF to images, merge, split, change pages, compress, passwords, page numbers,
// watermarks of text or a picture, redaction and a signature.
import { invoke } from "@tauri-apps/api/core";
import { compressTools } from "./compress.js";
import { distinctNames, number, orderList, passwords, pick, radio, sheet, start, toggle } from "./forms.js";
import { errorText, t } from "./i18n.js";
import { fitting, isImage, isPdf } from "./kinds.js";
import { redactDialog, signDialog } from "./redact.js";
import { sheetsDialog } from "./sheets.js";
import { el, iconButton, toastError } from "./ui.js";

const PREVIEW_SIDE = 200;

/** The tools for the PDFs among `files`, and Images to PDF for the images, as menu items. */
export function pdfTools(files) {
  const [images, notImages] = fitting(files, isImage, "images");
  const [pdfs, note] = fitting(files, isPdf, "pdfs");
  const tools = images.length ? [["tool_pdf", t("tool_images_to_pdf"), () => sheetsDialog(images, notImages)]] : [];
  if (!pdfs.length) return tools;
  return [
    ...tools,
    pdfs.length > 1 && ["tool_merge", t("tool_merge_pdf"), () => mergeDialog(pdfs, note)],
    pdfs.length === 1 && ["tool_split", t("tool_split_pdf"), () => splitDialog(pdfs[0], note)],
    pdfs.length === 1 && ["tool_pdf", t("tool_pdf_pages"), () => pagesDialog(pdfs[0], note)],
    ["tool_image", t("tool_pdf_to_images"), () => toImagesDialog(pdfs, note)],
    ...compressTools(files),
    ["tool_lock", t("tool_protect_pdf"), () => protectDialog(pdfs, note)],
    ["tool_unlock", t("tool_unlock_pdf"), () => unlockDialog(pdfs, note)],
    ["tool_number", t("tool_number_pdf"), () => numbersDialog(pdfs, note)],
    ["tool_watermark", t("tool_watermark_pdf"), () => watermarkDialog(pdfs, images.length ? null : note, images[0])],
    ["tool_redact", t("tool_redact_pdf"), () => redactDialog(pdfs, note)],
    ["tool_sign", t("tool_sign_pdf"), () => signDialog(pdfs, note)],
  ].filter(Boolean);
}

const paths = (files) => files.map((f) => f.path);

function toImagesDialog(files, note) {
  sheet({
    title: t("pdf_to_images_title", files.length),
    note,
    body: [
      el("p", { class: "note" }, t("pdf_dpi_note")),
      el("div", { class: "options" }, [72, 150, 300].map((dpi) => radio("dpi", dpi, `${dpi} dpi`, t(`pdf_dpi_${dpi}`), dpi === 150))),
      el("div", { class: "fields" }, pick("format", t("pdf_format"), [["png", "PNG"], ["jpg", "JPG"], ["webp", "WebP"]])),
    ],
    yes: t("tool_convert"),
    submit: (form) => { start("pdf_to_images", { sources: paths(files), dpi: Number(form.get("dpi")), format: form.get("format") }); },
  });
}

function mergeDialog(files, note) {
  const nameOf = distinctNames(files);
  const order = orderList(files, { row: (file) => el("span", { class: "name", title: file.path }, nameOf(file)) });
  sheet({
    title: t("pdf_merge_title", files.length),
    note,
    body: [el("p", { class: "note" }, t("pdf_merge_note")), order.list],
    yes: t("pdf_merge"),
    submit: () => { start("merge_pdf", { sources: paths(order.items()) }); },
  });
}

/** Opens the PDF for a dialog; the number of pages, or nothing after telling the user why not. */
const openPdf = (file) => invoke("pdf_open", { path: file.path }).catch(toastError);

async function splitDialog(file, note) {
  const count = await openPdf(file);
  if (!count) return;
  const every = el("div", { class: "fields", hidden: true }, number("every", t("pdf_split_n"), { value: Math.min(2, count), max: count, disabled: true }));
  const range = el("div", { class: "fields", hidden: true },
    el("label", { class: "field" }, t("pdf_split_range"), el("input", { class: "input", name: "range", disabled: true, spellcheck: "false", autocomplete: "off" })));
  // A hidden field with a wrong value would silently stop the form.
  const show = (fields, on) => {
    fields.hidden = !on;
    fields.querySelector("input").disabled = !on;
  };
  const dialog = sheet({
    title: t("tool_split_pdf"),
    note,
    body: [
      el("p", { class: "note" }, `${file.name} · ${t("pdf_page_count", count)}`),
      el("div", { class: "options", onchange: (e) => {
        show(every, e.target.value === "every");
        show(range, e.target.value === "extract");
      } }, ["each", "every", "extract"].map((id) => radio("mode", id, t(`pdf_split_${id}`), t(`pdf_split_${id}_hint`), id === "each"))),
      every, range,
    ],
    yes: t("pdf_split"),
    submit: async (form) => {
      const source = file.path;
      if (form.get("mode") !== "extract") {
        start("split_pdf", { source, every: form.get("mode") === "each" ? 1 : Number(form.get("every")) });
        return;
      }
      try {
        await invoke("extract_pdf", { source, pages: form.get("range"), count });
      } catch (e) {
        return errorText(e);
      }
    },
  });
  dialog.addEventListener("close", () => invoke("pdf_close"));
}

async function pagesDialog(file, note) {
  const count = await openPdf(file);
  if (!count) return;
  const pages = Array.from({ length: count }, (_, page) => ({ page, rotation: 0 }));
  const images = new Map();
  const row = (item) => {
    const image = el("img", { alt: "" });
    const label = el("span", { class: "name" }, t("pdf_page_n", item.page + 1));
    images.set(image, item.page);
    const rotate = iconButton("rotate", t("pdf_rotate"), () => {
      item.rotation = (item.rotation + 90) % 360;
      image.style.rotate = `${item.rotation}deg`;
      label.textContent = t("pdf_page_n", item.page + 1) + (item.rotation ? ` · ${item.rotation}°` : "");
    });
    return [el("span", { class: "page-preview" }, image), label, rotate];
  };
  const order = orderList(pages, { row, removable: true });
  const dialog = sheet({
    title: t("pdf_edit_title", count),
    note,
    body: [el("p", { class: "note" }, t("pdf_edit_note")), order.list],
    yes: t("pdf_save_copy"),
    submit: () => {
      const left = order.items();
      if (!left.length) return t("pdf_keep_page");
      if (left.length === count && left.every((p, i) => p.page === i && !p.rotation)) return t("edit_nothing");
      start("edit_pdf", { source: file.path, pages: left });
    },
  });

  // Pages are drawn one after the other, and only once they come into view.
  let queue = Promise.resolve();
  const observer = new IntersectionObserver((entries) => {
    for (const { target } of entries.filter((e) => e.isIntersecting)) {
      observer.unobserve(target);
      queue = queue.then(async () => {
        if (!target.isConnected) return;
        target.src = await invoke("pdf_page", { path: file.path, page: images.get(target), side: PREVIEW_SIDE });
      }).catch(() => {}); // a page that cannot be drawn can still be moved
    }
  }, { root: order.list, rootMargin: "200px" });
  images.forEach((_, image) => observer.observe(image));
  dialog.addEventListener("close", () => {
    observer.disconnect();
    invoke("pdf_close");
  });
}

function protectDialog(files, note) {
  const { fields: [open, owner], show } = passwords({ open: t("pdf_password_open"), owner: t("pdf_password_owner") });
  const lift = el("div", { class: "fields", hidden: true }, owner, el("p", { class: "note" }, t("pdf_password_owner_note")));
  const limits = el("div", { class: "options" }, ["print", "copy", "edit"].map((id) => toggle(id, t(`pdf_allow_${id}`))));
  limits.addEventListener("change", () => (lift.hidden = !limits.querySelector("input:not(:checked)")));
  sheet({
    title: t("pdf_protect_title", files.length),
    note,
    body: [
      el("div", { class: "fields" }, open),
      el("h3", { class: "label" }, t("pdf_password_allow")), limits, lift, show,
      el("p", { class: "note" }, t("pdf_password_note")),
    ],
    yes: t("pdf_protect"),
    submit: (form) => {
      const password = form.get("open");
      const allow = { print: !!form.get("print"), copy: !!form.get("copy"), edit: !!form.get("edit") };
      const master = lift.hidden ? "" : form.get("owner");
      if (!password && lift.hidden) return t("pdf_password_needed");
      // The same password for both would lift the limits for everyone.
      if (master && master === password) return t("pdf_password_same");
      start("protect_pdf", { sources: paths(files), open: password, owner: master, allow });
    },
  });
}

function unlockDialog(files, note) {
  const { fields, show } = passwords({ password: t("pdf_password_current") });
  sheet({
    title: t("pdf_unlock_title", files.length),
    note,
    body: [el("div", { class: "fields" }, fields), show, el("p", { class: "note" }, t("pdf_unlock_note"))],
    yes: t("pdf_unlock"),
    submit: (form) => {
      if (!form.get("password")) return t("pdf_password_needed");
      start("unlock_pdf", { sources: paths(files), password: form.get("password") });
    },
  });
}

const POINTS_PER_MM = 72 / 25.4;
const POSITIONS = ["top-left", "top-centre", "top-right", "bottom-left", "bottom-centre", "bottom-right"];
/** What a page number looks like: {n} is the number and {total} the last one. */
const FORMATS = { n: () => "{n}", of: () => "{n} / {total}", page: () => t("stamp_page_template") };
/** The colours of a watermark, the same as on Android. */
export const COLOURS = { grey: [128, 128, 128], red: [211, 47, 47], blue: [30, 90, 168], green: [46, 125, 50], black: [0, 0, 0] };

/** A whole number from a field, or nothing if it is not one between `min` and `max`. */
function whole(form, name, min, max) {
  const value = Number(form.get(name));
  return Number.isInteger(value) && value >= min && value <= max ? value : null;
}

function numbersDialog(files, note) {
  const select = (name, options, value) => {
    const field = pick(name, t(`stamp_${name}`), options);
    field.querySelector("select").value = value;
    return field;
  };
  const dialog = sheet({
    title: t("stamp_numbers_title", files.length),
    note,
    body: [
      el("div", { class: "fields" },
        select("position", POSITIONS.map((id) => [id, t(`stamp_${id.replace("-", "_")}`)]), "bottom-centre"),
        select("format", Object.keys(FORMATS).map((id) => [id, t(`stamp_format_${id}`)]), "n"),
        number("start", t("stamp_start"), { value: 1, min: 0, max: 99999, required: true }),
        number("size", t("stamp_size"), { value: 11, min: 6, max: 72, required: true }),
        number("margin", t("stamp_margin"), { value: 10, min: 0, max: 100, required: true })),
      el("div", { class: "options" }, toggle("skipFirst", t("stamp_skip_first"), t("stamp_skip_first_hint"), false)),
      el("p", { class: "note" }, t("stamp_note")),
    ],
    yes: t("stamp_numbers_go"),
    submit: (form) => {
      const [vertical, horizontal] = form.get("position").split("-");
      const first = whole(form, "start", 0, 99999);
      const size = whole(form, "size", 6, 72);
      const margin = whole(form, "margin", 0, 100);
      if (first === null || size === null || margin === null) return t("stamp_bad_number");
      const numbers = {
        vertical, horizontal, start: first, size, margin: margin * POINTS_PER_MM,
        format: FORMATS[form.get("format")](), skipFirst: !!form.get("skipFirst"),
      };
      start("number_pdf", { sources: paths(files), numbers });
    },
  });
  // The first field is a list, which Return would open: the button takes it.
  dialog.querySelector(".actions .primary").focus();
}

/** A watermark of text, or of `picture` (an image file that was chosen with the PDFs). */
function watermarkDialog(files, note, picture) {
  const text = el("input", { class: "input", name: "text", value: t("stamp_text_default"), spellcheck: "false", autocomplete: "off", maxlength: 200 });
  const pages = el("input", { class: "input", name: "pages", placeholder: t("stamp_pages_all"), spellcheck: "false", autocomplete: "off" });
  const colour = pick("colour", t("stamp_colour"), Object.keys(COLOURS).map((id) => [id, t(`stamp_colour_${id}`)]));
  // Only the fields of the chosen kind are sent, and checked.
  const ofText = el("div", { class: "fields" },
    el("label", { class: "field" }, t("stamp_text"), text),
    number("size", t("stamp_size"), { value: 60, min: 6, max: 300, required: true }), colour);
  const ofPicture = el("div", { class: "fields", hidden: true },
    number("width", t("stamp_picture_width"), { value: 50, min: 5, max: 100, step: 5, required: true, disabled: true }));
  const kind = picture && pick("kind", t("stamp_kind"), [["text", t("stamp_kind_text")], ["picture", t("stamp_kind_picture", picture.name)]]);
  kind?.querySelector("select").addEventListener("change", (e) => {
    const isPicture = e.target.value === "picture";
    for (const [fields, on] of [[ofText, !isPicture], [ofPicture, isPicture]]) {
      fields.hidden = !on;
      fields.querySelectorAll("input, select").forEach((input) => (input.disabled = !on));
    }
    noteText.textContent = t(isPicture ? "stamp_picture_note" : "stamp_watermark_note");
  });
  const noteText = el("p", { class: "note" }, t("stamp_watermark_note"));
  const dialog = sheet({
    title: t("stamp_watermark_title", files.length),
    note,
    body: [
      kind && el("div", { class: "fields" }, kind),
      ofText, ofPicture,
      el("div", { class: "fields" },
        number("opacity", t("stamp_opacity"), { value: 30, min: 5, max: 100, step: 5, required: true }),
        pick("angle", t("stamp_angle"), [["45", t("stamp_angle_diagonal")], ["0", t("stamp_angle_flat")]]),
        el("label", { class: "field" }, t("stamp_pages"), pages)),
      noteText,
    ],
    yes: t("stamp_watermark_go"),
    submit: async (form) => {
      if (form.get("kind") === "picture") {
        const width = whole(form, "width", 5, 100);
        const opacity = whole(form, "opacity", 5, 100);
        if (width === null || opacity === null) return t("stamp_bad_number");
        const options = { width: width / 100, opacity: opacity / 100, angle: Number(form.get("angle")), pages: form.get("pages").trim() };
        try {
          await invoke("picture_watermark_pdf", { sources: paths(files), image: picture.path, picture: options });
        } catch (e) {
          return errorText(e);
        }
        return;
      }
      const words = form.get("text").trim();
      if (!words) return t("stamp_text_needed");
      const size = whole(form, "size", 6, 300);
      const opacity = whole(form, "opacity", 5, 100);
      if (size === null || opacity === null) return t("stamp_bad_number");
      const watermark = {
        text: words, size, opacity: opacity / 100, angle: Number(form.get("angle")),
        color: COLOURS[form.get("colour")], pages: form.get("pages").trim(),
      };
      try {
        await invoke("watermark_pdf", { sources: paths(files), watermark });
      } catch (e) {
        return errorText(e);
      }
    },
  });
  if (picture) {
    // A picture chosen together with the PDFs is most likely what should go on them.
    const select = kind.querySelector("select");
    select.value = "picture";
    select.dispatchEvent(new Event("change"));
    dialog.querySelector(".actions .primary").focus();
    return dialog;
  }
  text.focus();
  text.select();
  return dialog;
}
