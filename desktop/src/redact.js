// Redaction and a drawn signature for PDFs (#40), with the options of StampDialogs.kt in the
// Android app.
import { invoke } from "@tauri-apps/api/core";
import { number, pick, sheet, toggle } from "./forms.js";
import { errorText, t } from "./i18n.js";
import { button, el, iconButton, toastError } from "./ui.js";

const POINTS_PER_MM = 72 / 25.4;
const POSITIONS = ["top-left", "top-centre", "top-right", "bottom-left", "bottom-centre", "bottom-right"];
const PAGE_SIDE = 460;
/** Where a drawn signature is kept: strokes split by ";", points by " ", as "x,y". The same as on Android. */
const SIGNATURE = "signature";
const INK = { black: [0, 0, 0], blue: [30, 90, 168] };

const paths = (files) => files.map((f) => f.path);

/** Strokes as the text that is kept, and back. */
export const signatureText = (strokes) => strokes.map((s) => s.map(([x, y]) => `${Math.round(x)},${Math.round(y)}`).join(" ")).join(";");
export const signatureStrokes = (text) => (text ?? "").split(";").map((s) => s.trim().split(/\s+/).filter(Boolean)
  .map((p) => p.split(",").map(Number)).filter((p) => p.length === 2 && p.every(Number.isFinite))).filter((s) => s.length);

/** Gives the focus to the dialog's main button without scrolling it (WebKitGTK scrolls even with
 * preventScroll); `top` scrolls it back to the start instead. */
function focusInPlace(dialog, top = false) {
  const boxes = [dialog, ...dialog.querySelectorAll("form")];
  const at = boxes.map((box) => (top ? 0 : box.scrollTop));
  dialog.querySelector(".actions .primary").focus({ preventScroll: true });
  const back = () => boxes.forEach((box, i) => (box.scrollTop = at[i]));
  back();
  requestAnimationFrame(back);
}

export async function redactDialog(files, note) {
  const file = files[0];
  const count = await invoke("pdf_open", { path: file.path }).catch(toastError);
  if (!count) return;
  let page = 0;
  /** Boxes as parts of the shown page from its top left; `page` from 1. */
  const boxes = [];
  const words = el("textarea", { class: "input", name: "words", rows: 3, spellcheck: "false", autocomplete: "off", placeholder: t("redact_words_hint") });
  const image = el("img", { alt: "", draggable: "false" });
  const marks = el("div", { class: "marks" });
  const paper = el("div", { class: "redact-page" }, image, marks);
  const label = el("span", { class: "meta" });
  const every = toggle("everyPage", t("redact_every_page"), t("redact_every_page_hint"), false);
  const everyBox = every.querySelector("input");
  const counted = el("span", { class: "meta" });
  const show = () => {
    marks.replaceChildren(...boxes.filter((b) => everyBox.checked || b.page === page + 1).map((b) => {
      const mark = el("button", { type: "button", class: "mark", title: t("redact_remove_box"), "aria-label": t("redact_remove_box"),
        onclick: () => { boxes.splice(boxes.indexOf(b), 1); show(); } });
      Object.assign(mark.style, { left: `${b.x * 100}%`, top: `${b.y * 100}%`, width: `${b.width * 100}%`, height: `${b.height * 100}%` });
      return mark;
    }));
    counted.textContent = t("redact_box_count", boxes.length);
  };
  const turn = async (to) => {
    page = Math.max(0, Math.min(count - 1, to));
    label.textContent = `${t("pdf_page_n", page + 1)} / ${count}`;
    show();
    image.src = await invoke("pdf_page", { path: file.path, page, side: PAGE_SIDE }).catch(() => "");
  };
  // A box is dragged out with the mouse; a click on one takes it away.
  let from = null;
  const drawing = el("div", { class: "mark drawing", hidden: true });
  paper.append(drawing);
  const at = (e) => {
    const r = image.getBoundingClientRect();
    return [Math.max(0, Math.min(1, (e.clientX - r.left) / r.width)), Math.max(0, Math.min(1, (e.clientY - r.top) / r.height))];
  };
  const rect = (a, b) => ({ x: Math.min(a[0], b[0]), y: Math.min(a[1], b[1]), width: Math.abs(a[0] - b[0]), height: Math.abs(a[1] - b[1]) });
  paper.addEventListener("pointerdown", (e) => {
    if (e.button !== 0 || e.target.classList.contains("mark")) return;
    e.preventDefault();
    paper.setPointerCapture(e.pointerId);
    from = at(e);
  });
  paper.addEventListener("pointermove", (e) => {
    if (!from) return;
    const r = rect(from, at(e));
    drawing.hidden = false;
    Object.assign(drawing.style, { left: `${r.x * 100}%`, top: `${r.y * 100}%`, width: `${r.width * 100}%`, height: `${r.height * 100}%` });
  });
  paper.addEventListener("pointerup", (e) => {
    if (!from) return;
    const r = rect(from, at(e));
    from = null;
    drawing.hidden = true;
    if (r.width > 0.005 && r.height > 0.005) boxes.push({ page: page + 1, ...r });
    show();
    focusInPlace(dialog); // Return redacts, and the page stays in view
  });
  everyBox.addEventListener("change", show);
  const dialog = sheet({
    title: t("redact_title", files.length),
    note,
    body: [
      el("label", { class: "field" }, t("redact_words"), words),
      el("div", { class: "list-head" }, el("span", {}, t("redact_boxes")), counted),
      el("div", { class: "page-nav" },
        iconButton("back", t("redact_previous"), () => turn(page - 1)), label, iconButton("forward", t("redact_next"), () => turn(page + 1)),
        button(t("redact_clear"), () => { boxes.length = 0; show(); })),
      paper,
      el("div", { class: "options" }, every),
      el("p", { class: "note" }, t(files.length > 1 ? "redact_note_many" : "redact_note")),
    ],
    yes: t("redact_go"),
    submit: async (form) => {
      const redaction = {
        words: form.get("words").split("\n").map((w) => w.trim()).filter(Boolean),
        boxes: boxes.map((b) => ({ ...b, page: form.get("everyPage") ? 0 : b.page })),
      };
      if (!redaction.words.length && !redaction.boxes.length) return t("error_redact_empty");
      try {
        await invoke("redact_pdf", { sources: paths(files), redaction });
      } catch (e) {
        return errorText(e);
      }
    },
  });
  dialog.classList.add("wide");
  dialog.addEventListener("close", () => invoke("pdf_close"));
  words.focus();
  // Return in the words starts a new line, not the redaction; ctrl+Return redacts.
  words.addEventListener("keydown", (e) => {
    if (e.key === "Enter" && e.ctrlKey) dialog.querySelector(".actions .primary").click();
  });
  await turn(0);
  return dialog;
}

/** A pad to draw on with the mouse; `strokes` start as given. */
function signaturePad(strokes) {
  const canvas = el("canvas", { class: "signature-pad", width: 440, height: 150, "aria-label": t("sign_draw") });
  const context = canvas.getContext("2d");
  const paint = () => {
    context.clearRect(0, 0, canvas.width, canvas.height);
    context.lineWidth = 3;
    context.lineCap = "round";
    context.lineJoin = "round";
    context.strokeStyle = "#1d1d1b";
    for (const s of strokes) {
      context.beginPath();
      context.moveTo(s[0][0], s[0][1]);
      for (const [x, y] of s.length > 1 ? s.slice(1) : s) context.lineTo(x, y);
      context.stroke();
    }
  };
  const at = (e) => {
    const r = canvas.getBoundingClientRect();
    return [(e.clientX - r.left) * canvas.width / r.width, (e.clientY - r.top) * canvas.height / r.height];
  };
  let current = null;
  canvas.addEventListener("pointerdown", (e) => {
    if (e.button !== 0) return;
    canvas.setPointerCapture(e.pointerId);
    current = [at(e)];
    strokes.push(current);
    paint();
  });
  canvas.addEventListener("pointermove", (e) => {
    if (!current) return;
    current.push(at(e));
    paint();
  });
  const end = () => {
    current = null;
    const dialog = canvas.closest("dialog");
    if (dialog) focusInPlace(dialog); // Return signs
  };
  canvas.addEventListener("pointerup", end);
  canvas.addEventListener("pointercancel", end);
  paint();
  return { canvas, clear: () => { strokes.length = 0; paint(); } };
}

export function signDialog(files, note) {
  const strokes = signatureStrokes(localStorage.getItem(SIGNATURE));
  const pad = signaturePad(strokes);
  const select = (name, options, value) => {
    const field = pick(name, t(name === "colour" ? "stamp_colour" : `stamp_${name}`), options);
    field.querySelector("select").value = value;
    return field;
  };
  const pages = el("input", { class: "input", name: "pages", placeholder: t("sign_pages_last"), spellcheck: "false", autocomplete: "off" });
  const dialog = sheet({
    title: t("sign_title", files.length),
    note,
    body: [
      el("div", { class: "list-head" }, el("span", {}, t("sign_draw")), button(t("sign_clear"), pad.clear)),
      pad.canvas,
      el("div", { class: "options" }, toggle("remember", t("sign_remember"), t("sign_remember_hint"), true)),
      el("div", { class: "fields" },
        select("position", POSITIONS.map((id) => [id, t(`stamp_${id.replace("-", "_")}`)]), "bottom-right"),
        number("width", t("sign_width"), { value: 50, min: 10, max: 200, required: true }),
        number("margin", t("stamp_margin"), { value: 15, min: 0, max: 100, required: true }),
        select("colour", Object.keys(INK).map((id) => [id, t(`stamp_colour_${id}`)]), "black"),
        el("label", { class: "field" }, t("stamp_pages"), pages)),
      el("p", { class: "note" }, t("sign_note")),
    ],
    yes: t("sign_go"),
    submit: async (form) => {
      if (!strokes.length) return t("error_sign_empty");
      const width = Number(form.get("width"));
      const margin = Number(form.get("margin"));
      const whole = (v, min, max) => Number.isInteger(v) && v >= min && v <= max;
      if (!whole(width, 10, 200) || !whole(margin, 0, 100)) return t("stamp_bad_number");
      const [vertical, horizontal] = form.get("position").split("-");
      const signature = {
        strokes, vertical, horizontal, width: width * POINTS_PER_MM, margin: margin * POINTS_PER_MM,
        color: INK[form.get("colour")], pages: form.get("pages").trim(),
      };
      try {
        await invoke("sign_pdf", { sources: paths(files), signature });
      } catch (e) {
        return errorText(e);
      }
      if (form.get("remember")) localStorage.setItem(SIGNATURE, signatureText(strokes));
      else localStorage.removeItem(SIGNATURE);
    },
  });
  // Return signs, and the pad, which comes first, stays in view.
  focusInPlace(dialog, true);
  return dialog;
}
