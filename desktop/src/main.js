import { invoke } from "@tauri-apps/api/core";

const $ = (id) => document.getElementById(id);
const listEl = $("list");
const pathEl = $("path");
const emptyEl = $("empty");
const errorEl = $("error");

let current = null;

function formatSize(bytes) {
  if (bytes < 1024) return `${bytes} B`;
  const units = ["KB", "MB", "GB", "TB"];
  let value = bytes / 1024;
  let i = 0;
  while (value >= 1024 && i < units.length - 1) {
    value /= 1024;
    i++;
  }
  return `${value.toFixed(1)} ${units[i]}`;
}

function render(entries) {
  listEl.replaceChildren(
    ...entries.map((entry) => {
      const li = document.createElement("li");
      li.className = entry.is_dir ? "dir" : "file";
      const name = document.createElement("span");
      name.className = "name";
      name.textContent = `${entry.is_dir ? "📁" : "📄"}  ${entry.name}`;
      const meta = document.createElement("span");
      meta.className = "meta";
      meta.textContent = entry.is_dir ? "Folder" : formatSize(entry.size);
      li.append(name, meta);
      if (entry.is_dir) li.addEventListener("dblclick", () => open(entry.path));
      // TODO: context menu (copy, move, delete, compress, convert)
      return li;
    }),
  );
  emptyEl.hidden = entries.length > 0;
}

async function open(path) {
  errorEl.hidden = true;
  try {
    const listing = await invoke("list_dir", { path });
    current = listing;
    pathEl.textContent = listing.path;
    $("up").disabled = !listing.parent;
    render(listing.entries);
  } catch (err) {
    errorEl.textContent = String(err);
    errorEl.hidden = false;
  }
}

$("up").addEventListener("click", () => {
  if (current?.parent) open(current.parent);
});

invoke("home_dir").then(open);
