// The PDF dialogs: images to PDF and back, merge, split, change pages, compress, and passwords.
import { invoke } from "@tauri-apps/api/core";
import { number, orderList, passwords, pick, radio, sheet, start, toggle } from "./forms.js";
import { errorText, formatSize, t } from "./i18n.js";
import { el, iconButton, toastError } from "./ui.js";

const IMAGE = /\.(jpe?g|png|webp|gif|bmp|tiff?|ico|svg)$/i;
const PDF = /\.pdf$/i;
const PREVIEW_SIDE = 200;

/** The tools that fit all of `files`, as menu items. */
export function pdfTools(files) {
  const all = (pattern) => files.length > 0 && files.every((f) => !f.is_dir && pattern.test(f.name));
  if (all(IMAGE)) return [["tool_pdf", t("tool_images_to_pdf"), () => fromImagesDialog(files)]];
  if (!all(PDF)) return [];
  return [
    files.length > 1 && ["tool_merge", t("tool_merge_pdf"), () => mergeDialog(files)],
    files.length === 1 && ["tool_split", t("tool_split_pdf"), () => splitDialog(files[0])],
    files.length === 1 && ["tool_pdf", t("tool_pdf_pages"), () => pagesDialog(files[0])],
    ["tool_image", t("tool_pdf_to_images"), () => toImagesDialog(files)],
    ["tool_compress", t("tool_compress"), () => compressDialog(files)],
    ["tool_lock", t("tool_protect_pdf"), () => protectDialog(files)],
    ["tool_unlock", t("tool_unlock_pdf"), () => unlockDialog(files)],
  ].filter(Boolean);
}

const paths = (files) => files.map((f) => f.path);
const fileRow = (file) => el("span", { class: "name", title: file.name }, file.name);

function fromImagesDialog(files) {
  const order = files.length > 1 && orderList(files, { row: fileRow });
  sheet({
    title: t("pdf_images_title", files.length),
    body: [
      el("p", { class: "note" }, t("pdf_images_note")),
      el("div", { class: "options" }, ["a4", "letter", "fit"].map((id) => radio("size", id, t(`pdf_size_${id}`), null, id === "a4"))),
      order && [el("h3", { class: "label" }, t("pdf_order")), order.list],
    ],
    yes: t("pdf_create"),
    submit: (form) => { start("images_to_pdf", { sources: paths(order ? order.items() : files), size: form.get("size") }); },
  });
}

function toImagesDialog(files) {
  sheet({
    title: t("pdf_to_images_title", files.length),
    body: [
      el("p", { class: "note" }, t("pdf_dpi_note")),
      el("div", { class: "options" }, [72, 150, 300].map((dpi) => radio("dpi", dpi, `${dpi} dpi`, t(`pdf_dpi_${dpi}`), dpi === 150))),
      el("div", { class: "fields" }, pick("format", t("pdf_format"), [["png", "PNG"], ["jpg", "JPG"], ["webp", "WebP"]])),
    ],
    yes: t("tool_convert"),
    submit: (form) => { start("pdf_to_images", { sources: paths(files), dpi: Number(form.get("dpi")), format: form.get("format") }); },
  });
}

function mergeDialog(files) {
  const order = orderList(files, { row: fileRow });
  sheet({
    title: t("pdf_merge_title", files.length),
    body: [el("p", { class: "note" }, t("pdf_merge_note")), order.list],
    yes: t("pdf_merge"),
    submit: () => { start("merge_pdf", { sources: paths(order.items()) }); },
  });
}

/** Opens the PDF for a dialog; the number of pages, or nothing after telling the user why not. */
const openPdf = (file) => invoke("pdf_open", { path: file.path }).catch(toastError);

async function splitDialog(file) {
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

async function pagesDialog(file) {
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

function compressDialog(files) {
  const grey = el("div", { class: "options", hidden: true }, toggle("grey", t("pdf_greyscale"), null, false));
  sheet({
    title: t("pdf_compress_title", files.length),
    body: [
      el("p", { class: "note" }, t("compress_original", formatSize(files.reduce((sum, f) => sum + f.size, 0)))),
      el("p", { class: "note" }, t("pdf_compress_note")),
      el("div", { class: "options", onchange: (e) => (grey.hidden = e.target.value !== "low") },
        ["high", "medium", "low"].map((id) => radio("level", id, t(`compress_${id}`), t(`pdf_compress_${id}`), id === "medium"))),
      grey,
      el("div", { class: "options" },
        toggle("strip", t("strip_metadata"), t("pdf_strip_hint")),
        toggle("keep", t("compress_keep"), t("compress_keep_hint"))),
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

function protectDialog(files) {
  const { fields: [open, owner], show } = passwords({ open: t("pdf_password_open"), owner: t("pdf_password_owner") });
  const lift = el("div", { class: "fields", hidden: true }, owner, el("p", { class: "note" }, t("pdf_password_owner_note")));
  const limits = el("div", { class: "options" }, ["print", "copy", "edit"].map((id) => toggle(id, t(`pdf_allow_${id}`))));
  limits.addEventListener("change", () => (lift.hidden = !limits.querySelector("input:not(:checked)")));
  sheet({
    title: t("pdf_protect_title", files.length),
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

function unlockDialog(files) {
  const { fields, show } = passwords({ password: t("pdf_password_current") });
  sheet({
    title: t("pdf_unlock_title", files.length),
    body: [el("div", { class: "fields" }, fields), show, el("p", { class: "note" }, t("pdf_unlock_note"))],
    yes: t("pdf_unlock"),
    submit: (form) => {
      if (!form.get("password")) return t("pdf_password_needed");
      start("unlock_pdf", { sources: paths(files), password: form.get("password") });
    },
  });
}
