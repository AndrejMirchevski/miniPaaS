// Apps list (index.html): GET /api/apps every 3 s, rows updated in place.

import { listApps, K3S_HINT } from "./api.js";
import {
  h, badge, timeAgo, absTime, poll, setBanner, clearBanner, initChrome, showFlash, safeUrl, appPageUrl,
} from "./ui.js";

initChrome();
showFlash();

const box = document.getElementById("apps");
const summary = document.getElementById("summary");

let tbody = null;
const rows = new Map(); // name -> {tr, key}

poll(async () => render(await listApps()), {
  onError: (e) => setBanner("list", "error", e.message),
});

function render(apps) {
  clearBanner("list");
  renderSummary(apps);
  renderK3sBanner(apps);

  if (apps.length === 0) {
    tbody = null;
    rows.clear();
    box.replaceChildren(emptyState());
    return;
  }
  if (!tbody) {
    tbody = h("tbody");
    box.replaceChildren(
      h("table", { class: "apps-table" },
        h("thead", {}, h("tr", {},
          h("th", {}, "Name"), h("th", {}, "Status"), h("th", {}, "URL"), h("th", {}, "Last build"))),
        tbody));
  }

  const now = Date.now();
  const seen = new Set();
  for (const app of apps) {
    seen.add(app.name);
    const key = JSON.stringify(app) + lastBuildTime(app.lastBuild, now);
    const old = rows.get(app.name);
    let tr = old?.tr;
    if (!old || old.key !== key) {
      tr = row(app, now);
      if (old) old.tr.replaceWith(tr);
      rows.set(app.name, { tr, key });
    }
    tbody.append(tr); // keeps the backend's order (by name); moving a node is cheap
  }
  for (const [name, { tr }] of rows) {
    if (!seen.has(name)) {
      tr.remove();
      rows.delete(name);
    }
  }
}

function renderSummary(apps) {
  const count = (s) => apps.filter((a) => a.status === s).length;
  const parts = [`${apps.length} ${apps.length === 1 ? "app" : "apps"}`];
  const running = count("RUNNING");
  if (apps.length) parts.push(`${running} running`);
  if (count("BUILDING")) parts.push(`${count("BUILDING")} building`);
  const broken = count("FAILED") + count("DOWN");
  if (broken) parts.push(`${broken} need attention`);
  summary.textContent = parts.join(" · ");
}

function renderK3sBanner(apps) {
  const unreachable = apps.find((a) => a.runtime?.state === "UNREACHABLE");
  if (unreachable) {
    setBanner("k3s", "warn", "Kubernetes (k3s) isn't reachable — app states are unknown.",
      [unreachable.runtime.message, K3S_HINT].filter(Boolean).join(" · "));
  } else {
    clearBanner("k3s");
  }
}

function row(app, now) {
  const href = appPageUrl(app.name);
  const url = safeUrl(app.url);
  const source = app.gitUrl + (app.subfolder && app.subfolder !== "." ? ` · ${app.subfolder}` : "");
  return h("tr", {
    onclick: (e) => {
      if (!e.target.closest("a")) location.href = href;
    },
  },
  h("td", { "data-label": "Name" },
    h("a", { class: "app-name", href }, app.name),
    h("div", { class: "app-source", title: source }, source)),
  h("td", { "data-label": "Status" }, badge(app.status)),
  h("td", { "data-label": "URL" },
    url
      ? h("a", {
        class: "app-url" + (app.status === "RUNNING" ? "" : " inactive"),
        href: url,
        target: "_blank",
        rel: "noopener",
        title: app.status === "RUNNING" ? "Open the app" : "The app isn't running right now",
      }, url.replace(/^https?:\/\//, "") + " ↗")
      : h("span", { class: "faint" }, "—")),
  h("td", { "data-label": "Last build" }, lastBuild(app.lastBuild, now)));
}

const buildTime = (b) => b.finishedAt ?? b.startedAt ?? b.queuedAt;
const lastBuildTime = (b, now) => (b ? timeAgo(buildTime(b), now) : "");

function lastBuild(b, now) {
  if (!b) return h("span", { class: "faint" }, "Never deployed");
  const when = buildTime(b);
  let why = null;
  if (b.status === "FAILED" && b.step) why = `failed in ${b.step}`;
  else if (b.status === "RUNNING" && b.step) why = `in ${b.step}`;
  return h("div", { class: "last-build" },
    h("span", { class: "id" }, `#${b.id}`),
    badge(b.status, { build: true, small: true }),
    h("span", { class: "when", title: absTime(when) }, timeAgo(when, now)),
    why ? h("span", { class: b.status === "FAILED" ? "why" : "muted" }, why) : null);
}

function emptyState() {
  return h("div", { class: "empty" },
    h("h2", {}, "No apps yet"),
    h("p", {}, "Register a Git repository and MiniPaaS builds and runs it at http://<name>.localhost."),
    h("a", { class: "btn btn-primary", href: "/new.html" }, "Create your first app"));
}
