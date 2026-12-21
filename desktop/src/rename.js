// Rename many files at once: a new name with a number, find and replace, text before and after,
// and a preview of every name before anything changes. rename.rs makes the names.
import { invoke } from "@tauri-apps/api/core";
import { number, pick, sheet, toggle } from "./forms.js";
import { errorText, t } from "./i18n.js";
import { el, toast } from "./ui.js";

const SHOWN = 200;

/** `done(paths)` runs after the files got their new names, and again after an undo. */
export function renameMany(files, done) {
  const paths = files.map((f) => f.path);
  const text = (name, label, hint) =>
    el("label", { class: "field" }, label, el("input", { class: "input", name, placeholder: hint ?? "", autocomplete: "off", spellcheck: "false" }));
  const numbers = el("div", { class: "fields pair", hidden: true },
    number("start", t("rename_start"), { value: "1", min: "0" }),
    number("digits", t("rename_digits"), { value: "3", max: "9" }),
    pick("order", t("rename_order"), ["name", "date", "size"].map((id) => [id, t(`rename_by_${id}`)])));
  const preview = el("ol", { class: "renames", "aria-live": "polite" });
  const about = el("p", { class: "note" });
  const dialog = sheet({
    title: t("rename_many_title", files.length),
    body: [
      el("div", { class: "fields" },
        text("name", t("rename_name"), t("rename_name_hint")),
        el("div", { class: "pair" }, text("before", t("rename_before")), text("after", t("rename_after"))),
        el("div", { class: "pair" }, text("find", t("rename_find")), text("replace", t("rename_replace")))),
      el("div", { class: "options" }, toggle("number", t("rename_number"), t("rename_number_hint"), false)),
      numbers,
      el("h3", { class: "label" }, t("rename_preview")), about, preview,
      el("p", { class: "note" }, t("rename_note")),
    ],
    yes: t("rename"),
    submit: async (form) => {
      try {
        const moves = await invoke("rename_many", { paths, rule: rule(form) });
        if (!moves.length) return t("rename_nothing");
        done(moves.map((m) => m.to));
        undoable(moves, done);
      } catch (e) {
        return errorText(e);
      }
    },
  });
  dialog.classList.add("wide");
  const form = dialog.querySelector("form");
  let latest = 0;
  const refresh = async () => {
    numbers.hidden = !form.elements.number.checked;
    const turn = ++latest;
    try {
      const planned = await invoke("rename_plan", { paths, rule: rule(new FormData(form)) });
      if (turn !== latest) return;
      const problems = planned.filter((p) => p.problem).length;
      const changed = planned.filter((p) => p.name !== baseName(p.path)).length;
      about.textContent = problems ? t("rename_problems", problems) : t("rename_changes", changed);
      about.classList.toggle("err", problems > 0);
      preview.replaceChildren(...planned.slice(0, SHOWN).map((p) =>
        el("li", { class: p.problem ? "err" : "" },
          el("span", { class: "name", title: p.path }, baseName(p.path)), el("span", { "aria-hidden": "true" }, "→"),
          el("span", { class: "name" }, p.name), p.problem && el("span", { class: "meta" }, t(`rename_problem_${p.problem}`)))),
        planned.length > SHOWN ? el("li", { class: "note" }, t("rename_more", planned.length - SHOWN)) : "");
    } catch (e) {
      if (turn === latest) about.textContent = errorText(e);
    }
  };
  form.addEventListener("input", refresh);
  refresh();
}

const baseName = (path) => path.split(/[\\/]/).pop();

function rule(form) {
  const on = !!form.get("number");
  return {
    name: form.get("name") ?? "", find: form.get("find") ?? "", replace: form.get("replace") ?? "",
    before: form.get("before") ?? "", after: form.get("after") ?? "",
    number: on, start: Math.max(0, Number(form.get("start")) || 0), digits: Math.min(9, Math.max(1, Number(form.get("digits")) || 1)),
    order: form.get("order") ?? "name",
  };
}

function undoable(moves, done) {
  toast(t("rename_done", moves.length), [t("undo"), async () => {
    try {
      await invoke("rename_undo", { moves });
      done(moves.map((m) => m.from));
      toast(t("rename_undone", moves.length));
    } catch (e) {
      toast(errorText(e));
    }
  }]);
}
