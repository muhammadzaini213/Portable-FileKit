import { getVersion } from "@tauri-apps/api/app";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { createCodeDialog, showHistory } from "./codes.js";
import { currentFolder, filesKey, filesView, reload } from "./files.js";
import { icon } from "./icons.js";
import { formatSize, formatTime, lang, langChoice, t } from "./i18n.js";
import { announce, historyView, showActive } from "./jobs.js";
import { getLibreOffice } from "./office.js";
import { TOOLS } from "./tools.js";
import { receiveFiles } from "./transfer.js";
import { button, closeMenu, confirm, el, iconButton, toast, toastError } from "./ui.js";
import { canView, openViewer, openWith } from "./viewer.js";

const view = document.getElementById("view");
const PAGES = { home: homeView, files: filesView, history: historyView, trash: trashView, settings: settingsView };
let page = "home";

/** Ignores a page that finished loading after the user already went to another one. */
let turn = 0;
async function show(name) {
  const mine = ++turn;
  closeMenu();
  const content = await PAGES[name]().catch((e) => el("p", { class: "empty err" }, String(e?.detail ?? e)));
  if (mine !== turn) return;
  page = name;
  view.className = name;
  view.replaceChildren(content);
  toolbar();
}

function toolbar() {
  const tab = (name) =>
    el("button", { type: "button", class: "tab", "aria-current": page === name && "page", onclick: () => show(name) }, t(name));
  const action = (name, image) =>
    iconButton(image, t(name), () => show(name), { "aria-current": page === name && "page" });
  document.getElementById("toolbar").replaceChildren(
    el("span", { class: "wordmark" }, "FileKit"),
    el("nav", { class: "tabs" }, tab("home"), tab("files")),
    action("history", "history"), action("trash", "delete"), action("settings", "settings"));
}

// --- Home -----------------------------------------------------------------------

async function homeView() {
  const recents = await invoke("recents");
  return el("div", { class: "page" },
    el("h2", { class: "label" }, t("tools")),
    el("div", { class: "grid" }, TOOLS.map(tile)),
    el("h2", { class: "label" }, t("recent")),
    recents.length === 0
      ? el("p", { class: "empty card" }, t("recent_empty"))
      : el("div", { class: "card rows" }, recents.map((file) =>
          el("button", { type: "button", class: "row", title: file.path, onclick: () => (canView(file) ? openViewer(file) : openWith(file.path)) },
            icon("file"), el("span", { class: "name" }, file.name), el("span", { class: "meta" }, formatSize(file.size))))));
}

function tile(tool) {
  const name = t(`tool_${tool.id}`);
  // Tools start from the files they work on.
  const go = async () => {
    await show("files");
    if (tool.run === "create") return createCodeDialog(currentFolder());
    // Sending starts from the files; receiving needs only the folder.
    const more = { history: [t("codes_history"), showHistory], transfer: [t("transfer_receive_files"), () => receiveFiles(currentFolder())] };
    toast(t(tool.hint, name), more[tool.run]);
  };
  return el("button", { type: "button", class: "tile", onclick: go },
    el("span", { class: "tile-icon" }, icon(tool.icon)), el("span", { class: "tile-name" }, name));
}

// --- Trash ----------------------------------------------------------------------

async function trashView() {
  const { items, days } = await invoke("trash_list");
  const run = async (work, done) => {
    try {
      const result = await work();
      if (done) toast(done(result));
    } catch (e) {
      toastError(e);
    }
    show("trash");
  };
  const empty = async () => {
    if (await confirm({ text: t("empty_trash_confirm"), yes: t("empty_trash"), danger: true })) run(() => invoke("trash_empty"));
  };
  const forever = async (item) => {
    if (await confirm({ text: t("delete_forever_confirm", item.name), yes: t("delete_forever"), danger: true }))
      run(() => invoke("trash_delete", { id: item.id }));
  };
  const restore = (item) => run(() => invoke("trash_restore", { id: item.id }), (path) => t("restored", path));
  return el("div", { class: "page" },
    el("div", { class: "page-head" }, el("h1", {}, t("trash")), items.length > 0 && button(t("empty_trash"), empty)),
    el("p", { class: "note" }, t("trash_note", days)),
    items.length === 0
      ? el("p", { class: "empty card" }, t("trash_empty"))
      : el("div", { class: "card rows" }, items.map((item) =>
          el("div", { class: "row" }, icon(item.isDir ? "folder" : "file"),
            el("span", { class: "name" }, item.name,
              el("span", { class: "meta sub", title: item.original }, `${t("deleted_from", item.original)} · ${formatTime(item.deletedAt)}`)),
            iconButton("restore", t("restore"), () => restore(item)),
            iconButton("delete", t("delete_forever"), () => forever(item))))));
}

// --- Settings -------------------------------------------------------------------

const themeChoice = () => localStorage.getItem("theme") ?? "system";

function applyTheme() {
  const choice = themeChoice();
  document.documentElement.dataset.theme = choice;
  // The title bar follows; null means the system's choice.
  getCurrentWindow().setTheme(choice === "system" ? null : choice).catch(() => {});
}

/** What FileKit works with besides itself: its own programs, and those installed on the computer. */
function engines({ ffmpeg, tesseract, libreoffice }) {
  const row = (name, texts, ...more) =>
    el("div", { class: "row" }, el("span", { class: "name" }, name,
      texts.filter(Boolean).map((text) => el("span", { class: "meta sub wrap" }, text))), more);
  // FileKit's own copy first; an installed one is used only without it.
  const found = (engine, name) => {
    if (engine.bundled) return engine.installed && t("plugin_installed", engine.installed);
    return engine.installed ? t("plugin_using_installed", engine.installed) : t("plugin_missing", name);
  };
  return [el("h2", { class: "label" }, t("plugins")),
    el("div", { class: "card rows" },
      row("FFmpeg", [t("plugin_ffmpeg"), found(ffmpeg, "FFmpeg")]),
      row("Tesseract", [t("plugin_ocr"), found(tesseract, "Tesseract")]),
      row("LibreOffice", [libreoffice ? t("plugin_office", libreoffice) : t("plugin_office_missing")],
        !libreoffice && [button(t("plugin_get"), getLibreOffice), button(t("check_again"), () => show("settings"))]))];
}

/** What FileKit keeps about the user's files, and a way to clear all of it. */
function privacy(usage) {
  const clear = async () => {
    if (!(await confirm({ title: t("clear_data_title"), text: t("clear_data_message"), yes: t("clear_data_confirm"), danger: true }))) return;
    try {
      await invoke("clear_data");
      localStorage.removeItem("signature");
      toast(t("clear_data_done"));
    } catch (e) {
      toastError(e);
    }
    if (page === "settings") show("settings");
  };
  const text = t("clear_data_summary", t("clear_data_history", usage.history), t("clear_data_recent", usage.recents),
    t("clear_data_trash", usage.trash, formatSize(usage.trashBytes)), formatSize(usage.temporaryBytes), t("clear_data_codes", usage.codes));
  return [el("h2", { class: "label" }, t("privacy")),
    el("div", { class: "card rows" },
      el("div", { class: "row" }, el("span", { class: "name" }, t("clear_data"), el("span", { class: "meta sub wrap" }, text)),
        button(t("clear"), clear)))];
}

async function settingsView() {
  const [version, found, usage] = await Promise.all([getVersion(), invoke("engines"), invoke("data_usage")]);
  const choices = (key, current, options) =>
    el("fieldset", { class: "card choices" }, el("legend", { class: "label" }, t(key === "lang" ? "language" : "theme")),
      options.map(([value, label]) =>
        el("label", {}, el("input", {
          type: "radio", name: key, value, checked: value === current,
          onchange: () => {
            localStorage.setItem(key, value);
            applyTheme();
            document.documentElement.lang = lang();
            show("settings");
          },
        }), label)));
  const keys = [["Ctrl+1 … Ctrl+4", ["home", "files", "history", "trash"].map((k) => t(k)).join(" / ")], ["Ctrl+C / Ctrl+X / Ctrl+V", `${t("copy")} / ${t("move")} / ${t("paste_here")}`],
    ["F2", t("rename")], ["Delete", t("delete")], ["Ctrl+N", t("new_folder")], ["Backspace", t("up")]];
  return el("div", { class: "page narrow" },
    el("h1", {}, t("settings")),
    choices("lang", langChoice(), [["system", t("follow_system")], ["en", "English"], ["id", "Bahasa Indonesia"]]),
    choices("theme", themeChoice(), [["system", t("follow_system")], ["light", t("light")], ["dark", t("dark")]]),
    engines(found),
    privacy(usage),
    el("section", { class: "card about" }, el("h2", { class: "label" }, t("shortcuts")),
      el("dl", {}, keys.map(([key, what]) => [el("dt", {}, key), el("dd", {}, what)]))),
    el("section", { class: "card about" }, el("h2", { class: "label" }, t("about")),
      el("p", {}, `FileKit · ${t("version", version)}`), el("p", { class: "note" }, t("offline"))));
}

// --- Start ----------------------------------------------------------------------

addEventListener("keydown", (event) => {
  if (document.querySelector("dialog[open]")) return;
  const go = (event.ctrlKey || event.metaKey) && { 1: "home", 2: "files", 3: "history", 4: "trash", ",": "settings" }[event.key];
  if (go) {
    event.preventDefault();
    show(go);
  } else if (page === "files" && !event.target.closest("input")) {
    filesKey(event);
  }
});
// The web view's own menu (Reload, Back …) makes no sense in an app.
addEventListener("contextmenu", (e) => !e.target.closest("input") && e.preventDefault());
addEventListener("refresh", () => show(page));

listen("jobs", ({ payload }) => {
  showActive(payload.active);
  if (!payload.finished) return;
  announce(payload.finished);
  if (page === "files") reload();
  else if (page === "home" || page === "history") show(page);
});

listen("close-blocked", async () => {
  if (document.querySelector("dialog[open]")) return;
  if (await confirm({ title: t("quit_title"), text: t("quit_text"), yes: t("quit_confirm"), no: t("quit_wait") })) invoke("cancel_and_quit");
});

document.documentElement.lang = lang();
applyTheme();
show("home");
invoke("active_jobs").then(showActive);
