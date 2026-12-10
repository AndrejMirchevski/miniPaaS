// App page (app.html?name=<app>[&build=<id>]): header + actions, build log with stepper, app
// (pod) logs, runtime card and build history. GET /api/apps/{name} every 3 s.

import * as api from "./api.js";
import {
  h, badge, notice, isActiveBuild, timeAgo, absTime, formatDuration, poll, setBanner, clearBanner, toast,
  initChrome, showFlash, setFlash, handleOffline, setBackendDown, safeUrl, appPageUrl,
} from "./ui.js";
import { LogPanel } from "./logpanel.js";
import { buildLogStream, podLogStream } from "./stream.js";

initChrome();
showFlash();

const STEPS = ["CLONE", "WARM", "BUILD", "PUSH", "DEPLOY"];
const STEP_LABELS = { CLONE: "Clone", WARM: "Warm cache", BUILD: "Build image", PUSH: "Push", DEPLOY: "Deploy" };
const STEP_MARKER = /==> (CLONE|WARM|BUILD|PUSH|DEPLOY)\b/;

const params = new URLSearchParams(location.search);
const name = params.get("name");
const $ = (id) => document.getElementById(id);
/** replaceChildren() that skips null/false like h() does (the DOM method would print "null"). */
const fill = (el, ...children) =>
  el.replaceChildren(...children.flat(Infinity).filter((c) => c !== null && c !== undefined && c !== false));

let app = null; // last GET /api/apps/{name}
let builds = []; // GET /api/apps/{name}/builds, newest first
let lastBuildKey = null;
let poller = null;
let gone = false;
let buildLog = null;
let podLog = null;

/** The build shown in the build panel. */
const bp = {
  id: null,
  build: null, // newest known state of it
  stream: null,
  liveStep: null, // from "==> STEP" lines, ahead of build.step while running
  cancelRefused: false,
  reconnecting: false,
  failure: null, // why the log stream couldn't be opened
};

if (!name) notFound();
else init();

addEventListener("pagehide", closeStreams);
addEventListener("pageshow", (e) => {
  if (e.persisted) location.reload(); // back/forward cache: the streams were closed
});

// ======================================================================= load

async function init() {
  let a, bs;
  try {
    [a, bs] = await Promise.all([api.getApp(name), api.listBuilds(name)]);
    setBackendDown(false);
  } catch (e) {
    if (e.status === 404) return notFound();
    if (handleOffline(e)) {
      fill($("page"), h("div", { class: "loading" }, "Waiting for the backend…"));
      setTimeout(init, 3000);
    } else {
      fill($("page"), notice("error", e.message, "Retrying in 10 s."));
      setTimeout(init, 10000);
    }
    return;
  }

  mount();
  builds = bs;
  renderApp(a);
  renderHistory();

  const wanted = Number(params.get("build"));
  const first = Number.isInteger(wanted) && wanted > 0 ? wanted : pickBuild()?.id;
  if (first) openBuild(first);
  else renderBuildPanel();

  loadPodLog();
  setTimeout(() => {
    if (!gone) poller = poll(refreshApp, { onError: pollError });
  }, 3000);
  setInterval(tick, 1000);
}

function mount() {
  fill($("page"), $("app-page").content.cloneNode(true));
  document.title = `MiniPaaS — ${name}`;
  $("app-name").textContent = name;

  buildLog = new LogPanel($("build-log"), { empty: "No log lines yet.", label: "Build log" });
  podLog = new LogPanel($("pod-log"), { empty: "No log loaded.", label: "App log" });

  $("deploy").addEventListener("click", deploy);
  $("delete").addEventListener("click", openDeleteDialog);
  $("cancel").addEventListener("click", cancelBuild);

  $("follow").addEventListener("change", () => {
    $("previous").disabled = $("follow").checked;
    if ($("follow").checked) $("previous").checked = false;
    loadPodLog();
  });
  $("previous").addEventListener("change", loadPodLog);
  $("tail").addEventListener("change", loadPodLog);
  $("pod-refresh").addEventListener("click", loadPodLog);

  setupDeleteDialog();
}

async function refreshApp() {
  if (gone) return;
  renderApp(await api.getApp(name));
  clearBanner("app");
  renderHistory(); // refreshes "x min ago"
}

function pollError(e) {
  if (e.status === 404) notFound(true);
  else setBanner("app", "error", e.message);
}

async function loadHistory() {
  try {
    builds = await api.listBuilds(name);
  } catch (e) {
    if (e.status === 404) return notFound(true);
    if (!handleOffline(e)) toast(`Couldn't load the build history: ${e.message}`, "error");
    return;
  }
  const open = builds.find((b) => b.id === bp.id);
  if (open && !bp.stream) {
    bp.build = open;
    renderBuildPanel();
  }
  renderHistory();
}

/** Opened when there is no ?build=: the running build, else a queued one, else the latest. */
function pickBuild() {
  return builds.find((b) => b.status === "RUNNING")
    || [...builds].reverse().find((b) => b.status === "QUEUED")
    || builds[0];
}

function notFound(deleted = false) {
  gone = true;
  poller?.stop();
  closeStreams();
  clearBanner("app");
  clearBanner("k3s");
  document.title = "MiniPaaS — App not found";
  fill($("page"), h("div", { class: "card empty" },
    h("h2", {}, name ? `App “${name}” doesn't exist` : "No app given"),
    h("p", {}, deleted ? "It was deleted while this page was open." : "It may have been deleted, or the link is wrong."),
    h("a", { class: "btn btn-primary", href: "/" }, "← All apps")));
}

// ======================================================================= header + runtime

function renderApp(a) {
  app = a;
  fill($("app-badge"), badge(a.status));

  const url = safeUrl(a.url);
  fill($("app-url"), url
    ? h("a", {
      class: "app-url" + (a.status === "RUNNING" ? "" : " inactive"),
      href: url,
      target: "_blank",
      rel: "noopener",
      title: a.status === "RUNNING" ? "Open the app" : "The app isn't running right now",
    }, url.replace(/^https?:\/\//, "") + " ↗")
    : "");
  const sub = a.subfolder && a.subfolder !== "." ? a.subfolder : null;
  fill($("app-git"), 
    h("span", { class: "mono", title: "Git repository" }, a.gitUrl),
    sub ? h("span", { class: "meta-sep" }, " · ") : null,
    sub ? h("span", { class: "mono", title: "Subfolder" }, sub) : null,
    h("span", { class: "meta-sep" }, " · "),
    h("span", { title: "Port the app listens on" }, `port ${a.port}`));

  if (a.runtime?.state === "UNREACHABLE") {
    setBanner("k3s", "warn", "Kubernetes (k3s) isn't reachable — the app's state is unknown.",
      [a.runtime.message, api.K3S_HINT].filter(Boolean).join(" · "));
  } else {
    clearBanner("k3s");
  }
  renderRuntime(a.runtime);

  // A build started or finished elsewhere (e.g. a deploy from curl): follow it.
  const lb = a.lastBuild;
  const key = lb ? `${lb.id}:${lb.status}` : "";
  if (lastBuildKey !== null && key !== lastBuildKey) {
    loadHistory();
    if (lb && (bp.id === null || (isActiveBuild(lb) && lb.id !== bp.id && !isActiveBuild(bp.build)))) {
      openBuild(lb.id);
    }
  }
  lastBuildKey = key;
  if (bp.build && lb && lb.id === bp.id && !bp.stream && lb.status !== bp.build.status) {
    bp.build = lb;
    renderBuildPanel();
  }
  if (bp.build?.status === "SUCCEEDED") renderBuildResult(); // URL / status may have changed
}

let runtimeKey = null;

function renderRuntime(rt) {
  const now = Date.now();
  const key = JSON.stringify(rt) + (rt?.pods || []).map((p) => timeAgo(p.createdAt, now)).join();
  if (key === runtimeKey) return;
  runtimeKey = key;
  const box = $("runtime");
  if (!rt) {
    fill(box, h("p", { class: "faint pad" }, "No runtime information."));
    return;
  }

  const rows = [
    ["State", h("span", { class: "runtime-state" },
      badge(rt.state === "UNREACHABLE" ? "UNKNOWN" : rt.state),
      rt.state === "NOT_DEPLOYED" ? null : h("span", { class: "muted" }, `${rt.ready}/${rt.desired} ready`))],
  ];
  if (rt.image) {
    rows.push(["Image", h("span", { class: "image-ref" },
      h("code", { title: rt.image }, rt.image),
      h("button", {
        class: "btn btn-ghost btn-sm icon-btn",
        type: "button",
        title: "Copy image name",
        "aria-label": "Copy image name",
        onclick: () => copyText(rt.image, "Image name copied."),
      }, "⧉"))]);
  }

  const warn = ["STARTING", "DOWN", "UNREACHABLE"].includes(rt.state);
  fill(box, 
    h("dl", { class: "kv" }, rows.map(([k, v]) => [h("dt", {}, k), h("dd", {}, v)])),
    rt.message
      ? (warn ? notice(rt.state === "STARTING" ? "info" : "warn", rt.message) : h("p", { class: "muted pad" }, rt.message))
      : null,
    rt.pods?.length ? podsTable(rt.pods, now) : null,
    rt.state === "NOT_DEPLOYED" ? h("p", { class: "faint pad" }, "Not running on k3s. Deploy to start it.") : null);
}

function podsTable(pods, now) {
  return h("div", { class: "table-wrap" },
    h("table", { class: "mini-table pods" },
      h("thead", {}, h("tr", {}, ["Pod", "Build", "State"].map((t) => h("th", {}, t)))),
      h("tbody", {}, pods.map((p) => h("tr", { class: p.stopping ? "stopping" : null },
        h("td", {},
          h("code", { class: "pod-name", title: p.name }, shortPod(p.name)),
          p.stopping ? h("span", { class: "tag" }, "stopping") : null,
          h("div", { class: "pod-sub" },
            h("span", { title: absTime(p.createdAt) }, timeAgo(p.createdAt, now)),
            " · ",
            h("span", { class: p.restarts > 0 ? "bad" : null }, `${p.restarts} ${p.restarts === 1 ? "restart" : "restarts"}`)),
          p.reason ? h("div", { class: "pod-reason" }, p.reason) : null),
        h("td", {}, p.build ? `#${p.build}` : "—"),
        h("td", { class: "pod-state", title: p.ready ? "ready" : "not ready" },
          p.phase || "?", " ",
          h("span", { class: p.ready ? "ok" : "bad", "aria-hidden": "true" }, p.ready ? "✓" : "✗"),
          h("span", { class: "sr-only" }, p.ready ? " (ready)" : " (not ready)")))))));
}

/** demo-7d9f8c6b5-x2x4z → …7d9f8c6b5-x2x4z when the app name prefix is obvious. */
const shortPod = (pod) => (pod.startsWith(name + "-") ? pod.slice(name.length + 1) : pod);

async function copyText(text, done) {
  try {
    await navigator.clipboard.writeText(text);
    toast(done, "ok", 2000);
  } catch {
    toast("Copy blocked by the browser.", "warn");
  }
}

function showNotice(level, message, detail = null) {
  const el = notice(level, message, detail, { label: "Dismiss", onClick: () => el.remove() });
  fill($("notices"), el);
}

// ======================================================================= deploy

async function deploy() {
  const btn = $("deploy");
  btn.disabled = true;
  fill(btn, h("span", { class: "spinner", "aria-hidden": "true" }), "Deploying…");
  try {
    const queued = builds.filter((b) => b.status === "QUEUED").map((b) => b.id);
    const b = await api.deployApp(name, queued);
    setBackendDown(false);
    fill($("notices"), );
    if (b.alreadyQueued) toast(`Build #${b.id} is already queued.`, "info");
    else toast(`Build #${b.id} ${b.status === "QUEUED" ? "queued" : "started"}.`, "ok");
    openBuild(b.id, b);
    loadHistory();
    poller?.now();
  } catch (e) {
    if (e.status === 404) notFound(true);
    else if (!handleOffline(e)) showNotice(e.status === 409 ? "warn" : "error", e.message);
  } finally {
    btn.disabled = false;
    fill(btn, "Deploy");
  }
}

// ======================================================================= build panel

function openBuild(id, known = null) {
  if (gone) return;
  bp.stream?.close();
  bp.id = id;
  bp.build = known || builds.find((b) => b.id === id) || (app?.lastBuild?.id === id ? app.lastBuild : null);
  bp.liveStep = null;
  bp.cancelRefused = false;
  bp.reconnecting = false;
  bp.failure = null;
  history.replaceState(null, "", appPageUrl(name, id));
  buildLog.reset("Loading log…");
  renderBuildPanel();
  renderHistory();

  bp.stream = buildLogStream(id, {
    onOpen() {
      if (bp.reconnecting) {
        bp.reconnecting = false;
        renderBuildStatus();
      }
    },
    onBuild(b) {
      if (!b) return;
      bp.build = b;
      if (bp.reconnecting) bp.reconnecting = false;
      renderBuildPanel();
      if (b.status === "QUEUED") buildLog.reset("Waiting in queue — the log starts when the build does.");
    },
    onLine(text) {
      const m = STEP_MARKER.exec(text);
      if (m && m[1] !== bp.liveStep) {
        bp.liveStep = m[1];
        if (bp.build?.status === "QUEUED") {
          bp.build = { ...bp.build, status: "RUNNING", startedAt: bp.build.startedAt || new Date().toISOString() };
        }
        if (bp.build) bp.build = { ...bp.build, step: STEPS[currentStep(bp.build)] };
        renderBuildPanel();
      }
      buildLog.append(text);
    },
    onEnd(b) {
      bp.stream = null;
      bp.reconnecting = false;
      if (b) bp.build = b;
      if (bp.build?.status === "QUEUED" || !buildLog.size) buildLog.reset("The build wrote no log.");
      renderBuildPanel();
      loadHistory();
      poller?.now();
    },
    onReconnecting() {
      bp.reconnecting = true;
      renderBuildStatus();
    },
    onFail: () => explainStreamFailure(id),
  });
}

/** The stream was refused: was the build deleted, or is something else wrong? */
async function explainStreamFailure(id) {
  bp.stream = null;
  bp.reconnecting = false;
  try {
    bp.build = await api.getBuild(id);
    bp.failure = "The live log couldn't be opened.";
  } catch (e) {
    if (e.status === 404) {
      bp.build = null;
      bp.failure = `Build #${id} doesn't exist (any more).`;
    } else {
      handleOffline(e);
      bp.failure = `The log couldn't be loaded: ${e.message}`;
    }
  }
  if (bp.id === id) renderBuildPanel();
}

function renderBuildPanel() {
  const b = bp.build;
  const has = bp.id !== null;
  $("build-title").textContent = has ? `Build #${bp.id}` : "Build";
  $("raw-log").hidden = !has;
  if (has) $("raw-log").href = api.buildLogTextUrl(bp.id);
  $("stepper").hidden = !has || !b;
  $("build-panel").querySelector(".log-panel").hidden = !has;
  if (b) renderStepper(b);
  renderBuildStatus();
  renderCancel();
  renderBuildResult();
  renderHistory();
}

/** Current step: the live "==> STEP" marker while running, else what the backend stored. */
function currentStep(b) {
  if (b.status === "RUNNING" && bp.liveStep) {
    return Math.max(STEPS.indexOf(bp.liveStep), STEPS.indexOf(b.step));
  }
  return STEPS.indexOf(b.step);
}

function renderStepper(b) {
  const cur = currentStep(b);
  const items = STEPS.map((s, i) => {
    let state = "todo";
    if (b.status === "SUCCEEDED") state = "done";
    else if (b.status === "RUNNING") state = i < cur ? "done" : i === Math.max(cur, 0) ? "current" : "todo";
    else if (b.status === "FAILED") state = i < cur ? "done" : i === Math.max(cur, 0) ? "failed" : "todo";
    else if (b.status === "CANCELLED") state = cur < 0 ? "cancelled" : i < cur ? "done" : "cancelled";
    const icon = { done: "✓", current: "", failed: "✗", cancelled: "–", todo: String(i + 1) }[state];
    const what = { done: "done", current: "running", failed: "failed", cancelled: "cancelled", todo: "not reached" }[state];
    return h("li", { class: `step step-${state}`, "aria-current": state === "current" ? "step" : null },
      h("span", { class: "step-dot", "aria-hidden": "true" }, icon),
      h("span", { class: "step-label" }, STEP_LABELS[s]),
      h("span", { class: "sr-only" }, ` (${what})`));
  });
  fill($("stepper"), ...items);
}

function renderBuildStatus() {
  const b = bp.build;
  const box = $("build-status");
  if (!b) {
    fill(box, );
    return;
  }
  fill(box, 
    badge(b.status, { build: true }),
    b.commitSha ? h("span", { class: "muted", title: b.commitSha }, "commit ", h("code", {}, b.commitSha.slice(0, 7))) : null,
    h("span", { class: "muted", id: "build-time", title: absTime(b.finishedAt || b.startedAt || b.queuedAt) }, buildTime(b)),
    bp.reconnecting ? h("span", { class: "reconnecting" }, h("span", { class: "spinner", "aria-hidden": "true" }), "reconnecting…") : null);
}

function buildTime(b) {
  const since = (iso) => (iso ? (Date.now() - Date.parse(iso)) / 1000 : null);
  if (b.status === "RUNNING") return b.startedAt ? `running for ${formatDuration(since(b.startedAt))}` : "running";
  if (b.status === "QUEUED") return `queued ${formatDuration(since(b.queuedAt))} ago`;
  if (b.durationSeconds !== null && b.durationSeconds !== undefined) return `took ${formatDuration(b.durationSeconds)}`;
  return timeAgo(b.finishedAt || b.queuedAt);
}

/** Every second: the elapsed time of a running or queued build. */
function tick() {
  const b = bp.build;
  const el = document.getElementById("build-time");
  if (el && b && isActiveBuild(b)) el.textContent = buildTime(b);
}

function renderCancel() {
  const btn = $("cancel");
  const b = bp.build;
  btn.hidden = !b || !isActiveBuild(b) || bp.cancelRefused;
  if (btn.hidden) return;
  const deploying = b.status === "RUNNING" && currentStep(b) === STEPS.indexOf("DEPLOY");
  btn.disabled = deploying || btn.dataset.busy === "1";
  btn.title = deploying ? "Can't cancel during DEPLOY: the rollout has started" : `Cancel build #${b.id}`;
}

function renderBuildResult() {
  const box = $("build-result");
  const b = bp.build;
  const parts = [];
  if (bp.failure) parts.push(notice("error", bp.failure, null, { label: "Retry", onClick: () => openBuild(bp.id) }));
  if (bp.id === null) {
    parts.push(h("div", { class: "empty empty-sm" },
      h("h3", {}, "Not deployed yet"),
      h("p", {}, "Deploy builds the app from its Git repository and runs it on k3s."),
      h("button", { class: "btn btn-primary", type: "button", onclick: deploy }, "Deploy now")));
  } else if (b?.status === "FAILED") {
    parts.push(notice("error", b.step ? `Build failed in ${b.step}` : "Build failed", b.error || null));
  } else if (b?.status === "SUCCEEDED") {
    const url = safeUrl(app?.url);
    const latest = app?.lastBuild?.id === b.id;
    const live = latest && url && app.status === "RUNNING";
    let detail = null;
    if (!latest) detail = "A newer build has replaced it since.";
    else if (!live && app) detail = `The app isn't running now (${app.status.toLowerCase().replace(/_/g, " ")}) — see Runtime.`;
    parts.push(h("div", { class: "notice notice-ok", role: "status" },
      h("span", { class: "icon", "aria-hidden": "true" }, "✓"),
      h("div", { class: "body" },
        live
          ? ["Live at ", h("a", { href: url, target: "_blank", rel: "noopener" }, url + " ↗")]
          : "Deployed successfully.",
        detail ? h("div", { class: "detail" }, detail) : null)));
  } else if (b?.status === "CANCELLED") {
    parts.push(notice("info", b.step ? `Cancelled during ${b.step}` : "Cancelled before it started"));
  } else if (b?.status === "QUEUED") {
    parts.push(notice("info", "Waiting in queue…", "Builds run one at a time; this one starts when the current one has finished."));
  }
  fill(box, ...parts);
}

// ---- cancel

async function cancelBuild() {
  const id = bp.id;
  const btn = $("cancel");
  btn.dataset.busy = "1";
  btn.disabled = true;
  fill(btn, h("span", { class: "spinner", "aria-hidden": "true" }), "Cancelling…");
  try {
    const b = await api.cancelBuild(id);
    if (b.stopping) {
      toast(`Stopping build #${id}…`, "info");
    } else if (b.status === "CANCELLED") {
      toast(`Build #${id} cancelled.`, "ok");
    } else {
      toast(`Build #${id} had already finished (${b.status}).`, "info");
    }
    if (bp.id === id && !b.stopping) {
      bp.build = b;
    }
  } catch (e) {
    if (e.status === 409) {
      if (bp.id === id) bp.cancelRefused = true;
      showNotice("warn", e.message);
    } else if (e.status === 404) {
      toast(`Build #${id} doesn't exist any more.`, "warn");
      loadHistory();
    } else if (!handleOffline(e)) {
      showNotice("error", e.message);
    }
  } finally {
    delete btn.dataset.busy;
    fill(btn, "Cancel build");
    renderBuildPanel();
    loadHistory();
  }
}

// ======================================================================= history

let historyKey = null;

function renderHistory() {
  const box = $("history");
  if (!box) return;
  const now = Date.now();
  const key = JSON.stringify(builds) + bp.id + JSON.stringify(bp.build) + builds.map((b) => timeAgo(b.finishedAt || b.startedAt || b.queuedAt, now)).join();
  if (key === historyKey) return;
  historyKey = key;

  if (!builds.length) {
    fill(box, h("p", { class: "faint pad" }, "No builds yet."));
    return;
  }
  fill(box, h("ul", { class: "history" }, builds.map((listed) => {
    // the open build's stream is newer than the list
    const b = listed.id === bp.id && bp.build?.id === listed.id ? bp.build : listed;
    const when = b.finishedAt || b.startedAt || b.queuedAt;
    let step = null;
    if (b.status === "FAILED" && b.step) step = h("span", { class: "why" }, `failed in ${b.step}`);
    else if (b.status === "RUNNING" && b.step) step = h("span", { class: "muted" }, `in ${b.step}`);
    else if (b.status === "CANCELLED" && b.step) step = h("span", { class: "muted" }, `in ${b.step}`);
    return h("li", {},
      h("button", {
        type: "button",
        class: "history-row" + (b.id === bp.id ? " open" : "") + (isActiveBuild(b) ? " active" : ""),
        "aria-current": b.id === bp.id ? "true" : null,
        title: b.error || `Show the log of build #${b.id}`,
        onclick: () => {
          if (b.id !== bp.id) openBuild(b.id);
          $("build-panel").scrollIntoView({ behavior: "smooth", block: "start" });
        },
      },
      h("span", { class: "row1" },
        h("span", { class: "id" }, `#${b.id}`),
        badge(b.status, { build: true, small: true }),
        step),
      h("span", { class: "row2" },
        b.commitSha ? h("code", {}, b.commitSha.slice(0, 7)) : null,
        b.durationSeconds !== null && b.durationSeconds !== undefined ? h("span", {}, formatDuration(b.durationSeconds)) : null,
        h("span", { title: absTime(when) }, timeAgo(when, now)))));
  })));
}

// ======================================================================= app (pod) logs

const pod = {
  stream: null,
  retry: null,
  lastNote: null,
  gen: 0, // invalidates answers of requests that were superseded
};

function podStatus(...parts) {
  fill($("pod-status"), ...parts);
}

/** (Re)loads the app log according to the controls: a one-off tail, or a follow stream. */
function loadPodLog() {
  stopPodLog();
  const gen = ++pod.gen;
  const tail = Number($("tail").value);
  if ($("follow").checked) {
    podLog.reset("Connecting…");
    followPodLog(gen, tail);
  } else {
    podLog.reset("Loading…");
    tailPodLog(gen, tail, $("previous").checked);
  }
}

function stopPodLog() {
  pod.stream?.close();
  pod.stream = null;
  clearTimeout(pod.retry);
  pod.retry = null;
  pod.lastNote = null;
}

async function tailPodLog(gen, tail, previous) {
  podStatus(h("span", { class: "spinner", "aria-hidden": "true" }));
  try {
    const { text, pod: podName } = await api.podLog(name, tail, previous);
    if (gen !== pod.gen) return;
    podLog.reset(previous ? "The previous container wrote no log." : "The app hasn't written any log yet.");
    podLog.appendText(text);
    podStatus(podName ? h("span", { class: "muted" }, (previous ? "previous container of pod " : "pod "),
      h("code", {}, podName)) : "");
  } catch (e) {
    if (gen !== pod.gen) return;
    podStatus();
    podLog.reset(podErrorText(e));
  }
}

function followPodLog(gen, tail) {
  podStatus(h("span", { class: "spinner", "aria-hidden": "true" }), h("span", { class: "muted" }, "connecting…"));
  pod.stream = podLogStream(name, tail, {
    onPod(p) {
      pod.lastNote = null;
      podStatus(h("span", { class: "live-dot", "aria-hidden": "true" }),
        h("span", { class: "muted" }, "Following pod ", h("code", {}, p?.name || "?"), p?.build ? ` (build #${p.build})` : ""));
      if (podLog.size) podLog.system(`— following pod ${p?.name || "?"} —`);
    },
    onLine: (text) => podLog.append(text),
    onEnd(reason) {
      pod.stream = null;
      podLog.system(`— stream ended: ${reason} —`);
      podStatus(h("span", { class: "muted" }, "stream ended"));
      if (gen === pod.gen && $("follow").checked) {
        pod.retry = setTimeout(() => gen === pod.gen && followPodLog(gen, tail), 3000);
      }
    },
    onError: () => {
      pod.stream = null;
      diagnosePodLog(gen, tail);
    },
  });
}

/** A follow stream failed: ask for one line to learn why (EventSource doesn't say). */
async function diagnosePodLog(gen, tail) {
  let note;
  try {
    await api.podLog(name, 1);
    note = "Log stream interrupted.";
  } catch (e) {
    note = podErrorText(e);
  }
  if (gen !== pod.gen) return;
  if (note !== pod.lastNote) {
    if (!podLog.size) podLog.reset(note);
    else podLog.system(`— ${note} —`);
    pod.lastNote = note;
  }
  podStatus(h("span", { class: "muted" }, "retrying every 5 s…"));
  if ($("follow").checked) pod.retry = setTimeout(() => gen === pod.gen && followPodLog(gen, tail), 5000);
}

function podErrorText(e) {
  if (handleOffline(e)) return api.BACKEND_DOWN;
  if (e.status === 404) return "No pod running (not deployed yet?).";
  if (e.status === 409) return e.message || "Container is starting — no log yet.";
  return e.message;
}

function closeStreams() {
  bp.stream?.close();
  bp.stream = null;
  pod.gen++;
  stopPodLog();
}

// ======================================================================= delete

function setupDeleteDialog() {
  const dialog = $("delete-dialog");
  const input = $("delete-confirm");
  const ok = $("delete-ok");
  $("delete-name").textContent = name;
  $("delete-name-2").textContent = name;
  input.addEventListener("input", () => {
    ok.disabled = input.value.trim() !== name;
    fill($("delete-error"), );
  });
  $("delete-cancel").addEventListener("click", () => dialog.close());
  $("delete-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    if (input.value.trim() !== name) return;
    ok.disabled = true;
    fill(ok, h("span", { class: "spinner", "aria-hidden": "true" }), "Deleting…");
    try {
      await api.deleteApp(name);
      gone = true;
      closeStreams();
      setFlash(`App ${name} deleted.`);
      location.href = "/";
      return;
    } catch (err) {
      let msg = err.message;
      if (err.status === 404) {
        setFlash(`App ${name} was already deleted.`, "info");
        location.href = "/";
        return;
      }
      if (err.status === 409) msg = "A build is queued or running — cancel it first, then delete.";
      else if (err.status === 503) msg = "Kubernetes (k3s) isn't reachable — nothing was deleted.";
      else if (err.offline) msg = api.BACKEND_DOWN;
      fill($("delete-error"), notice(err.status === 409 ? "warn" : "error", msg,
        err.status === 503 ? api.K3S_HINT : null));
    }
    ok.disabled = input.value.trim() !== name;
    fill(ok, "Delete app");
  });
}

function openDeleteDialog() {
  const input = $("delete-confirm");
  input.value = "";
  $("delete-ok").disabled = true;
  fill($("delete-error"), );
  $("delete-dialog").showModal();
  input.focus();
}
