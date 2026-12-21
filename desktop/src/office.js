// Office files to PDF, with the LibreOffice that is installed on this computer.
import { invoke } from "@tauri-apps/api/core";
import { sheet, start } from "./forms.js";
import { t } from "./i18n.js";
import { fitting, isOffice } from "./kinds.js";
import { button, el, toast, toastError } from "./ui.js";

/** Where LibreOffice is, or null. */
export const findLibreOffice = () => invoke("find_libreoffice");
export const getLibreOffice = () => invoke("get_libreoffice").catch(toastError);

/** The tool for the Office files among `files`, as a menu item. */
export function officeTools(files) {
  const [mine, note] = fitting(files, isOffice, "office");
  return mine.length ? [["tool_office", t("tool_office_to_pdf"), () => toPdf(mine, note)]] : [];
}

/** Without LibreOffice it says how to get it, and goes on once it is there. */
async function toPdf(files, note) {
  const go = () => start("office_to_pdf", { sources: files.map((f) => f.path) });
  if (await findLibreOffice()) {
    if (note) toast(note); // there is no dialog to say it in
    return go();
  }
  sheet({
    title: t("office_needs"),
    note,
    body: el("div", { class: "fields" }, el("p", {}, t("office_needs_text")), el("p", { class: "note" }, t("office_needs_note")),
      el("div", { class: "actions" }, button(t("download_in_browser"), getLibreOffice))),
    yes: t("office_go_on"),
    submit: async () => {
      if (!(await findLibreOffice())) return t("office_not_found");
      go();
    },
  });
}
