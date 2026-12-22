// Export frames from videos, and make a slideshow video of pictures (#41). The options are the same
// as in android/…/ui/FrameDialogs.kt.
import { invoke } from "@tauri-apps/api/core";
import { distinctNames, number, orderList, pick, radio, sheet, start } from "./forms.js";
import { t } from "./i18n.js";
import { fitting, isAudio, isImage, isVideo } from "./kinds.js";
import { formatLength, parseTime } from "./media.js";
import { button, el } from "./ui.js";

const MAX_FRAMES = 10000;
/** [width, height, text] of the slideshow sizes. */
const SIZES = [[1920, 1080, "landscape"], [1280, 720, "hd"], [1080, 1920, "portrait"], [1080, 1080, "square"]];

/** Export frames for the videos among `files`, and Slideshow for the pictures, as menu items. */
export function frameTools(files) {
  const [videos, notVideo] = fitting(files, isVideo, "videos");
  const [images] = fitting(files, isImage, "images");
  return [
    videos.length > 0 && ["tool_frames", t("tool_frames"), () => framesDialog(videos, notVideo)],
    images.length > 0 && ["tool_slideshow", t("tool_slideshow"), () => slideshowDialog(files, images)],
  ].filter(Boolean);
}

const paths = (files) => files.map((f) => f.path);

/** Fields that only count for one choice; a hidden field with a wrong value would stop the form. */
function shown(part, on) {
  part.hidden = !on;
  part.querySelectorAll("input").forEach((input) => (input.disabled = !on));
}

function framesDialog(files, note) {
  let length = 0; // of the only file, once it is known
  const every = el("div", { class: "fields" },
    number("every", t("frames_every_input"), { value: 1, min: "0.04", step: "any", required: true }));
  const count = el("div", { class: "fields" },
    number("count", t("frames_count_input"), { value: 10, max: MAX_FRAMES, required: true }));
  const time = (name) => el("label", { class: "field" }, t(`video_trim_${name}`),
    el("input", { class: "input", name, autocomplete: "off", spellcheck: "false" }));
  const known = el("p", { class: "note", hidden: true });
  const range = el("div", { class: "fields" }, known, time("start"), time("end"));
  const parts = { every, count, range };
  const choose = (pick) => Object.entries(parts).forEach(([id, part]) => shown(part, id === pick));
  const picks = el("div", { class: "options", onchange: (e) => e.target.name === "pick" && choose(e.target.value) },
    ["every", "count", "range"].map((id) => radio("pick", id, t(`frames_${id}`), t(`frames_${id}_hint`), id === "every")));
  choose("every");
  if (files.length === 1) {
    invoke("media_length", { path: files[0].path }).then((seconds) => {
      length = seconds;
      known.textContent = t("video_length", formatLength(seconds));
      known.hidden = !seconds;
    }).catch(() => {}); // only a hint; the job checks the times again
  }
  sheet({
    title: t("frames_title", files.length),
    note,
    body: [picks, every, count, range,
      el("h3", { class: "label" }, t("frames_format")),
      el("div", { class: "options grid-options" },
        radio("to", "png", "PNG", t("frames_png_hint"), true), radio("to", "jpg", "JPG", t("frames_jpg_hint"))),
      el("p", { class: "note" }, t("frames_note"))],
    yes: t("frames_go"),
    submit: (form) => {
      const settings = { pick: form.get("pick"), every: 0, count: 0, start: 0, end: 0, to: form.get("to") };
      if (settings.pick === "every") {
        settings.every = Number(String(form.get("every")).replace(",", "."));
        if (!(settings.every >= 0.04)) return t("frames_error_every");
        if (length && length / settings.every > MAX_FRAMES) return t("error_frames_too_many");
      } else if (settings.pick === "count") {
        settings.count = Number(form.get("count"));
        if (!Number.isInteger(settings.count) || settings.count < 1 || settings.count > MAX_FRAMES) return t("frames_error_count");
      } else {
        const [from, end] = [parseTime(form.get("start")), parseTime(form.get("end"))];
        if (Number.isNaN(from) || Number.isNaN(end) || (end && end <= from) || (form.get("end").trim() && !end)) return t("video_trim_error");
        if (length && (from >= length || end > length + 1)) return t("video_trim_range", formatLength(length));
        Object.assign(settings, { start: from, end });
      }
      start("video_frames", { sources: paths(files), settings });
    },
  });
}

function slideshowDialog(files, images) {
  const sounds = files.filter((f) => isAudio(f) || isVideo(f));
  const skipped = files.length - images.length - sounds.length;
  const nameOf = distinctNames(images);
  const order = orderList(images, { row: (file) => el("span", { class: "name", title: file.path }, nameOf(file)), removable: true });
  const byName = new Intl.Collator(undefined, { numeric: true, sensitivity: "base" });
  const sorting = images.length > 1 && el("span", { class: "chips" },
    button(t("sheet_sort"), () => order.arrange((items) => items.sort((a, b) => byName.compare(nameOf(a), nameOf(b))))),
    button(t("slideshow_by_date"), () => order.arrange((items) => items.sort((a, b) => (a.modified ?? 0) - (b.modified ?? 0)))),
    button(t("sheet_reverse"), () => order.arrange((items) => items.reverse())));
  // A song selected with the pictures is meant for them.
  const audio = sounds.length
    ? el("div", { class: "fields" }, pick("audio", t("slideshow_audio"),
        [...sounds.map((f, i) => [String(i), f.name]), ["", t("slideshow_silent")]]))
    : el("p", { class: "note" }, t("slideshow_audio_hint"));
  const total = el("p", { class: "note", role: "status" });
  const seconds = number("seconds", t("slideshow_seconds"), { value: 3, min: "0.5", max: "60", step: "0.5", required: true });
  const length = () => {
    const each = Number(seconds.querySelector("input").value);
    total.textContent = each > 0 ? t("video_length", formatLength(each * order.items().length)) : "";
  };
  seconds.addEventListener("input", length);
  order.list.addEventListener("click", () => setTimeout(length)); // a picture may have been removed
  length();
  sheet({
    title: t("slideshow_title", images.length),
    note: skipped > 0 && t("skipped_images", skipped),
    body: [
      el("div", { class: "images" }, el("div", { class: "list-head" }, el("h3", { class: "label" }, t("pdf_order")), sorting), order.list),
      el("div", { class: "fields" }, seconds,
        pick("size", t("slideshow_size"), SIZES.map(([w, h, id]) => [`${w}x${h}`, t(`slideshow_${id}`)]))),
      total,
      el("h3", { class: "label" }, t("slideshow_fit")),
      el("div", { class: "options grid-options" },
        radio("fit", "contain", t("slideshow_contain"), t("slideshow_contain_hint"), true),
        radio("fit", "cover", t("slideshow_cover"), t("slideshow_cover_hint"))),
      el("h3", { class: "label" }, t("slideshow_format")),
      el("div", { class: "options grid-options" },
        radio("to", "mp4", t("video_mp4"), t("slideshow_mp4_hint"), true),
        radio("to", "webm", t("video_webm"), t("video_webm_note"))),
      audio,
    ],
    yes: t("slideshow_go"),
    submit: (form) => {
      const each = Number(String(form.get("seconds")).replace(",", "."));
      if (!(each >= 0.5 && each <= 60)) return t("slideshow_error_seconds");
      const pictures = order.items();
      if (!pictures.length) return t("slideshow_error_empty");
      const [width, height] = form.get("size").split("x").map(Number);
      const chosen = form.get("audio");
      const settings = { seconds: each, width, height, fit: form.get("fit"), to: form.get("to") };
      start("slideshow", { sources: paths(pictures), audio: chosen ? sounds[Number(chosen)].path : null, settings });
    },
  });
}
