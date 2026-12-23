// The Files page: places, path, folder listing with multi-select, and copy/move by paste.
import { invoke } from "@tauri-apps/api/core";
import { archiveTools } from "./archives.js";
import { compressTools } from "./compress.js";
import { renameMany } from "./rename.js";
import { folderTools } from "./folders.js";
import { icon } from "./icons.js";
import { errorText, formatSize, formatTime, t } from "./i18n.js";
import { frameTools } from "./frames.js";
import { imageTools } from "./images.js";
import { mediaTools } from "./media.js";
import { metadataTools } from "./metadata.js";
import { officeTools } from "./office.js";
import { ocrTools } from "./ocr.js";
import { codeTools } from "./codes.js";
import { scanTools } from "./scan.js";
import { pdfTools } from "./pdf.js";
import { askName, button, confirm, el, iconButton, openMenu, toast, toastError } from "./ui.js";
import { receiveFiles, sendFiles } from "./transfer.js";
import { canView, openViewer, openWith } from "./viewer.js";

const state = {
  listing: null,
  selected: new Set(),
  /** Index of the last clicked row: where Shift+click starts. */
  anchor: 0,
  /** { paths, move } waiting for "Paste here". */
  pending: null,
  places: null,
  scroll: 0,
};

/** The tools for the selected files. Compress is among the tools of images and of PDFs; it is one tool for all of them. */
const tools = () => {
  const files = chosen();
  const all = [...imageTools(files), ...pdfTools(files), ...mediaTools(files), ...frameTools(files), ...compressTools(files), ...officeTools(files), ...ocrTools(files), ...scanTools(files), ...codeTools(files), ...metadataTools(files), ...folderTools(files), ...archiveTools(files)];
  const compress = all.findIndex(([id]) => id === "tool_compress");
  return all.filter(([id], i) => id !== "tool_compress" || i === compress);
};

let ui; // elements of the page while it is shown

export async function filesView() {
  state.places ??= await invoke("places");
  const list = el("ul", { class: "list", role: "listbox", "aria-multiselectable": "true", tabindex: "0", "aria-label": t("files") });
  ui = {
    list,
    path: el("input", { class: "path", "aria-label": t("path"), spellcheck: "false", autocomplete: "off" }),
    up: iconButton("back", t("up"), goUp),
    places: el("nav", { class: "places", "aria-label": t("files") }),
    message: el("p", { class: "empty" }),
    bar: el("div", { class: "bar", hidden: true }),
    scroller: el("div", { class: "scroller" }),
  };
  ui.scroller.append(list, ui.message);
  ui.path.addEventListener("keydown", (e) => {
    if (e.key === "Enter") open(ui.path.value.trim());
    if (e.key === "Escape") { ui.path.value = state.listing?.path ?? ""; list.focus(); }
    e.stopPropagation();
  });
  ui.scroller.addEventListener("scroll", () => (state.scroll = ui.scroller.scrollTop));
  ui.scroller.addEventListener("click", (e) => !e.target.closest("li") && select([]));
  ui.scroller.addEventListener("contextmenu", (e) => {
    e.preventDefault();
    if (!e.target.closest("li")) select([]);
    folderMenu(e);
  });
  const page = el("div", { class: "files-page" }, ui.places,
    el("div", { class: "files-main" },
      el("div", { class: "path-row" }, ui.up, ui.path, iconButton("new_folder", t("new_folder"), newFolder)),
      ui.scroller, ui.bar));

  const start = state.listing?.path ?? state.places[0]?.path ?? "/";
  const top = state.scroll;
  await open(start, { keep: true });
  requestAnimationFrame(() => { ui.scroller.scrollTop = top; list.focus({ preventScroll: true }); });
  return page;
}

/** Shows a folder. With `keep`, items that are still there stay selected. */
async function open(path, { keep = false } = {}) {
  try {
    state.listing = await invoke("list_dir", { path });
    const there = new Set(state.listing.entries.map((e) => e.path));
    state.selected = new Set(keep ? [...state.selected].filter((p) => there.has(p)) : []);
    if (!keep) { state.anchor = 0; state.scroll = 0; }
    ui.failed = null;
  } catch (e) {
    // Keep the old folder on screen; without one, show the reason.
    if (state.listing) toastError(e);
    else ui.failed = errorText(e);
    render();
    return;
  }
  render();
  if (!keep) ui.scroller.scrollTop = 0;
}

/** The folder that Files shows, where new files such as made codes go. */
export const currentFolder = () => state.listing?.path ?? state.places?.[0]?.path;

export const reload = () => state.listing && ui?.list.isConnected && open(state.listing.path, { keep: true });

function goUp() {
  if (state.listing?.parent) open(state.listing.parent);
}

const entries = () => state.listing?.entries ?? [];
const chosen = () => entries().filter((e) => state.selected.has(e.path));

function render() {
  const { listing } = state;
  ui.path.value = listing?.path ?? "";
  ui.up.disabled = !listing?.parent;
  ui.places.replaceChildren(...placeButtons());
  ui.list.replaceChildren(...entries().map(row));
  ui.message.textContent = ui.failed ?? t("empty_folder");
  ui.message.hidden = entries().length > 0;
  showSelection();
}

function placeButtons() {
  const drives = state.places.filter((p) => p.kind === "drive");
  const folders = state.places.filter((p) => p.kind !== "drive");
  const make = (p) =>
    el("button", { type: "button", class: "place", "aria-current": p.path === state.listing?.path && "location", title: p.path, onclick: () => open(p.path) },
      icon(p.kind === "home" ? "home" : "folder"), el("span", {}, p.kind === "drive" ? p.name : t(`place_${p.kind}`)));
  return [...folders.map(make), drives.length > 0 && el("span", { class: "label" }, t("drives")), ...drives.map(make)].filter(Boolean);
}

function row(entry, index) {
  const meta = entry.is_dir ? t("folder") : formatSize(entry.size);
  return el("li", {
    role: "option",
    onclick: (e) => click(e, index),
    ondblclick: () => activate(entry),
    oncontextmenu: (e) => { if (!state.selected.has(entry.path)) { state.anchor = index; select([entry.path]); } itemMenu(e); },
  },
    icon(entry.is_dir ? "folder" : "file"),
    el("span", { class: "name", title: entry.name }, entry.name, entry.is_link && el("span", { class: "tag" }, t("link"))),
    el("span", { class: "meta date" }, entry.modified ? formatTime(entry.modified * 1000) : ""),
    el("span", { class: "meta size" }, meta));
}

function click(event, index) {
  const path = entries()[index].path;
  if (event.shiftKey) {
    const [a, b] = [Math.min(state.anchor, index), Math.max(state.anchor, index)];
    return select(entries().slice(a, b + 1).map((e) => e.path));
  }
  state.anchor = index;
  if (event.ctrlKey || event.metaKey) {
    const next = new Set(state.selected);
    if (!next.delete(path)) next.add(path);
    return select(next);
  }
  select([path]);
}

function select(paths) {
  state.selected = new Set(paths);
  showSelection();
}

function showSelection() {
  [...ui.list.children].forEach((li, i) => {
    li.setAttribute("aria-selected", state.selected.has(entries()[i].path));
  });
  const n = state.selected.size;
  const { pending } = state;
  ui.bar.hidden = !pending && n === 0;
  if (pending) {
    ui.bar.replaceChildren(
      iconButton("close", t("cancel"), cancelPaste),
      el("strong", {}, t(pending.move ? "paste_move" : "paste_copy", pending.paths.length)),
      button(t("paste_here"), paste, "on-gold"));
  } else if (n > 0) {
    ui.bar.replaceChildren(
      iconButton("close", t("close"), () => select([])),
      el("strong", {}, t("selected", n)),
      el("div", { class: "bar-tools" },
        ...tools().map(([image, label, run]) => iconButton(image, label, run)),
        iconButton("copy", t("copy"), () => pick(false)),
        iconButton("move", t("move"), () => pick(true)),
        iconButton("edit", t("rename"), rename),
        iconButton("delete", t("delete"), remove)));
  }
}

function activate(entry) {
  if (entry.is_dir) open(entry.path);
  else if (canView(entry)) openViewer(entry, entries());
  else openWith(entry.path);
}

// --- Actions ------------------------------------------------------------------

function newFolder() {
  if (!state.listing) return;
  askName({
    title: t("new_folder"),
    submit: async (name) => {
      const path = await invoke("new_folder", { parent: state.listing.path, name });
      await open(state.listing.path);
      reselect(path);
    },
  });
}

function rename() {
  const items = chosen();
  if (items.length > 1) {
    return renameMany(items, async (paths) => {
      await open(state.listing.path, { keep: true });
      select(paths);
    });
  }
  const [entry] = items;
  if (!entry) return;
  askName({
    title: t("rename"),
    value: entry.name,
    submit: async (name) => {
      const path = await invoke("rename_item", { path: entry.path, name });
      await open(state.listing.path, { keep: true });
      reselect(path);
    },
  });
}

function reselect(path) {
  const index = entries().findIndex((e) => e.path === path);
  if (index < 0) return;
  state.anchor = index;
  select([path]);
  ui.list.children[index].scrollIntoView({ block: "nearest" });
}

async function remove() {
  const paths = [...state.selected];
  if (!paths.length || !(await confirm({ text: t("delete_confirm", paths.length), yes: t("delete") }))) return;
  const failed = await invoke("trash_items", { paths });
  if (failed.length) toastError(failed[0][1]);
  else toast(t("moved_to_trash"));
  reload();
}

function pick(move) {
  if (!state.selected.size) return;
  state.pending = { paths: [...state.selected], move };
  select([]);
}

function cancelPaste() {
  state.pending = null;
  showSelection();
}

async function paste() {
  if (!state.pending || !state.listing) return;
  const { paths, move } = state.pending;
  state.pending = null;
  showSelection();
  await invoke("transfer", { sources: paths, destination: state.listing.path, moveItems: move }).catch(toastError);
}

function itemMenu(event) {
  event.preventDefault();
  event.stopPropagation();
  const items = chosen();
  const one = items.length === 1 ? items[0] : null;
  const fitting = tools();
  openMenu(event.clientX, event.clientY, [
    ...(one ? [[one.is_dir ? "folder" : "file", t("open"), () => activate(one)],
      ["folder", t("reveal"), () => invoke("reveal_path", { path: one.path }).catch(toastError)], null] : []),
    ...(fitting.length ? [...fitting, null] : []),
    ...(one && canView(one) ? [["open_with", t("open_with"), () => openWith(one.path)], null] : []),
    ["copy", t("copy"), () => pick(false)],
    ["move", t("move"), () => pick(true)],
    ["edit", t("rename"), rename],
    ["tool_transfer", t("transfer_send"), () => sendFiles(chosen())],
    null,
    ["delete", t("delete"), remove],
  ]);
}

function folderMenu(event) {
  openMenu(event.clientX, event.clientY, [
    ["new_folder", t("new_folder"), newFolder],
    ["tool_transfer", t("transfer_receive_here"), () => receiveFiles(state.listing.path)],
    ...(state.pending ? [["paste", t("paste_here"), paste]] : []),
    ["select_all", t("select_all"), () => select(entries().map((e) => e.path))],
  ]);
}

/** Keys while the Files page is shown and no dialog or text field has them. */
export function filesKey(event) {
  const ctrl = event.ctrlKey || event.metaKey;
  const key = event.key.length === 1 ? event.key.toLowerCase() : event.key;
  const last = entries().length - 1;
  const goTo = (index) => {
    if (last < 0) return;
    const next = Math.max(0, Math.min(last, index));
    state.anchor = next;
    select([entries()[next].path]);
    ui.list.children[next].scrollIntoView({ block: "nearest" });
  };
  const from = state.selected.size ? state.anchor : -1;
  const action = ctrl
    ? { a: () => select(entries().map((e) => e.path)), c: () => pick(false), x: () => pick(true), v: paste, n: newFolder, l: () => ui.path.select() }[key]
    : {
        ArrowDown: () => goTo(from + 1),
        ArrowUp: () => goTo(from < 0 ? last : from - 1),
        Home: () => goTo(0),
        End: () => goTo(last),
        Enter: () => chosen().length === 1 && activate(chosen()[0]),
        Backspace: goUp,
        F2: rename,
        F5: reload,
        Delete: remove,
        Escape: () => (state.pending ? cancelPaste() : select([])),
      }[key];
  // Enter on a focused button must press the button.
  if (!action || (key === "Enter" && event.target.closest("button"))) return;
  event.preventDefault();
  action();
}
