// Small UI helpers shared by all pages. Text is always inserted as text nodes, never as HTML.

import { ApiError, BACKEND_DOWN } from "./api.js";

// ---- DOM

/**
 * h("a", {class: "x", href: "/", onclick: fn, dataset: {k: v}}, "text", childNode, null)
 * Strings become text nodes; null / undefined / false children are skipped.
 */
export function h(tag, props = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (v === null || v === undefined || v === false) continue;
    if (k === "class") el.className = v;
    else if (k === "dataset") Object.assign(el.dataset, v);
    else if (k.startsWith("on") && typeof v === "function") el.addEventListener(k.slice(2), v);
    else if (v === true) el.setAttribute(k, "");
    else el.setAttribute(k, String(v));
  }
  append(el, children);
  return el;
}

function append(el, children) {
  for (const c of children) {
    if (c === null || c === undefined || c === false) continue;
    if (Array.isArray(c)) append(el, c);
    else el.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
}

// ---- status badges

const APP_LABELS = {
  NOT_DEPLOYED: "Not deployed",
  BUILDING: "Building",
  FAILED: "Failed",
  STARTING: "Starting",
  RUNNING: "Running",
  DOWN: "Down",
  UNKNOWN: "Unknown",
};

const BUILD_LABELS = {
  QUEUED: "Queued",
  RUNNING: "Running",
  SUCCEEDED: "Succeeded",
  FAILED: "Failed",
  CANCELLED: "Cancelled",
};

/** Badge for an app status, or with {build: true} for a build status. */
export function badge(status, { build = false, small = false } = {}) {
  const labels = build ? BUILD_LABELS : APP_LABELS;
  const cls = build && status === "RUNNING" ? "s-build-running" : "s-" + String(status).toLowerCase().replace(/_/g, "-");
  return h("span", { class: `badge ${cls}${small ? " badge-sm" : ""}` }, labels[status] || status || "?");
}

export const isActiveBuild = (b) => !!b && (b.status === "QUEUED" || b.status === "RUNNING");

// ---- time

export function timeAgo(iso, now = Date.now()) {
  if (!iso) return "";
  const t = Date.parse(iso);
  if (Number.isNaN(t)) return "";
  const s = Math.max(0, Math.round((now - t) / 1000));
  if (s < 10) return "just now";
  if (s < 60) return `${s} s ago`;
  const m = Math.floor(s / 60);
  if (m < 60) return `${m} min ago`;
  const hrs = Math.floor(m / 60);
  if (hrs < 24) return `${hrs} h ago`;
  const d = Math.floor(hrs / 24);
  if (d < 30) return `${d} d ago`;
  return new Date(t).toLocaleDateString();
}

export const absTime = (iso) => (iso ? new Date(iso).toLocaleString() : "");

export function formatDuration(seconds) {
  if (seconds === null || seconds === undefined) return "";
  const s = Math.max(0, Math.round(seconds));
  if (s < 60) return `${s} s`;
  const m = Math.floor(s / 60);
  return `${m} min ${String(s % 60).padStart(2, "0")} s`;
}

// ---- banners (top of the page, keyed so they can be replaced and cleared)

const ICONS = { error: "✕", warn: "!", ok: "✓", info: "i" };

export function notice(level, message, detail, action) {
  const lines = String(message).split("\n");
  return h("div", { class: `notice notice-${level}`, role: level === "error" ? "alert" : "status" },
    h("span", { class: "icon", "aria-hidden": "true" }, ICONS[level] || "i"),
    h("div", { class: "body" },
      lines[0],
      lines.slice(1).map((l) => h("div", { class: "detail" }, l)),
      detail ? h("div", { class: "detail" }, detail) : null),
    action ? h("button", { class: "btn btn-sm", type: "button", onclick: action.onClick }, action.label) : null);
}

export function setBanner(key, level, message, detail = null, action = null) {
  const box = document.getElementById("banners");
  if (!box) return;
  const el = notice(level, message, detail, action);
  el.classList.replace(`notice-${level}`, `banner-${level}`);
  el.classList.replace("notice", "banner");
  el.dataset.key = key;
  const old = box.querySelector(`[data-key="${CSS.escape(key)}"]`);
  if (old) old.replaceWith(el);
  else box.append(el);
}

export function clearBanner(key) {
  document.querySelector(`#banners [data-key="${CSS.escape(key)}"]`)?.remove();
}

// ---- toasts and flash messages (survive one page change)

export function toast(message, level = "info", ms = 5000) {
  let box = document.getElementById("toasts");
  if (!box) {
    box = h("div", { id: "toasts", "aria-live": "polite" });
    document.body.append(box);
  }
  const el = h("div", { class: `toast toast-${level}` }, message);
  box.append(el);
  setTimeout(() => el.remove(), ms);
}

const FLASH_KEY = "minipaas.flash";

export function setFlash(message, level = "ok") {
  sessionStorage.setItem(FLASH_KEY, JSON.stringify({ message, level }));
}

export function showFlash() {
  const raw = sessionStorage.getItem(FLASH_KEY);
  if (!raw) return;
  sessionStorage.removeItem(FLASH_KEY);
  try {
    const { message, level } = JSON.parse(raw);
    toast(message, level);
  } catch {
    /* ignore */
  }
}

// ---- backend reachability + polling

const pollers = new Set();
let backendDown = false;

export function setBackendDown(down) {
  if (down === backendDown) return;
  backendDown = down;
  document.body.classList.toggle("offline", down);
  if (down) {
    setBanner("backend", "error", BACKEND_DOWN, "Retrying every 10 s. Start it with: java -jar backend/target/*.jar",
      { label: "Retry now", onClick: () => pollers.forEach((p) => p.now()) });
  } else {
    clearBanner("backend");
    toast("Backend is reachable again.", "ok", 3000);
  }
}

/** Handles an error from an API call: backend down → banner (true), anything else → false. */
export function handleOffline(e) {
  if (e instanceof ApiError && e.offline) {
    setBackendDown(true);
    return true;
  }
  return false;
}

/**
 * Calls fn now and then every `interval` ms after it finished (never overlapping). Pauses
 * while the tab is hidden; while the backend is down it waits `offlineInterval`.
 * Errors other than "backend down" go to onError.
 */
export function poll(fn, { interval = 3000, offlineInterval = 10000, onError = console.error } = {}) {
  let timer = null;
  let running = false;
  let again = false;
  let stopped = false;

  async function tick() {
    clearTimeout(timer);
    timer = null;
    if (stopped || document.hidden) return;
    running = true;
    let delay = interval;
    try {
      await fn();
      setBackendDown(false);
    } catch (e) {
      if (handleOffline(e)) delay = offlineInterval;
      else onError(e);
    }
    running = false;
    if (stopped) return;
    if (again) {
      again = false;
      tick();
    } else if (!document.hidden) {
      timer = setTimeout(tick, delay);
    }
  }

  const p = {
    now() {
      if (running) again = true;
      else tick();
    },
    stop() {
      stopped = true;
      clearTimeout(timer);
      pollers.delete(p);
    },
  };
  document.addEventListener("visibilitychange", () => {
    if (!document.hidden && !running && !stopped) tick();
  });
  pollers.add(p);
  tick();
  return p;
}

// ---- page chrome

const LARGE_KEY = "minipaas.large";

export function initChrome() {
  const btn = document.getElementById("text-size");
  if (!btn) return;
  const apply = (on) => {
    document.documentElement.classList.toggle("large", on);
    btn.setAttribute("aria-pressed", String(on));
    btn.classList.toggle("active", on);
  };
  apply(localStorage.getItem(LARGE_KEY) === "1");
  btn.addEventListener("click", () => {
    const on = !document.documentElement.classList.contains("large");
    localStorage.setItem(LARGE_KEY, on ? "1" : "0");
    apply(on);
  });
}

/** Only http(s) links from the backend become clickable. */
export const safeUrl = (url) => (typeof url === "string" && /^https?:\/\//i.test(url) ? url : null);

export const appPageUrl = (name, build) =>
  `/app.html?name=${encodeURIComponent(name)}` + (build ? `&build=${encodeURIComponent(build)}` : "");
