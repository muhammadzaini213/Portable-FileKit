// Office files to PDF, with the LibreOffice that is installed on this computer.
import { invoke } from "@tauri-apps/api/core";
import { sheet, start } from "./forms.js";
import { t } from "./i18n.js";
import { button, el, toastError } from "./ui.js";

export const OFFICE = /\.(docx?|odt|rtf|xlsx?|ods|csv|pptx?|odp)$/i;

/** Where LibreOffice is, or null. */
export const findLibreOffice = () => invoke("find_libreoffice");
export const getLibreOffice = () => invoke("get_libreoffice").catch(toastError);

/** The tools that fit all of `files`, as menu items. */
export function officeTools(files) {
  if (!files.length || !files.every((f) => !f.is_dir && OFFICE.test(f.name))) return [];
  return [["tool_office", t("tool_office_to_pdf"), () => toPdf(files)]];
}

/** Without LibreOffice it says how to get it, and goes on once it is there. */
async function toPdf(files) {
  const go = () => start("office_to_pdf", { sources: files.map((f) => f.path) });
  if (await findLibreOffice()) return go();
  sheet({
    title: t("office_needs"),
    body: el("div", { class: "fields" }, el("p", {}, t("office_needs_text")), el("p", { class: "note" }, t("office_needs_note")),
      el("div", { class: "actions" }, button(t("download_in_browser"), getLibreOffice))),
    yes: t("office_go_on"),
    submit: async () => {
      if (!(await findLibreOffice())) return t("office_not_found");
      go();
    },
  });
}
