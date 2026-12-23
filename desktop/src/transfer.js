// Sends files to a device on the same network, or receives them (nearby.rs, spec/TRANSFER.md).
// One device shows a code, the other reads it; the connection lives as long as this dialog.
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { copy } from "./codes.js";
import { reload } from "./files.js";
import { errorText, formatSize, has, t } from "./i18n.js";
import { button, el, show, toastError } from "./ui.js";

const problemText = (e) => (has(`transfer_error_${e.code}`) ? t(`transfer_error_${e.code}`) : errorText(e));

export const sendFiles = (files) => open({ title: t("transfer_send_files"), paths: files.map((f) => f.path),
  what: files.length === 1 ? files[0].name : t("transfer_items", files.length) });

export const receiveFiles = (folder) => open({ title: t("transfer_receive_files"), paths: [], folder, what: t("transfer_into", folder) });

async function open({ title, paths, folder, what }) {
  const body = el("div", { class: "transfer" });
  const dialog = el("dialog", { class: "dialog sheet" }, el("h2", {}, title), body);
  let id = null; // of the transfer that is shown; steps of earlier ones are ignored
  let early = []; // a step can come before the answer that says its number

  const screen = (content, actions) => {
    body.replaceChildren(...content.filter(Boolean), el("div", { class: "actions" }, actions));
    ["[data-focus]", ".primary", "button"].map((what) => body.querySelector(what)).find(Boolean)?.focus();
  };
  const note = (text) => el("p", { class: "note" }, text);
  const close = (label = t("close")) => button(label, () => dialog.close());
  const cancel = () => button(t("cancel"), () => { screen([note(t("transfer_stopping"))], []); invoke("nearby_stop").catch(toastError); });

  async function begin(code) {
    screen([note(t(code ? "transfer_connecting" : "transfer_preparing"))], [cancel()]);
    id = null;
    early = [];
    try {
      id = await invoke("nearby_start", { paths, folder, code });
      early.forEach(step);
    } catch (e) {
      screen([el("p", {}, errorText(e))], [close()]);
    }
  }

  function first(problem) {
    const input = el("input", { class: "input", "aria-label": t("transfer_type_code"), placeholder: t("transfer_type_hint"),
      spellcheck: "false", autocomplete: "off", "data-focus": true });
    const form = el("form", { class: "transfer-code" }, input, el("button", { class: "btn" }, t("transfer_connect")));
    form.addEventListener("submit", (event) => {
      event.preventDefault();
      if (input.value.trim()) begin(input.value);
    });
    screen([
      el("p", {}, what),
      problem && el("p", { class: "problem", role: "alert" }, problem),
      note(t("transfer_how")),
      button(t("transfer_show_code"), () => begin(null), "primary"),
      note(t("transfer_or_type_here")),
      form,
      note(t("transfer_same_network")),
    ], [close()]);
  }

  const steps = {
    code: ({ text, svg }) => screen([
      el("p", {}, t(folder ? "transfer_code_receive" : "transfer_code_send")),
      el("img", { class: "code-preview", alt: t("transfer_code_picture"), src: `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}` }),
      note(t("transfer_or_type")),
      el("p", { class: "transfer-text" }, text.replace("FILEKIT:", "").match(/.{1,4}/g).join(" ")),
      note(t("transfer_code_secret")),
    ], [button(t("codes_copy"), () => copy(text)), cancel()]),
    linked: () => screen([note(t(folder ? "transfer_waiting_offer" : "transfer_asking"))], [cancel()]),
    offer: ({ device, names, count, bytes }) => {
      const answer = (yes) => () => {
        screen([note(t("transfer_connecting"))], [cancel()]);
        invoke("nearby_answer", { yes }).catch(toastError);
      };
      screen([
        el("p", {}, t("transfer_accept_title", device)),
        note(`${t("transfer_files", count)} · ${formatSize(bytes)}`),
        el("ul", { class: "transfer-names" }, names.map((name) => el("li", {}, name)), count > names.length && el("li", {}, t("transfer_more", count - names.length))),
        note(what),
      ], [button(t("transfer_refuse"), answer(false)), button(t("transfer_accept"), answer(true), "primary")]);
    },
    progress: ({ moved, total }) => {
      if (!body.querySelector("progress")) {
        screen([el("p", {}, t(folder ? "transfer_receiving" : "transfer_sending")), el("progress", { max: "1" }), note("")], [cancel()]);
      }
      body.querySelector("progress").value = total ? moved / total : 1;
      body.querySelector(".note").textContent = `${formatSize(moved)} / ${formatSize(total)}`;
    },
    done: ({ whole, count, results }) => {
      screen([
        el("p", {}, t(folder ? "transfer_received" : "transfer_sent", whole)),
        count > whole && el("p", { class: "problem" }, t("transfer_left_out", count - whole)),
      ], [results.length > 0 && button(t("reveal"), () => invoke("reveal_path", { path: results[0] }).catch(toastError)), close()].filter(Boolean));
      if (folder) reload();
    },
    failed: (e) => {
      if (folder) reload();
      first(e.code === "cancelled" ? null : [problemText(e), e.results.length > 0 && t("transfer_kept")].filter(Boolean).join(" "));
    },
  };
  const step = (event) => {
    if (id === null) early.push(event);
    else if (event.id === id) steps[event.kind](event);
  };

  const forget = await listen("nearby", ({ payload }) => step(payload));
  // Escape must not end a transfer by accident.
  dialog.addEventListener("cancel", (event) => body.querySelector("progress") && event.preventDefault());
  dialog.addEventListener("close", () => { forget(); invoke("nearby_stop").catch(toastError); });
  show(dialog);
  first();
}
