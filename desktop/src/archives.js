// The archive dialogs: make an archive, extract archives, and convert them to another kind.
import { radio, sheet, start } from "./forms.js";
import { t } from "./i18n.js";
import { el } from "./ui.js";

const ARCHIVE = /\.(zip|7z|tar|tgz|txz|gz|xz|bz2)$/i;
const NAMES = { zip: "ZIP", "7z": "7Z", tar: "TAR", "tar.gz": "TAR.GZ", "tar.xz": "TAR.XZ" };
const EXTENSIONS = { zip: /\.zip$/i, "7z": /\.7z$/i, tar: /\.tar$/i, "tar.gz": /\.(tar\.gz|tgz)$/i, "tar.xz": /\.(tar\.xz|txz)$/i };

/** A lone XZ file (not a TAR) is not supported. */
const isArchive = (file) => !file.is_dir && ARCHIVE.test(file.name) && (!/\.xz$/i.test(file.name) || EXTENSIONS["tar.xz"].test(file.name));

/** The tools that fit all of `files`, as menu items. */
export function archiveTools(files) {
  if (!files.length) return [];
  return [
    ...(files.every(isArchive)
      ? [["tool_unarchive", t("tool_extract"), () => extractDialog(files)], ["tool_convert", t("tool_convert"), () => convertDialog(files)]]
      : []),
    ["tool_archive", t("tool_zip"), () => createDialog(files)],
  ];
}

const paths = (files) => files.map((f) => f.path);

const options = (name, ids, label, first = ids[0]) =>
  el("div", { class: "options grid-options" }, ids.map((id) => radio(name, id, label(id), null, id === first)));

/** A password field with a button-like switch that shows what is typed. */
function passwordField(label) {
  const input = el("input", { class: "input", type: "password", name: "password", autocomplete: "off", spellcheck: "false" });
  const show = el("label", { class: "option" },
    el("input", { type: "checkbox", onchange: (e) => (input.type = e.target.checked ? "text" : "password") }), el("span", {}, t("password_show")));
  return el("div", { class: "fields" }, el("label", { class: "field" }, label, input), show);
}

function createDialog(files) {
  const password = passwordField(t("archive_password"));
  password.append(el("p", { class: "note" }, t("archive_password_note")));
  const formats = options("format", ["zip", "7z", "tar.gz", "tar.xz"], (id) => NAMES[id]);
  formats.addEventListener("change", (e) => (password.hidden = e.target.value.startsWith("tar")));
  sheet({
    title: t("archive_title", files.length),
    body: [
      formats,
      el("h3", { class: "label" }, t("archive_level")),
      options("level", ["fastest", "normal", "smallest"], (id) => t(`archive_${id}`), "normal"),
      password,
    ],
    yes: t("archive_create"),
    submit: (form) => {
      start("create_archive", {
        sources: paths(files), format: form.get("format"), level: form.get("level"),
        password: password.hidden ? "" : form.get("password"),
      });
    },
  });
}

function extractDialog(files) {
  sheet({
    title: t("extract_title", files.length),
    body: [el("p", { class: "note" }, t("extract_note")), passwordField(t("extract_password"))],
    yes: t("tool_extract"),
    submit: (form) => { start("extract_archives", { sources: paths(files), password: form.get("password") }); },
  });
}

function convertDialog(files) {
  const ids = Object.keys(NAMES).filter((id) => !files.every((f) => EXTENSIONS[id].test(f.name)));
  sheet({
    title: t("convert_to"),
    body: [options("to", ids, (id) => NAMES[id]), el("p", { class: "note" }, t("archive_convert_note"))],
    yes: t("tool_convert"),
    submit: (form) => { start("convert_archives", { sources: paths(files), to: form.get("to") }); },
  });
}
