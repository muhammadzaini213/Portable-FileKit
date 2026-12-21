// The audio and video dialogs: convert, compress, trim, and take the sound out of a video.
import { invoke } from "@tauri-apps/api/core";
import { radio, sheet, start, toggle } from "./forms.js";
import { has, t } from "./i18n.js";
import { fitting, isAudio, isVideo } from "./kinds.js";
import { el } from "./ui.js";

const NAMES = { m4a: "M4A (AAC)", mp3: "MP3", opus: "Opus", ogg: "Ogg Vorbis", flac: "FLAC", wav: "WAV" };
const LOSSLESS = ["flac", "wav"];
/** kbps for High, Medium and Low. */
const BITRATES = { opus: [160, 96, 48] };
const LEVELS = ["high", "medium", "low"];
const FILMS = ["mp4", "mkv", "mov", "webm", "gif"];

/** The tools for the audio and video files among `files`, as menu items. */
export function mediaTools(files) {
  const [audio, notAudio] = fitting(files, isAudio, "audio");
  const [videos, notVideo] = fitting(files, isVideo, "videos");
  return [
    audio.length > 0 && ["tool_audio", t("tool_audio"), () => audioDialog(audio, notAudio)],
    videos.length > 0 && ["tool_video", t("tool_video"), () => videoDialog(videos, notVideo)],
  ].filter(Boolean);
}

const paths = (files) => files.map((f) => f.path);
const keepSwitch = () => el("div", { class: "options" }, toggle("keep", t("compress_keep"), t("compress_keep_hint")));

function audioDialog(files, note) {
  const hint = (id, i) => `${BITRATES[id]?.[i] ?? [256, 128, 64][i]} kbps · ${t(`audio_${LEVELS[i]}_hint`)}`;
  const levels = el("div", { class: "options" });
  const mono = el("div", { class: "options", hidden: true }, toggle("mono", t("audio_mono"), t("audio_mono_hint"), false));
  const quality = el("div", {}, el("h3", { class: "label" }, t("compress_level")), levels, mono);
  let to = "m4a";
  let level = "medium";
  const update = () => {
    quality.hidden = LOSSLESS.includes(to);
    levels.replaceChildren(...LEVELS.map((id, i) => radio("level", id, t(`compress_${id}`), hint(to, i), id === level)));
    mono.hidden = level !== "low" || to === "ogg"; // the Vorbis encoder only makes stereo
  };
  const formats = el("div", { class: "options grid-options", onchange: (e) => { to = e.target.value; update(); } },
    Object.keys(NAMES).map((id) => radio("to", id, NAMES[id], LOSSLESS.includes(id) && t("audio_lossless"), id === to)));
  levels.addEventListener("change", (e) => {
    level = e.target.value;
    mono.hidden = level !== "low" || to === "ogg";
  });
  update();
  sheet({
    title: t("audio_title", files.length),
    note,
    body: [formats, quality, keepSwitch()],
    yes: t("tool_convert"),
    submit: (form) => {
      const settings = { to, level, mono: !mono.hidden && !!form.get("mono"), start: 0, end: 0 };
      start("convert_media", { sources: paths(files), kind: "audio", settings, keepOriginal: !!form.get("keep") });
    },
  });
}

/** "1:05", "0:01:05" or "65.5" in seconds; "" is 0 and anything else NaN. */
export function parseTime(text) {
  text = text.trim().replace(",", ".");
  if (!text) return 0;
  if (!/^(\d+:){0,2}\d+(\.\d+)?$/.test(text)) return NaN;
  return text.split(":").reduce((sum, part) => sum * 60 + Number(part), 0);
}

export function formatLength(seconds) {
  const whole = Math.floor(seconds);
  const two = (n) => String(n).padStart(2, "0");
  const [h, m, s] = [Math.floor(whole / 3600), Math.floor(whole / 60) % 60, whole % 60];
  return h ? `${h}:${two(m)}:${two(s)}` : `${m}:${two(s)}`;
}

function videoDialog(files, note) {
  let length = 0; // of the only file, once it is known
  const time = (name) => el("label", { class: "field" }, t(`video_trim_${name}`),
    el("input", { class: "input", name, autocomplete: "off", spellcheck: "false" }));
  const known = el("p", { class: "note", hidden: true });
  const levels = el("div", { class: "options" });
  const quality = el("div", {}, el("h3", { class: "label" }, t("compress_level")), levels);
  let level = "medium";
  levels.addEventListener("change", (e) => (level = e.target.value));
  const update = (to) => {
    quality.hidden = to === "wav";
    const hint = (id, i) => {
      if (to === "gif") return t(`gif_${id}_hint`);
      return FILMS.includes(to) ? t(`video_${id}_hint`) : `${[256, 128, 64][i]} kbps · ${t(`audio_${id}_hint`)}`;
    };
    levels.replaceChildren(...LEVELS.map((id, i) => radio("level", id, t(`compress_${id}`), hint(id, i), id === level)));
  };
  update("mp4");
  const outputs = el("div", { class: "options grid-options", onchange: (e) => update(e.target.value) },
    FILMS.map((id) => radio("to", id, t(`video_${id}`), has(`video_${id}_note`) && t(`video_${id}_note`), id === "mp4")),
    ["m4a", "mp3", "wav"].map((id) => radio("to", id, t("video_audio", NAMES[id]))));
  if (files.length === 1) {
    invoke("media_length", { path: files[0].path }).then((seconds) => {
      length = seconds;
      known.textContent = t("video_length", formatLength(seconds));
      known.hidden = !seconds;
    }).catch(() => {}); // the length is only a hint; the job checks the times again
  }
  sheet({
    title: t("video_title", files.length),
    note,
    body: [outputs, quality,
      el("h3", { class: "label" }, t("video_trim")),
      el("div", { class: "fields" }, known, time("start"), time("end")),
      el("p", { class: "note" }, t("video_note")), keepSwitch()],
    yes: t("tool_convert"),
    submit: (form) => {
      const [from, end] = [parseTime(form.get("start")), parseTime(form.get("end"))];
      if (Number.isNaN(from) || Number.isNaN(end) || (end && end <= from) || (form.get("end").trim() && !end)) return t("video_trim_error");
      if (length && (from >= length || end > length + 1)) return t("video_trim_range", formatLength(length));
      const settings = { to: form.get("to"), level: form.get("level"), mono: false, start: from, end };
      start("convert_media", { sources: paths(files), kind: "video", settings, keepOriginal: !!form.get("keep") });
    },
  });
}
