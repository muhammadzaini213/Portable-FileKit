// Looks at pictures and plays audio and video in the window (spec/VIEWER.md).
import { convertFileSrc, invoke } from "@tauri-apps/api/core";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { t } from "./i18n.js";
import { icon } from "./icons.js";
import { isAudio, isImage, isVideo } from "./kinds.js";
import { button, el, iconButton, show, toastError } from "./ui.js";

const KINDS = [["image", isImage], ["audio", isAudio], ["video", isVideo]];
const kindOf = (file) => KINDS.find(([, is]) => is(file))?.[0];
export const canView = (file) => kindOf(file) !== undefined;

/** More than this does not go into memory, where the system plays nothing from a link. */
const IN_MEMORY = 512 * 1024 * 1024;
const SPEEDS = [1, 1.25, 1.5, 2, 0.5];
const MOST_ZOOM = 8;

export const openWith = (path) => invoke("open_path", { path }).catch(toastError);

const clock = (seconds) => {
  const s = Math.floor(Number.isFinite(seconds) ? seconds : 0);
  const two = (n) => String(n).padStart(2, "0");
  return s >= 3600 ? `${Math.floor(s / 3600)}:${two(Math.floor(s / 60) % 60)}:${two(s % 60)}` : `${Math.floor(s / 60)}:${two(s % 60)}`;
};

/** Opens `file`; the others of its kind in `folder` come before and after it. */
export function openViewer(file, folder = [file]) {
  const kind = kindOf(file);
  const files = folder.filter((f) => kindOf(f) === kind);
  let index = Math.max(0, files.findIndex((f) => f.path === file.path));
  let turn = 0; // goes up with each file, so that a slow answer for an earlier one is dropped
  let blob = null;
  let speed = 1;
  let hideTimer;
  const appWindow = getCurrentWindow();

  const title = el("strong", { class: "view-name" });
  const count = el("span", { class: "meta" });
  const stage = el("div", { class: "view-stage" });
  const previous = iconButton("previous", t("view_previous"), () => go(-1));
  const next = iconButton("next", t("view_next"), () => go(1));

  // --- Pictures -------------------------------------------------------------------

  const picture = { img: null, zoom: 1, x: 0, y: 0, turned: 0 };

  function place() {
    const { img, zoom, turned } = picture;
    if (!img?.complete) return;
    // An SVG without a size of its own says 0.
    const [w, h] = [img.naturalWidth || 300, img.naturalHeight || 300];
    const side = turned % 180 !== 0;
    const [vw, vh] = [side ? h : w, side ? w : h];
    // Small pictures such as icons grow, but not to a blur over the whole window.
    const fit = Math.min(stage.clientWidth / vw, stage.clientHeight / vh, 4);
    const room = (size, stageSize) => Math.max(0, (size * fit * zoom - stageSize) / 2);
    const [rx, ry] = [room(vw, stage.clientWidth), room(vh, stage.clientHeight)];
    picture.x = Math.max(-rx, Math.min(rx, picture.x));
    picture.y = Math.max(-ry, Math.min(ry, picture.y));
    img.style.width = `${w}px`;
    img.style.height = `${h}px`;
    img.style.transform = `translate(-50%, -50%) translate(${picture.x}px, ${picture.y}px) scale(${fit * zoom}) rotate(${turned}deg)`;
    stage.classList.toggle("zoomed", zoom > 1);
  }

  /** Zooms around a place in the window, or the middle. */
  function zoomBy(by, at) {
    const box = stage.getBoundingClientRect();
    const [fx, fy] = at ? [at.clientX - box.left - box.width / 2, at.clientY - box.top - box.height / 2] : [0, 0];
    const to = Math.max(1, Math.min(MOST_ZOOM, picture.zoom * by));
    const real = to / picture.zoom;
    Object.assign(picture, { zoom: to, x: fx - (fx - picture.x) * real, y: fy - (fy - picture.y) * real });
    place();
  }

  function rotate() {
    Object.assign(picture, { turned: (picture.turned + 90) % 360, zoom: 1, x: 0, y: 0 });
    place();
  }

  // --- Audio and video --------------------------------------------------------------

  let player = null;
  const now = el("span", { class: "meta" }, "0:00");
  const all = el("span", { class: "meta" }, "0:00");
  const seek = el("input", { type: "range", class: "view-seek", min: "0", max: "1", step: "any", value: "0", "aria-label": t("view_position"),
    oninput: () => { if (player) player.currentTime = Number(seek.value); } });
  const toggle = () => {
    if (!player) return;
    if (player.paused) player.play().catch(() => {}); // a file that cannot be played says so itself
    else player.pause();
  };
  const play = el("button", { type: "button", class: "view-play", onclick: toggle });
  const skip = (seconds) => {
    if (player && Number.isFinite(player.duration)) player.currentTime = Math.max(0, Math.min(player.duration, player.currentTime + seconds));
  };
  const speedButton = button("1×", () => {
    speed = SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.length];
    speedButton.textContent = `${speed}×`;
    if (player) player.playbackRate = speed;
  });
  speedButton.title = t("view_speed");

  function showTime() {
    const length = Number.isFinite(player?.duration) ? player.duration : 0;
    const at = player?.currentTime ?? 0;
    seek.max = String(length || 1);
    seek.value = String(at);
    seek.style.setProperty("--done", `${length ? (at / length) * 100 : 0}%`);
    now.textContent = clock(at);
    all.textContent = clock(length);
  }

  function showPlaying() {
    const playing = Boolean(player) && !player.paused && !player.ended;
    play.replaceChildren(icon(playing ? "pause" : "play"));
    play.title = t(playing ? "view_pause" : "view_play");
    play.setAttribute("aria-label", play.title);
    wake();
  }

  /** The address to play from: the link, or the whole file in memory where that is the only way. */
  async function address(found, mine) {
    const link = convertFileSrc(found.link, "viewer");
    if (!found.pieces) return link;
    if (found.size > IN_MEMORY) throw { code: "view_too_large" };
    const parts = [];
    for (let from = 0; from < found.size; from += found.pieces) {
      const answer = await fetch(`${link}?from=${from}`);
      if (!answer.ok) throw { code: "cannot_play" };
      parts.push(await answer.blob());
      if (turn !== mine) return null;
    }
    blob = URL.createObjectURL(new Blob(parts, { type: found.mime }));
    return blob;
  }

  function stop() {
    if (player) {
      player.removeAttribute("src");
      player.load(); // lets go of the file
    }
    player = null;
    if (blob) URL.revokeObjectURL(blob);
    blob = null;
  }

  // --- Which file ---------------------------------------------------------------------

  function fail(mine, code) {
    if (turn !== mine) return;
    stop();
    picture.img = null;
    stage.replaceChildren(el("div", { class: "view-problem", role: "alert" },
      el("p", {}, t(code)),
      button(t("open_with"), () => openWith(files[index].path), "primary")));
    showTime();
    showPlaying();
  }

  async function load() {
    const mine = ++turn;
    const file = files[index];
    stop();
    Object.assign(picture, { img: null, zoom: 1, x: 0, y: 0, turned: 0 });
    stage.classList.remove("zoomed");
    stage.replaceChildren();
    title.textContent = title.title = file.name;
    count.textContent = files.length > 1 ? `${index + 1} / ${files.length}` : "";
    previous.disabled = index === 0;
    next.disabled = index === files.length - 1;
    showTime();
    showPlaying();
    appWindow.setTitle(`${file.name} - FileKit`).catch(() => {});
    const problem = kind === "image" ? "cannot_show" : "cannot_play";
    let found;
    try {
      found = await invoke("view_file", { path: file.path });
    } catch (e) {
      // Gone or not allowed is a clearer reason than "cannot be shown".
      if (turn === mine && ["missing", "denied"].includes(e?.code)) toastError(e);
      return fail(mine, problem);
    }
    if (turn !== mine) return;
    if (kind === "image") {
      const img = el("img", { class: "view-picture", alt: file.name, draggable: "false" });
      img.addEventListener("load", () => { if (turn === mine) place(); });
      img.addEventListener("error", () => fail(mine, problem));
      picture.img = img;
      stage.replaceChildren(img);
      img.src = convertFileSrc(found.link, "viewer");
      return;
    }
    const media = el(kind, { class: kind === "video" ? "view-film" : "", preload: "auto" });
    player = media;
    stage.replaceChildren(kind === "video" ? media : songView(file, mine), kind === "video" ? "" : media);
    media.addEventListener("error", () => { if (media.hasAttribute("src")) fail(mine, problem); });
    media.addEventListener("loadedmetadata", () => {
      // Only the sound of a film can be played here: say so instead of showing nothing.
      if (kind === "video" && !media.videoWidth) return fail(mine, problem);
      media.playbackRate = speed;
      showTime();
    });
    for (const name of ["timeupdate", "durationchange", "seeked"]) media.addEventListener(name, () => player === media && showTime());
    for (const name of ["play", "pause", "ended"]) media.addEventListener(name, () => player === media && showPlaying());
    // The next song follows by itself; a film stops at its end.
    media.addEventListener("ended", () => { if (player === media && kind === "audio") go(1); });
    try {
      const from = await address(found, mine);
      if (turn !== mine || !from) return;
      media.src = from;
      await media.play();
    } catch (e) {
      // The player reports what it cannot play itself; here it is about getting the file.
      if (e?.code) fail(mine, e.code);
      else if (e instanceof TypeError) fail(mine, problem);
    }
  }

  function songView(file, mine) {
    const cover = el("div", { class: "view-cover" }, icon("tool_audio"));
    const name = el("strong", {}, file.name.replace(/\.[^.]+$/, ""));
    const artist = el("span", { class: "meta" });
    invoke("song_about", { path: file.path }).then((song) => {
      if (turn !== mine) return;
      if (song.title) name.textContent = song.title;
      artist.textContent = song.artist ?? "";
      if (song.cover) cover.replaceChildren(el("img", { src: song.cover, alt: "" }));
    }).catch(() => {}); // the file name is enough
    return el("div", { class: "view-song" }, cover, name, artist);
  }

  function go(step) {
    if (index + step < 0 || index + step >= files.length) return;
    index += step;
    load();
  }

  // --- The window -----------------------------------------------------------------------

  let full = false;
  const setFull = (on) => {
    full = on;
    appWindow.setFullscreen(on).catch(() => {});
  };

  /** A playing film has the window for itself while the mouse rests. */
  function wake() {
    dialog.classList.remove("resting");
    clearTimeout(hideTimer);
    if (kind === "video" && player && !player.paused) hideTimer = setTimeout(() => dialog.classList.add("resting"), 3000);
  }

  const controls = kind === "image"
    ? [previous, iconButton("minus", t("view_smaller"), () => zoomBy(1 / 1.5)), iconButton("add", t("view_larger"), () => zoomBy(1.5)), next]
    : [previous, iconButton("rewind", t("view_rewind"), () => skip(-10)), play, iconButton("forward_10", t("view_forward"), () => skip(10)), next, speedButton];
  const dialog = el("dialog", { class: `viewer view-${kind}`, "aria-label": t("view_title") },
    el("header", { class: "view-top" },
      iconButton("back", t("close"), () => dialog.close()), title, count,
      kind === "image" && iconButton("rotate", t("view_rotate"), rotate),
      kind !== "audio" && iconButton("fullscreen", t("view_fullscreen"), () => setFull(!full)),
      iconButton("open_with", t("open_with"), () => { player?.pause(); openWith(files[index].path); })),
    stage,
    el("footer", { class: "view-bottom" },
      kind !== "image" && el("div", { class: "view-time" }, now, seek, all),
      el("div", { class: "view-controls" }, controls)));

  let drag = null;
  if (kind === "image") {
    stage.addEventListener("wheel", (e) => { e.preventDefault(); if (picture.img) zoomBy(e.deltaY < 0 ? 1.2 : 1 / 1.2, e); }, { passive: false });
    stage.addEventListener("dblclick", (e) => picture.img && zoomBy(picture.zoom > 1 ? 1 / picture.zoom : 2.5, e));
    stage.addEventListener("pointerdown", (e) => {
      if (picture.zoom <= 1 || e.button !== 0) return;
      drag = { x: e.clientX - picture.x, y: e.clientY - picture.y };
      stage.setPointerCapture(e.pointerId);
    });
    stage.addEventListener("pointermove", (e) => {
      if (!drag) return;
      Object.assign(picture, { x: e.clientX - drag.x, y: e.clientY - drag.y });
      place();
    });
    for (const name of ["pointerup", "pointercancel"]) stage.addEventListener(name, () => (drag = null));
  } else if (kind === "video") {
    stage.addEventListener("click", (e) => !e.target.closest("button") && toggle());
    stage.addEventListener("dblclick", (e) => !e.target.closest("button") && setFull(!full));
  }
  dialog.addEventListener("pointermove", wake);
  const resized = new ResizeObserver(place);
  resized.observe(stage);

  dialog.addEventListener("keydown", (event) => {
    if (event.ctrlKey || event.metaKey || event.altKey) return;
    const image = kind === "image";
    // Space and Enter on a button must press the button.
    const action = {
      ArrowLeft: () => (image ? go(-1) : skip(-10)),
      ArrowRight: () => (image ? go(1) : skip(10)),
      PageUp: () => go(-1),
      PageDown: () => go(1),
      " ": event.target.closest("button") || image ? null : toggle,
      f: kind === "audio" ? null : () => setFull(!full),
      r: image ? rotate : null,
      "+": image ? () => zoomBy(1.5) : null,
      "-": image ? () => zoomBy(1 / 1.5) : null,
    }[event.key.length === 1 ? event.key.toLowerCase() : event.key];
    wake();
    if (!action) return;
    event.preventDefault();
    action();
  });
  // Escape leaves the full screen first.
  dialog.addEventListener("cancel", (event) => {
    if (!full) return;
    event.preventDefault();
    setFull(false);
  });
  dialog.addEventListener("close", () => {
    turn++;
    clearTimeout(hideTimer);
    resized.disconnect();
    stop();
    if (full) setFull(false);
    appWindow.setTitle("FileKit").catch(() => {});
    invoke("view_closed").catch(() => {});
  });

  show(dialog);
  dialog.querySelector(kind === "image" ? ".view-top button" : ".view-play").focus();
  load();
}
