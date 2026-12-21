// The parts that the dialogs of the tools are made of.
import { invoke } from "@tauri-apps/api/core";
import { t } from "./i18n.js";
import { button, el, iconButton, toastError } from "./ui.js";

export const start = (command, args) => invoke(command, args).catch(toastError);

/** How to show the names of `files`: with their folder, if they come from more than one. */
export function distinctNames(files) {
  const folder = ({ path, name }) => path.slice(0, -name.length - 1);
  const several = new Set(files.map(folder)).size > 1;
  return (file) => (several ? `${folder(file).split(/[\\/]/).pop()}/${file.name}` : file.name);
}

/** A dialog with a form; `note` goes under the title. `submit` returns a problem to show, or nothing to close it; it may
 * be async. Without `yes` the form only has a button to close it. */
export function sheet({ title, note, body, yes, submit }) {
  const problem = el("p", { class: "problem", role: "alert" });
  const go = yes && el("button", { class: "btn primary" }, yes);
  const form = el("form", {}, el("h2", {}, title), note && el("p", { class: "note skipped" }, note), body, problem,
    el("div", { class: "actions" }, button(t("cancel"), () => dialog.close()), go));
  const dialog = el("dialog", { class: "dialog sheet" }, form);
  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    if (!yes) return;
    const focus = document.activeElement;
    go.disabled = true;
    const wrong = await submit(new FormData(form));
    go.disabled = false;
    if (!wrong) return dialog.close();
    focus?.focus(); // a button loses it while it is disabled
    problem.textContent = wrong;
    problem.scrollIntoView({ block: "nearest" }); // a tall dialog scrolls
  });
  dialog.addEventListener("close", () => dialog.remove());
  document.body.append(dialog);
  dialog.showModal();
  // A dialog gives the focus to its first control, which may be an option that is not chosen, or
  // a button inside a list.
  (form.querySelector("input[type=radio]:checked") ?? (form.querySelector(".order, .found") && go))?.focus();
  return dialog;
}

export const radio = (name, value, label, hint, checked = false) =>
  el("label", { class: "option" }, el("input", { type: "radio", name, value, checked }),
    el("span", {}, label, hint && el("span", { class: "note" }, hint)));

export const toggle = (name, label, hint, checked = true) =>
  el("label", { class: "option" }, el("input", { type: "checkbox", name, checked }),
    el("span", {}, label, hint && el("span", { class: "note" }, hint)));

/** Password fields as { name: label }, and one switch that shows what is typed in all of them. */
export function passwords(labels) {
  const inputs = Object.entries(labels).map(([name, label]) =>
    [label, el("input", { class: "input", type: "password", name, autocomplete: "off", spellcheck: "false" })]);
  const show = (e) => inputs.forEach(([, input]) => (input.type = e.target.checked ? "text" : "password"));
  return {
    fields: inputs.map(([label, input]) => el("label", { class: "field" }, label, input)),
    show: el("label", { class: "option" }, el("input", { type: "checkbox", onchange: show }), el("span", {}, t("password_show"))),
  };
}

export const number = (name, label, props = {}) =>
  el("label", { class: "field" }, label, el("input", { class: "input", type: "number", name, min: "1", step: "1", ...props }));

export const pick = (name, label, options) =>
  el("label", { class: "field" }, label,
    el("select", { class: "input", name }, options.map(([value, text]) => el("option", { value }, text))));

/**
 * A list whose items can be moved, and removed if `removable`. `row(item)` returns what an item
 * shows; `items()` gives the items in their new order, `arrange(f)` changes it, and `changed`
 * runs after every change.
 */
export function orderList(items, { row, removable = false, changed = () => {} }) {
  const byRow = new Map();
  const byItem = new Map();
  const make = (item) => {
    const move = (step) => (event) => {
      const other = step < 0 ? li.previousElementSibling : li.nextElementSibling;
      if (!other) return;
      if (step < 0) other.before(li);
      else other.after(li);
      event.currentTarget.focus(); // moving an element takes the focus away
      li.scrollIntoView({ block: "nearest" });
      changed();
    };
    const remove = () => {
      const next = li.nextElementSibling ?? li.previousElementSibling;
      li.remove();
      next?.querySelector("[data-step=remove]").focus();
      changed();
    };
    const li = el("li", {}, row(item),
      iconButton("up", t("move_up"), move(-1), { "data-step": "up" }), iconButton("down", t("move_down"), move(1), { "data-step": "down" }),
      removable && iconButton("close", t("remove"), remove, { "data-step": "remove" }));
    byRow.set(li, item);
    byItem.set(item, li);
    return li;
  };
  const list = el("ol", { class: "order" }, items.map(make));
  const current = () => [...list.children].map((li) => byRow.get(li));
  const arrange = (change) => {
    list.append(...change(current()).map((item) => byItem.get(item)));
    changed();
  };
  return { list, items: current, arrange };
}
