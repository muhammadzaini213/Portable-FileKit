// The Images to PDF dialog: how many images go on a sheet, the paper, and a preview of the pages.
// sheet.rs works out where the images go, for the preview as well as for the PDF.
import { invoke } from "@tauri-apps/api/core";
import { distinctNames, number, orderList, pick, sheet, start } from "./forms.js";
import { errorText, t } from "./i18n.js";
import { button, el, iconButton } from "./ui.js";

const PAPERS = ["a4", "f4", "letter", "legal", "a3", "a5", "fit"];
const PER_SHEET = [1, 2, 4, 6, 9, 12];
const MAX_PER_SHEET = 30;
const MAX_COLUMNS = 10;
const THUMBNAIL = 240;
/** Millimetres around and between the images: none for a full page, some for a sheet of images. */
const MARGINS = { one: 0, more: 10 };
const GAP = 5;

const stem = (name) => name.replace(/\.[^.]+$/, "");

export async function sheetsDialog(files, note) {
  const sizes = await invoke("image_sizes", { paths: files.map((f) => f.path) });
  // One that cannot be read stays in the list; the job names it.
  const images = files.map((file, i) => ({ file, size: sizes[i] ?? [1, 1], turns: 0 }));
  const upright = (items) => items.map(({ size: [w, h], turns }) => (turns % 2 ? [h, w] : [w, h]));
  const thumbnails = lazyThumbnails();

  // --- Images -------------------------------------------------------------------
  const nameOf = distinctNames(files);
  const row = (image) => {
    const picture = el("img", { alt: "" });
    thumbnails.show(picture, image);
    const rotate = iconButton("rotate", t("pdf_rotate"), () => {
      image.turns = (image.turns + 1) % 4;
      thumbnails.show(picture, image);
      refresh();
    });
    return [el("span", { class: "image-preview" }, picture), el("span", { class: "name", title: image.file.path }, nameOf(image.file)), rotate];
  };
  const order = orderList(images, { row, removable: true, changed: () => refresh() });
  const byName = new Intl.Collator(undefined, { numeric: true, sensitivity: "base" });
  const sorting = files.length > 1 && el("span", { class: "chips" },
    button(t("sheet_sort"), () => order.arrange((items) => items.sort((a, b) => byName.compare(nameOf(a.file), nameOf(b.file))))),
    button(t("sheet_reverse"), () => order.arrange((items) => items.reverse())));

  // --- Settings -----------------------------------------------------------------
  const perSheet = number("perSheet", t("sheet_per_sheet"), { max: MAX_PER_SHEET, value: 1, required: true });
  const count = perSheet.querySelector("input");
  const chips = PER_SHEET.map((n) => button(String(n), () => {
    count.value = n;
    countChanged();
    refresh();
  }));
  const paper = pick("paper", t("pdf_page_size"), PAPERS.map((id) => [id, t(`pdf_size_${id}`)]));
  const columns = pick("columns", t("sheet_layout"), [["0", t("sheet_auto")]]);
  const orientation = pick("orientation", t("sheet_orientation"), ["auto", "portrait", "landscape"].map((id) => [id, t(`sheet_${id}`)]));
  const fill = pick("fill", t("sheet_fit"), [["", t("sheet_fit_whole")], ["1", t("sheet_fit_fill")]]);
  const quality = pick("quality", t("sheet_quality"), ["original", "high", "medium", "low"].map((id) => [id, t(`sheet_quality_${id}`)]));
  const margin = number("margin", t("sheet_margin"), { min: 0, max: 50, value: MARGINS.one, required: true });
  const gap = number("gap", t("sheet_gap"), { min: 0, max: 40, value: GAP, required: true });
  const name = el("label", { class: "field" }, t("sheet_name"),
    el("input", { class: "input", name: "name", spellcheck: "false", autocomplete: "off", value: stem(files[0].name) + (files.length > 1 ? " (images)" : "") }));
  const control = (label) => label.querySelector("input, select");
  let ownMargin = false;
  control(margin).addEventListener("input", () => (ownMargin = true));

  function countChanged() {
    const n = Math.min(MAX_PER_SHEET, Math.max(1, Math.floor(Number(count.value)) || 1));
    if (!ownMargin) control(margin).value = n > 1 ? MARGINS.more : MARGINS.one;
    const list = control(columns);
    const chosen = list.value;
    const grids = Array.from({ length: Math.min(n, MAX_COLUMNS) }, (_, i) =>
      el("option", { value: String(i + 1) }, t("sheet_grid", i + 1, Math.ceil(n / (i + 1)))));
    list.replaceChildren(el("option", { value: "0" }, t("sheet_auto")), ...grids);
    list.value = Number(chosen) <= grids.length ? chosen : "0";
  }

  function settings() {
    return {
      paper: control(paper).value,
      perSheet: Number(count.value),
      columns: Number(control(columns).value),
      orientation: control(orientation).value,
      fill: !!control(fill).value,
      margin: Number(control(margin).value),
      gap: Number(control(gap).value),
      quality: control(quality).value,
    };
  }

  // --- Preview ------------------------------------------------------------------
  const pages = el("div", { class: "pages" });
  const about = el("p", { class: "note", role: "status" });
  let latest = 0;
  async function refresh() {
    const whole = control(paper).value === "fit"; // always one image on a page
    chips.forEach((chip, i) => chip.classList.toggle("on", PER_SHEET[i] === Number(count.value)));
    [count, control(columns), control(orientation), ...chips].forEach((c) => (c.disabled = whole));
    const items = order.items();
    const turn = ++latest;
    if (!items.length || [count, control(margin), control(gap)].some((c) => !c.checkValidity())) {
      pages.replaceChildren();
      about.textContent = items.length ? "" : t("sheet_empty");
      return;
    }
    try {
      const plan = await invoke("plan_sheets", { sizes: upright(items), sheet: settings() });
      if (turn !== latest) return; // something changed meanwhile
      const filled = !!control(fill).value;
      pages.replaceChildren(...plan.pages.map((page) => drawn(page, items, filled)));
      const { columns: across, rows: down } = plan.pages[0];
      about.textContent = [t("sheet_images", items.length), t("pdf_page_count", plan.count), across * down > 1 && t("sheet_grid", across, down),
        plan.count > plan.pages.length && t("sheet_first", plan.pages.length)].filter(Boolean).join(" · ");
    } catch (e) {
      if (turn !== latest) return;
      pages.replaceChildren();
      about.textContent = errorText(e);
    }
  }

  function drawn(page, items, filled) {
    const part = (size, whole) => `${(size / whole) * 100}%`;
    const paper = el("div", { class: filled ? "paper filled" : "paper" }, page.cells.map((cell) => {
      const picture = el("img", { alt: "" });
      picture.style.left = part(cell.x, page.width);
      picture.style.top = part(cell.y, page.height);
      picture.style.width = part(cell.width, page.width);
      picture.style.height = part(cell.height, page.height);
      thumbnails.show(picture, items[cell.image]);
      return picture;
    }));
    paper.style.aspectRatio = `${page.width} / ${page.height}`;
    return paper;
  }

  countChanged();
  const dialog = sheet({
    title: t("pdf_images_title", files.length),
    note,
    body: el("div", { class: "columns" },
      el("div", { class: "settings" },
        el("div", { class: "fields" }, perSheet, el("div", { class: "chips" }, chips), paper),
        el("details", {}, el("summary", {}, t("sheet_more")),
          el("div", { class: "fields" }, columns, orientation, fill, el("div", { class: "pair" }, margin, gap), quality, name),
          el("p", { class: "note" }, t("sheet_fill_note")))),
      el("div", { class: "preview" }, el("h3", { class: "label" }, t("sheet_preview")), pages, about),
      el("div", { class: "images" }, el("div", { class: "list-head" }, el("h3", { class: "label" }, t("pdf_order")), sorting), order.list),
    ),
    yes: t("pdf_create"),
    submit: async () => {
      const items = order.items();
      if (!items.length) return t("sheet_empty");
        try {
        await invoke("plan_sheets", { sizes: upright(items), sheet: settings() });
        await invoke("images_to_pdf", {
          sources: items.map((i) => i.file.path), turns: items.map((i) => i.turns), sheet: settings(), name: control(name).value,
        });
      } catch (e) {
        return errorText(e);
      }
    },
  });
  dialog.classList.add("wide");
  dialog.querySelector(".settings").addEventListener("input", (event) => {
    if (event.target === count) countChanged();
    if (event.target !== control(name)) refresh();
  });
  // The browser points at a wrong number, but not inside closed options.
  dialog.addEventListener("invalid", (event) => event.target.closest("details")?.setAttribute("open", ""), true);
  dialog.addEventListener("close", thumbnails.stop);
  refresh();
}

/** Loads the small pictures one after the other, and only the ones that come into view. */
function lazyThumbnails() {
  const loaded = new Map(); // of path and turns
  const wanted = new WeakMap();
  let queue = Promise.resolve();
  let stopped = false;
  const load = ({ file, turns }) => {
    const key = `${turns} ${file.path}`;
    if (!loaded.has(key)) {
      const loading = queue.then(() => (stopped ? "" : invoke("image_preview", { path: file.path, turns, side: THUMBNAIL }))).catch(() => "");
      loaded.set(key, loading);
      queue = loading;
    }
    return loaded.get(key);
  };
  const observer = new IntersectionObserver((entries) => {
    for (const { target } of entries.filter((e) => e.isIntersecting)) {
      observer.unobserve(target);
      const image = wanted.get(target);
      load(image).then((url) => {
        if (url && wanted.get(target) === image) target.src = url;
      });
    }
  });
  return {
    show(target, { file, turns }) {
      wanted.set(target, { file, turns });
      observer.unobserve(target);
      observer.observe(target);
    },
    stop() {
      stopped = true;
      observer.disconnect();
    },
  };
}
