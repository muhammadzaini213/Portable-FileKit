// Office files to PDF, and to the other formats of their family, with the LibreOffice that is
// installed on this computer. Office files are only converted, never edited.
import { invoke } from "@tauri-apps/api/core";
import { radio, sheet, start } from "./forms.js";
import { t } from "./i18n.js";
import { fitting, isOffice } from "./kinds.js";
import { button, el, toast, toastError } from "./ui.js";

/** Where LibreOffice is, or null. */
export const findLibreOffice = () => invoke("find_libreoffice");
export const getLibreOffice = () => invoke("get_libreoffice").catch(toastError);

/** The tools for the Office files among `files`, as menu items. */
export function officeTools(files) {
  const [mine, note] = fitting(files, isOffice, "office");
  if (!mine.length) return [];
  return [
    ["tool_office", t("tool_office_to_pdf"), () => withLibreOffice(note, (shown) => {
      if (note && !shown) toast(note); // there is no dialog to say it in
      start("office_to_pdf", { sources: paths(mine) });
    })],
    ["tool_office", t("tool_office_convert"), () => withLibreOffice(note, (shown) => convertDialog(mine, shown ? null : note))],
  ];
}

const paths = (files) => files.map((f) => f.path);

/** Runs `go` once LibreOffice is there. Without it, says how to get it first. `go(true)` means
 * the note about skipped files was already shown. */
async function withLibreOffice(note, go) {
  if (await findLibreOffice()) return go(false);
  sheet({
    title: t("office_needs"),
    note,
    body: el("div", { class: "fields" }, el("p", {}, t("office_needs_text")), el("p", { class: "note" }, t("office_needs_note")),
      el("div", { class: "actions" }, button(t("download_in_browser"), getLibreOffice))),
    yes: t("office_go_on"),
    submit: async () => {
      if (!(await findLibreOffice())) return t("office_not_found");
      go(true);
    },
  });
}

/** targets: [{ id, name, warnings }], in the order of the Rust side. */
async function convertDialog(files, note) {
  let targets;
  try {
    targets = await invoke("office_targets", { paths: paths(files) });
  } catch (e) {
    return toastError(e);
  }
  if (!targets.length) return toast(t("office_convert_mixed"));
  const notes = el("ul", { class: "warnings" });
  const showNotes = (id) => {
    const target = targets.find((x) => x.id === id);
    notes.replaceChildren(...target.warnings.map((w) => el("li", {}, t(`warn_office_${w}`))));
  };
  const first = targets[0].id;
  sheet({
    title: t("office_convert_title", files.length),
    note,
    body: [
      el("div", { class: "options grid-options", onchange: (e) => showNotes(e.target.value) },
        targets.map((target) => radio("to", target.id, target.name, `.${target.id}`, target.id === first))),
      notes,
      el("p", { class: "note" }, t("office_convert_note")),
    ],
    yes: t("tool_convert"),
    submit: (form) => { start("office_convert", { sources: paths(files), to: form.get("to") }); },
  });
  showNotes(first);
}
