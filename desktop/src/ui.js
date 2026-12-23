import { icon } from "./icons.js";
import { errorText, t } from "./i18n.js";

/** el("button", { class: "btn", onclick }, "text", child …) — text is never parsed as HTML. */
export function el(tag, props = {}, ...children) {
  const node = document.createElement(tag);
  for (const [key, value] of Object.entries(props)) {
    if (value === undefined || value === null || value === false) continue;
    if (key.startsWith("on")) node.addEventListener(key.slice(2), value);
    else if (key === "class") node.className = value;
    else node.setAttribute(key, value === true ? "" : value);
  }
  node.append(...children.flat(Infinity).filter((c) => c !== null && c !== undefined && c !== false));
  return node;
}

export const iconButton = (name, label, onclick, props = {}) =>
  el("button", { type: "button", class: "icon-btn", title: label, "aria-label": label, onclick, ...props }, icon(name));

export const button = (label, onclick, kind = "") =>
  el("button", { type: "button", class: `btn ${kind}`, onclick }, label);

let toastTimer;
/** A short message; `action` is [label, run] for a button in it, which keeps it longer. */
export function toast(text, action) {
  const box = document.getElementById("toast");
  box.replaceChildren(text);
  if (action) {
    const [label, run] = action;
    box.append(el("button", { type: "button", class: "btn on-gold", onclick: () => { box.hidden = true; run(); } }, label));
  }
  box.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => (box.hidden = true), action ? 10000 : 4000);
}

export const toastError = (e) => {
  const text = errorText(e);
  toast(text[0].toUpperCase() + text.slice(1));
};

export function show(dialog) {
  closeMenu();
  document.body.append(dialog);
  dialog.addEventListener("close", () => dialog.remove());
  dialog.showModal();
}

/** Resolves to true if the user agrees. */
export function confirm({ title, text, yes, no = t("cancel"), danger = false }) {
  return new Promise((resolve) => {
    const dialog = el("dialog", { class: "dialog" },
      title && el("h2", {}, title),
      el("p", {}, text),
      el("form", { method: "dialog", class: "actions" },
        el("button", { class: "btn", value: "no", autofocus: true }, no),
        el("button", { class: `btn ${danger ? "danger" : "primary"}`, value: "yes" }, yes)));
    dialog.addEventListener("close", () => resolve(dialog.returnValue === "yes"));
    show(dialog);
  });
}

/** Asks for a name. `submit` does the work; if it throws, the dialog stays with the reason. */
export function askName({ title, value = "", submit }) {
  const input = el("input", { class: "input", value, "aria-label": t("name"), spellcheck: "false", autocomplete: "off" });
  const problem = el("p", { class: "problem", role: "alert" });
  const form = el("form", {}, el("h2", {}, title), input, problem,
    el("div", { class: "actions" },
      button(t("cancel"), () => dialog.close()),
      el("button", { class: "btn primary" }, t("ok"))));
  const dialog = el("dialog", { class: "dialog" }, form);
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    try {
      await submit(input.value);
      dialog.close();
    } catch (e) {
      problem.textContent = errorText(e);
      input.focus();
    }
  });
  show(dialog);
  input.focus();
  // Select the name without its extension, as file managers do.
  const dot = value.lastIndexOf(".");
  input.setSelectionRange(0, dot > 0 ? dot : value.length);
}

let menu;
export function closeMenu() {
  menu?.remove();
  menu = null;
}

/** Context menu at the mouse: items are [icon, label, action]; null is a separator. */
export function openMenu(x, y, items) {
  closeMenu();
  menu = el("div", { class: "menu", role: "menu" }, items.map((item) =>
    item === null
      ? el("hr")
      : el("button", { type: "button", role: "menuitem", onclick: () => { closeMenu(); item[2](); } }, icon(item[0]), item[1])));
  document.body.append(menu);
  menu.style.left = `${Math.max(4, Math.min(x, innerWidth - menu.offsetWidth - 4))}px`;
  menu.style.top = `${Math.max(4, Math.min(y, innerHeight - menu.offsetHeight - 4))}px`;
  menu.querySelector("button").focus({ preventScroll: true });
  menu.addEventListener("keydown", (event) => {
    const buttons = [...menu.querySelectorAll("button")];
    const at = buttons.indexOf(document.activeElement);
    const step = { ArrowDown: 1, ArrowUp: -1 }[event.key];
    if (step) buttons[(at + step + buttons.length) % buttons.length].focus();
    if (event.key === "Escape") closeMenu();
    if (step || event.key === "Escape") event.preventDefault();
    event.stopPropagation();
  });
}

addEventListener("pointerdown", (e) => menu && !menu.contains(e.target) && closeMenu(), true);
addEventListener("blur", closeMenu);
