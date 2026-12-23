// QR codes and barcodes: read them from pictures, and make them (codes.rs, spec/CODES.md).
// What a code holds is shown first; a link opens only after its whole address was shown.
import { invoke } from "@tauri-apps/api/core";
import { radio, sheet, start, toggle } from "./forms.js";
import { errorText, t } from "./i18n.js";
import { fitting, isImage } from "./kinds.js";
import { button, el, toast } from "./ui.js";

const LABELS = {
  ean13: "EAN-13", ean8: "EAN-8", upca: "UPC-A", upce: "UPC-E", code128: "Code 128", code39: "Code 39", code93: "Code 93",
  itf: "ITF", codabar: "Codabar", datamatrix: "Data Matrix", pdf417: "PDF417", aztec: "Aztec",
};
export const codeLabel = (format) => (format === "qr" ? t("code_qr") : LABELS[format] ?? format);

/** The tool for the pictures among `files`, as a menu item. */
export function codeTools(files) {
  const [mine] = fitting(files, isImage, "images");
  return mine.length ? [["tool_read_codes", t("tool_read_codes"), () => readCodes(mine)]] : [];
}

async function readCodes(files) {
  toast(t("codes_reading"));
  try {
    showFound(await invoke("codes_read", { paths: files.map((f) => f.path) }));
  } catch (e) {
    toast(errorText(e));
  }
}

export async function copy(text) {
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    const area = el("textarea", {}, text);
    document.body.append(area);
    area.select();
    document.execCommand("copy");
    area.remove();
  }
  toast(t("codes_copied"));
}

// --- What a code holds ---------------------------------------------------------

/** Fields of "A:b;C:d;;" with backslash escapes, as in WIFI: and MECARD:. */
function fields(body) {
  const out = [];
  let key = "", value = "", inValue = false;
  for (let i = 0; i < body.length; i++) {
    const c = body[i];
    if (c === "\\" && i + 1 < body.length) { inValue ? (value += body[++i]) : (key += body[++i]); }
    else if (c === ":" && !inValue) inValue = true;
    else if (c === ";") { if (key) out.push([key.toUpperCase(), value]); key = ""; value = ""; inValue = false; }
    else if (inValue) value += c;
    else key += c;
  }
  if (key) out.push([key.toUpperCase(), value]);
  return out;
}

/** As Codes.classify on Android. */
export function classify(text) {
  const s = text.trim();
  const lower = s.toLowerCase();
  if (lower.startsWith("http://") || lower.startsWith("https://")) return { kind: "link", url: s };
  if (lower.startsWith("wifi:")) {
    const f = Object.fromEntries(fields(s.slice(5)));
    return { kind: "wifi", ssid: f.S ?? "", password: f.P ?? "", security: f.T || "nopass", hidden: (f.H ?? "").toLowerCase() === "true" };
  }
  if (lower.startsWith("begin:vcard")) {
    const lines = s.split(/\r?\n/);
    const values = (key) => lines.filter((l) => l.split(":")[0].split(";")[0].toUpperCase() === key)
      .map((l) => l.slice(l.indexOf(":") + 1).replace(/\\n/gi, "\n").replace(/\\([,;\\])/g, "$1"));
    return { kind: "contact", name: values("FN")[0] ?? "", phones: values("TEL"), emails: values("EMAIL"), org: values("ORG")[0] ?? "" };
  }
  if (lower.startsWith("mecard:")) {
    const f = fields(s.slice(7));
    const name = (f.find(([k]) => k === "N")?.[1] ?? "").split(",").reverse().join(" ").trim();
    return { kind: "contact", name, phones: f.filter(([k]) => k === "TEL").map(([, v]) => v), emails: f.filter(([k]) => k === "EMAIL").map(([, v]) => v), org: "" };
  }
  if (lower.startsWith("mailto:")) {
    const [to, query = ""] = s.slice(7).split("?");
    const q = Object.fromEntries(query.split("&").filter(Boolean).map((p) => [p.split("=")[0].toLowerCase(), safeDecode(p.split("=")[1] ?? "")]));
    return { kind: "email", to: safeDecode(to), subject: q.subject ?? "", body: q.body ?? "" };
  }
  if (lower.startsWith("tel:")) return { kind: "phone", number: s.slice(4) };
  return { kind: "text" };
}

function safeDecode(s) {
  try { return decodeURIComponent(s); } catch { return s; }
}

/** A vCard for "Save as contact": a .vcf file next to the pictures is what a computer can do with it. */
const vcard = (c) => ["BEGIN:VCARD", "VERSION:3.0", `FN:${c.name}`, c.org && `ORG:${c.org}`, ...c.phones.map((p) => `TEL:${p}`),
  ...c.emails.map((m) => `EMAIL:${m}`), "END:VCARD"].filter(Boolean).join("\n");

function card(found) {
  const content = classify(found.text);
  const shown = {
    wifi: () => t("codes_wifi_line", content.ssid, content.security === "nopass" ? t("codes_wifi_open") : content.security, content.password || "–"),
    contact: () => [content.name, content.org, ...content.phones, ...content.emails].filter(Boolean).join("\n"),
    email: () => [content.to, content.subject, content.body].filter(Boolean).join("\n"),
  }[content.kind]?.() ?? found.text;
  const actions = [];
  if (content.kind === "link") actions.push(button(t("codes_open_link"), () => openLink(content.url)));
  if (content.kind === "wifi" && content.password) actions.push(button(t("codes_copy_password"), () => copy(content.password)));
  if (content.kind === "contact") actions.push(button(t("codes_copy_contact"), () => copy(vcard(content))));
  if (content.kind === "email") actions.push(button(t("codes_copy_address"), () => copy(content.to)));
  if (content.kind === "phone") actions.push(button(t("codes_copy_number"), () => copy(content.number)));
  actions.push(button(t("codes_copy"), () => copy(found.text)));
  return el("div", { class: "card code-found" },
    el("p", { class: "code-format" }, codeLabel(found.format)),
    el("pre", { class: "code-text" }, shown),
    el("div", { class: "chips" }, actions));
}

function openLink(url) {
  const dialog = sheet({
    title: t("codes_open_link_title"),
    body: [el("p", { class: "code-text" }, url)],
    yes: t("codes_open_link"),
    submit: async () => {
      try { await invoke("codes_open_link", { url }); } catch (e) { return errorText(e); }
    },
  });
  return dialog;
}

export function showFound(found) {
  if (!found.length) return toast(t("codes_none"));
  sheet({ title: t("codes_found", found.length), body: found.map(card) });
}

export async function showHistory() {
  const items = await invoke("codes_history");
  if (!items.length) return toast(t("codes_history_empty"));
  const when = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" });
  const dialog = sheet({
    title: t("codes_history"),
    body: [
      el("div", { class: "card rows" }, items.map((item) =>
        el("button", { type: "button", class: "row", onclick: () => { dialog.close(); showFound([item]); } },
          el("span", { class: "name" }, item.text.slice(0, 120)),
          el("span", { class: "meta" }, `${codeLabel(item.format)} · ${when.format(new Date(item.time))}`)))),
      el("div", { class: "chips" }, button(t("codes_clear_history"), async () => { await invoke("codes_forget"); dialog.close(); })),
    ],
  });
}

// --- Making codes ----------------------------------------------------------------

const DARKS = [["#000000", "colour_black"], ["#1b3a6b", "colour_navy"], ["#1e5631", "colour_green"], ["#7a1f1f", "colour_maroon"], ["#fed001", "colour_gold"]];
const LIGHTS = [["#ffffff", "colour_white"], ["#fff6c2", "colour_cream"], ["#ececea", "colour_grey"], ["#000000", "colour_black"]];
const FORMATS = ["qr", "ean13", "ean8", "upca", "code128", "code39"];
const KINDS = ["text", "link", "wifi", "contact", "email", "phone"];

const escWifi = (s) => s.replace(/([\\;,:"])/g, "\\$1");
const escCard = (s) => s.replace(/\\/g, "\\\\").replace(/;/g, "\\;").replace(/,/g, "\\,").replace(/\n/g, "\\n");
const pct = (s) => encodeURIComponent(s).replace(/[!'()*]/g, (c) => `%${c.charCodeAt(0).toString(16).toUpperCase()}`);

/** The content of one QR code from the form, as Codes.wifi, .contact, .email, .phone and .link. */
function content(kind, f) {
  const v = (name) => (f.get(name) ?? "").toString();
  switch (kind) {
    case "link": { const u = v("url").trim(); return !u ? "" : /^[a-z][a-z0-9+.-]*:/i.test(u) ? u : `https://${u}`; }
    case "wifi": {
      if (!v("ssid")) return "";
      const type = v("password") ? v("security") : "nopass";
      return `WIFI:T:${type};S:${escWifi(v("ssid"))};${type === "nopass" ? "" : `P:${escWifi(v("password"))};`}${f.get("hidden") ? "H:true;" : ""};`;
    }
    case "contact": {
      if (!v("name").trim()) return "";
      const name = escCard(v("name").trim());
      return ["BEGIN:VCARD", "VERSION:3.0", `N:${name};;;;`, `FN:${name}`, v("org").trim() && `ORG:${escCard(v("org").trim())}`,
        v("phone").trim() && `TEL:${escCard(v("phone").trim())}`, v("email").trim() && `EMAIL:${escCard(v("email").trim())}`, "END:VCARD"]
        .filter(Boolean).join("\n");
    }
    case "email": {
      if (!v("email").trim()) return "";
      const q = [v("subject") && `subject=${pct(v("subject"))}`, v("body") && `body=${pct(v("body"))}`].filter(Boolean);
      return `mailto:${v("email").trim()}${q.length ? `?${q.join("&")}` : ""}`;
    }
    case "phone": return v("phone").trim() ? `tel:${v("phone").replace(/[^0-9+*#]/g, "")}` : "";
    default: return v("text");
  }
}

const problemText = (e) => ({
  code_empty: () => t("codes_problem_empty"),
  empty: () => t("codes_problem_empty"),
  digits: () => t("codes_problem_digits"),
  length: () => t("codes_problem_length", Number(e.detail), Number(e.detail) + 1),
  check: () => t("codes_problem_check", e.detail),
  chars: () => t("codes_problem_chars", e.detail),
}[e.code]?.() ?? t("codes_problem_too_long"));

/** Make codes into `folder`; `done` runs once the job was started. */
export function createCodeDialog(folder) {
  const input = (name, label, props = {}) =>
    el("label", { class: "field" }, label, el(props.rows ? "textarea" : "input", { class: "input", name, spellcheck: "false", autocomplete: "off", ...props }));
  const groups = {
    text: [input("text", t("codes_text"), { rows: 2 })],
    link: [input("url", t("codes_url"))],
    wifi: [input("ssid", t("codes_ssid")), input("password", t("codes_password")),
      el("div", { class: "options" }, [["WPA", "WPA"], ["WEP", "WEP"], ["nopass", t("codes_wifi_open")]].map(([v, l]) => radio("security", v, l, null, v === "WPA"))),
      el("div", { class: "options" }, toggle("hidden", t("codes_hidden"), null, false))],
    contact: [input("name", t("codes_name")), input("phone", t("codes_phone")), input("email", t("codes_email_to")), input("org", t("codes_org"))],
    email: [input("email", t("codes_email_to")), input("subject", t("codes_subject")), input("body", t("codes_body"), { rows: 2 })],
    phone: [input("phone", t("codes_phone"))],
  };
  // One element can only be in one place: the e-mail and phone fields are made for each kind.
  const fieldsBox = el("div", { class: "fields" });
  const number = input("number", t("codes_number"));
  const listBox = el("div", {}, input("list", t("codes_list_hint"), { rows: 5 }), el("div", { class: "options" }, toggle("csv", t("codes_csv"), null, false)));
  const kindBox = el("div", { class: "chips code-kinds" });
  let kind = "text";
  KINDS.forEach((k) => kindBox.append(button(t(`codes_type_${k}`), () => { kind = k; refresh(); }, k === kind ? "on" : "")));
  const preview = el("img", { class: "code-preview", alt: "" });
  const warn = el("p", { class: "problem code-warn" }, t("codes_low_contrast"));
  const status = el("p", { class: "problem code-problem", role: "alert" });
  const eccBox = el("div", {}, el("h3", { class: "label" }, t("codes_ecc")),
    el("div", { class: "options row-options" }, [["L", "L 7 %"], ["M", "M 15 %"], ["Q", "Q 25 %"], ["H", "H 30 %"]].map(([v, l]) => radio("ecc", v, l, null, v === "M"))));
  const body = [
    el("h3", { class: "label" }, t("codes_kind")),
    el("div", { class: "options row-options" }, FORMATS.map((f) => radio("format", f, f === "qr" ? t("code_qr") : LABELS[f], null, f === "qr"))),
    el("h3", { class: "label" }, t("codes_content")),
    kindBox, fieldsBox,
    el("div", { class: "options" }, toggle("many", t("codes_many"), null, false)),
    status, preview, eccBox,
    el("h3", { class: "label" }, t("codes_size")),
    el("div", { class: "options row-options" }, [300, 600, 1200, 2400].map((s) => radio("size", String(s), `${s} px`, null, s === 600))),
    el("h3", { class: "label" }, t("codes_dark")),
    el("div", { class: "options row-options" }, DARKS.map(([v, l], i) => radio("dark", v, t(l), null, i === 0))),
    el("h3", { class: "label" }, t("codes_light")),
    el("div", { class: "options row-options" }, LIGHTS.map(([v, l], i) => radio("light", v, t(l), null, i === 0))),
    warn,
    el("h3", { class: "label" }, t("codes_save_as")),
    el("div", { class: "options row-options" }, ["png", "svg", "pdf"].map((v) => radio("file", v, v.toUpperCase(), null, v === "png"))),
  ];

  const form = () => dialog.querySelector("form");
  const style = (f) => ({ format: f.get("format"), ecc: f.get("ecc") ?? "M", size: Number(f.get("size")), dark: f.get("dark"), light: f.get("light"), file: f.get("file") });
  /** (name, content) of every code; codes.rs reads a list. */
  const codes = async (f) => {
    if (f.get("many")) return invoke("codes_list", { text: (f.get("list") ?? "").toString(), csv: !!f.get("csv") });
    if (f.get("format") !== "qr") return [["", (f.get("number") ?? "").toString().trim()]];
    const name = kind === "wifi" ? f.get("ssid") : kind === "contact" ? f.get("name") : "";
    return [[(name ?? "").toString().trim(), content(kind, f)]];
  };

  let shownKind = null, shownMany = null, shownBars = null, turn = 0;
  async function refresh() {
    const f = new FormData(form());
    const many = !!f.get("many"), bars = f.get("format") !== "qr";
    if (shownKind !== kind || shownMany !== many || shownBars !== bars) {
      fieldsBox.replaceChildren(...(many ? [listBox] : bars ? [number] : groups[kind]));
      [...kindBox.children].forEach((b, i) => b.classList.toggle("on", KINDS[i] === kind));
      [shownKind, shownMany, shownBars] = [kind, many, bars];
    }
    kindBox.hidden = many || bars;
    eccBox.hidden = bars;
    const g = new FormData(form());
    const mine = ++turn;
    const [hard, all] = await Promise.all([invoke("codes_hard_to_scan", { dark: g.get("dark"), light: g.get("light") }), codes(g)]);
    if (mine !== turn) return;
    warn.hidden = !hard;
    const first = all.find(([, c]) => c);
    if (!first) { preview.hidden = true; status.textContent = ""; return; }
    try {
      const svg = await invoke("code_preview", { content: first[1], style: style(g) });
      if (mine !== turn) return;
      preview.src = `data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}`;
      preview.hidden = false;
      status.textContent = "";
    } catch (e) {
      if (mine !== turn) return;
      preview.hidden = true;
      status.textContent = problemText(e);
    }
  }

  const dialog = sheet({
    title: t("tool_create_code"),
    body,
    yes: t("codes_create"),
    submit: async (f) => {
      const all = (await codes(f)).filter(([, c]) => c || !f.get("many"));
      if (!all.length || all.every(([, c]) => !c)) return t("codes_problem_empty");
      // The first wrong line is named before anything is made.
      for (const [i, [, c]] of all.entries()) {
        try {
          await invoke("code_preview", { content: c, style: style(f) });
        } catch (e) {
          return all.length > 1 ? t("codes_problem_line", i + 1, problemText(e)) : problemText(e);
        }
      }
      start("codes_create", { codes: all, folder, style: style(f) });
    },
  });
  dialog.classList.add("codes");
  dialog.addEventListener("input", refresh);
  dialog.addEventListener("change", refresh);
  refresh();
}
