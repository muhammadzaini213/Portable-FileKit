// Running jobs (the strip at the bottom of every page), job texts and the history page.
import { invoke } from "@tauri-apps/api/core";
import { icon } from "./icons.js";
import { errorText, formatTime, has, t } from "./i18n.js";
import { button, confirm, el, iconButton, toast, toastError } from "./ui.js";

// Made codes have no input files: their count is an option.
export const jobTitle = (r) =>
  (has(`job_${r.kind}`) ? t(`job_${r.kind}`, r.kind === "codes" ? Number(r.options?.count ?? 0) : r.inputs.length) : r.kind);

const jobState = (r) =>
  r.state === "done" && r.errors.length ? t("job_with_errors", r.errors.length) : t(`state_${r.state}`);

const baseName = (path) => path.split(/[\\/]/).filter(Boolean).pop() ?? path;

const strip = document.getElementById("jobs");
const cards = new Map();

/** Updates cards in place, so the progress bars and the focus do not jump. */
export function showActive(jobs) {
  const ids = new Set(jobs.map((j) => j.record.id));
  for (const [id, card] of cards) {
    if (!ids.has(id)) {
      card.root.remove();
      cards.delete(id);
    }
  }
  for (const { record, progress } of jobs) {
    let card = cards.get(record.id);
    if (!card) {
      const title = el("strong");
      const detail = el("span", { class: "meta" });
      const bar = el("progress", { max: "1", value: "0" });
      const cancel = button(t("cancel_job"), () => {
        cancel.disabled = true;
        invoke("cancel_job", { id: record.id });
      });
      card = { root: el("div", { class: "job" }, el("div", { class: "job-text" }, title, detail, bar), cancel), title, detail, bar, cancel };
      cards.set(record.id, card);
      strip.append(card.root);
    }
    card.title.textContent = jobTitle(record);
    card.cancel.textContent = t("cancel_job");
    card.bar.value = progress?.overall ?? 0;
    card.detail.textContent = progress
      ? t("job_progress", progress.fileIndex + 1, progress.fileCount, progress.fileName)
      : t(`state_${record.state}`);
  }
  strip.hidden = jobs.length === 0;
}

export function announce(record) {
  if (record.state === "cancelled") return;
  const problem = record.errors[0];
  let text = `${jobTitle(record)}: ${jobState(record)}`;
  if (problem) text += ` — ${problem.file ? `${problem.file}: ` : ""}${errorText(problem)}`;
  toast(text);
}

export async function historyView() {
  const records = await invoke("history");
  const done = records.filter((r) => r.state !== "queued" && r.state !== "running");
  const clear = async () => {
    if (await confirm({ text: t("clear_history_confirm"), yes: t("clear_history") })) {
      await invoke("clear_history");
      dispatchEvent(new Event("refresh"));
    }
  };
  return el("div", { class: "page" },
    el("div", { class: "page-head" }, el("h1", {}, t("history")), done.length > 0 && button(t("clear_history"), clear)),
    records.length === 0
      ? el("p", { class: "empty card" }, t("history_empty"))
      : el("div", { class: "card rows" }, records.map(historyRow)));
}

function historyRow(r) {
  const state = r.state === "failed" ? "err" : r.state === "done" && !r.errors.length ? "ok" : "";
  const mark = r.state === "failed" || r.errors.length ? "error" : r.state === "cancelled" ? "close" : r.state === "done" ? "check" : "history";
  return el("details", { class: "history" },
    el("summary", {}, el("span", { class: `mark ${state}` }, icon(mark)),
      el("span", { class: "name" }, jobTitle(r)),
      el("span", { class: "meta" }, `${jobState(r)} · ${formatTime(r.createdAt)}`)),
    el("div", { class: "history-body" },
      r.options.destination && el("p", { class: "mono" }, t("job_to", r.options.destination)),
      r.outputs.length > 0 && [el("h3", {}, t("job_outputs")), r.outputs.map((path) =>
        el("div", { class: "output" }, el("span", { class: "name", title: path }, baseName(path)),
          iconButton("folder", t("reveal"), () => invoke("reveal_path", { path }).catch(toastError))))],
      r.errors.length > 0 && [el("h3", {}, t("job_errors")), r.errors.map((e) =>
        el("p", { class: "err" }, `${e.file ? `${e.file}: ` : ""}${errorText(e)}`))]));
}
