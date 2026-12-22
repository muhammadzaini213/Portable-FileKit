// The document scanner: pictures of pages, each with four corners to move, become one straightened
// PDF. scan.rs finds the corners and straightens the pages (spec/SCANNER.md).
import { invoke } from "@tauri-apps/api/core";
import { radio, sheet, start } from "./forms.js";
import { errorText, t } from "./i18n.js";
import { fitting, isImage } from "./kinds.js";
import { button, el } from "./ui.js";

const COLOUR = "filekit.scan.colour";
const PAPER = "filekit.scan.paper";
const WHOLE = [[0, 0], [1, 0], [1, 1], [0, 1]];
const CORNERS = ["scan_top_left", "scan_top_right", "scan_bottom_right", "scan_bottom_left"];
const SVG = "http://www.w3.org/2000/svg";

/** The tool for the pictures among `files`, as a menu item. */
export function scanTools(files) {
  const [mine, note] = fitting(files, isImage, "scan");
  return mine.length ? [["tool_scan", t("tool_scan"), () => scanDialog(mine, note)]] : [];
}

/** Whether the corners, in order, turn the same way at every corner (as `convex` in scan.rs). */
function convex(quad) {
  let sign = 0;
  for (let i = 0; i < 4; i++) {
    const [a, b, c] = [quad[i], quad[(i + 1) % 4], quad[(i + 2) % 4]];
    const cross = (b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0]);
    if (cross === 0) return false;
    const s = cross > 0 ? 1 : -1;
    if (sign === 0) sign = s;
    else if (s !== sign) return false;
  }
  return true;
}

function scanDialog(files, note) {
  // corners: null until the picture was shown; the job finds them itself for the others.
  const pages = files.map((file) => ({ file, found: null, corners: null, image: null }));
  let current = 0;

  const picture = el("img", { alt: "" });
  const svg = document.createElementNS(SVG, "svg");
  svg.setAttribute("viewBox", "0 0 1 1");
  svg.setAttribute("preserveAspectRatio", "none");
  svg.setAttribute("aria-hidden", "true");
  const shade = document.createElementNS(SVG, "path");
  shade.setAttribute("class", "scan-shade");
  shade.setAttribute("fill-rule", "evenodd");
  const outline = document.createElementNS(SVG, "polygon");
  outline.setAttribute("class", "scan-outline");
  svg.append(shade, outline);
  const handles = CORNERS.map((key, i) =>
    el("button", { type: "button", class: "scan-handle", "aria-label": t(key), title: t(key), "data-corner": String(i) }));
  const stage = el("div", { class: "scan-stage" }, picture, svg, handles);
  const status = el("p", { class: "note scan-status", "aria-live": "polite" });
  const title = el("p", { class: "scan-name" });
  const previous = button(t("scan_previous"), () => show(current - 1));
  const next = button(t("scan_next"), () => show(current + 1));
  const whole = button(t("scan_whole"), () => {
    const page = pages[current];
    if (!page.corners) return;
    page.corners = same(page.corners, WHOLE) ? page.found : WHOLE.map((p) => [...p]);
    draw();
  });
  const nav = el("div", { class: "chips scan-nav" }, previous, next, whole);

  const same = (a, b) => a.every((p, i) => p[0] === b[i][0] && p[1] === b[i][1]);

  function draw() {
    const quad = pages[current].corners;
    stage.classList.toggle("loading", !quad);
    if (!quad) return;
    const points = quad.map(([x, y]) => `${x},${y}`).join(" ");
    outline.setAttribute("points", points);
    shade.setAttribute("d", `M0,0H1V1H0Z M${quad.map(([x, y]) => `${x},${y}`).join("L")}Z`);
    handles.forEach((h, i) => {
      h.style.left = `${quad[i][0] * 100}%`;
      h.style.top = `${quad[i][1] * 100}%`;
    });
    stage.classList.toggle("bad", !convex(quad));
  }

  async function show(index) {
    current = Math.max(0, Math.min(pages.length - 1, index));
    const page = pages[current];
    title.textContent = t("scan_picture", current + 1, pages.length, page.file.name);
    previous.disabled = current === 0;
    next.disabled = current === pages.length - 1;
    status.textContent = "";
    picture.removeAttribute("src");
    draw();
    if (!page.image) {
      try {
        const found = await invoke("scan_find", { path: page.file.path });
        page.image = found.image;
        page.found = found.corners;
        page.corners ??= found.corners.map((p) => [...p]);
        page.notFound = same(found.corners, WHOLE);
      } catch (e) {
        status.textContent = errorText(e);
        return;
      }
    }
    if (pages[current] !== page) return; // another picture was chosen meanwhile
    picture.src = page.image;
    status.textContent = page.notFound ? t("scan_not_found") : t("scan_corners_hint");
    draw();
  }

  // Dragging a corner, or moving it with the arrow keys (Shift for larger steps).
  handles.forEach((handle, i) => {
    const move = (x, y) => {
      const quad = pages[current].corners;
      if (!quad) return;
      quad[i] = [Math.min(1, Math.max(0, x)), Math.min(1, Math.max(0, y))];
      draw();
    };
    handle.addEventListener("pointerdown", (event) => {
      handle.setPointerCapture(event.pointerId);
      handle.focus();
    });
    handle.addEventListener("pointermove", (event) => {
      if (!handle.hasPointerCapture(event.pointerId)) return;
      const box = picture.getBoundingClientRect();
      move((event.clientX - box.left) / box.width, (event.clientY - box.top) / box.height);
    });
    handle.addEventListener("keydown", (event) => {
      const step = event.shiftKey ? 0.05 : 0.01;
      const steps = { ArrowLeft: [-step, 0], ArrowRight: [step, 0], ArrowUp: [0, -step], ArrowDown: [0, step] }[event.key];
      const quad = pages[current].corners;
      if (!steps || !quad) return;
      event.preventDefault();
      move(quad[i][0] + steps[0], quad[i][1] + steps[1]);
    });
  });

  const colour = localStorage.getItem(COLOUR) || "colour";
  const paper = localStorage.getItem(PAPER) || "a4";
  const dialog = sheet({
    title: t("scan_title", files.length),
    note,
    body: [
      title, stage, status, files.length > 1 && nav, files.length === 1 && el("div", { class: "chips scan-nav" }, whole),
      el("h3", { class: "label" }, t("scan_colour")),
      el("div", { class: "options" }, ["colour", "grey", "bw"].map((code) =>
        radio("colour", code, t(`scan_colour_${code}`), null, code === colour))),
      el("h3", { class: "label" }, t("pdf_page_size")),
      el("div", { class: "options" }, ["a4", "letter", "fit"].map((code) =>
        radio("paper", code, t(`pdf_size_${code}`), null, code === paper))),
      el("p", { class: "note" }, t("scan_note")),
    ],
    yes: t("scan_save"),
    submit: (form) => {
      const bad = pages.findIndex((p) => p.corners && !convex(p.corners));
      if (bad >= 0) {
        show(bad);
        return t("scan_corners_bad");
      }
      const choice = { colour: form.get("colour"), paper: form.get("paper") };
      localStorage.setItem(COLOUR, choice.colour);
      localStorage.setItem(PAPER, choice.paper);
      start("scan_pictures", { sources: pages.map((p) => p.file.path), corners: pages.map((p) => p.corners), ...choice });
    },
  });
  dialog.classList.add("scan");
  show(0);
}
