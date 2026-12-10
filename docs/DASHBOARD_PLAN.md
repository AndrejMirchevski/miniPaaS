# MiniPaaS dashboard — plan

A web dashboard for the finished backend (docs/BACKEND_PLAN.md, stages 1–10). Status: **built**:
apps list, new-app form and app page are implemented and tested in Firefox against k3s. Where
the implementation differs from this plan, see [Built: differences from the plan](#built-differences-from-the-plan).

## Constraints

- Plain HTML + CSS + vanilla JS (ES modules) in `backend/src/main/resources/static/`, served by
  Spring Boot at `http://127.0.0.1:8080/`. No framework, no build step, **no CDN, no web fonts,
  no icon fonts**: system font stacks, icons as inline SVG / Unicode. Works fully offline.
- Same origin as the API → no CORS, no backend changes needed. `/` → `index.html` through Spring
  Boot's welcome page.
- Dark theme (Vercel/Heroku-like), readable on a projector, responsive.
- Data is always inserted with `textContent` / DOM nodes, **never `innerHTML`** (log lines, error
  messages and app names come from outside).

## Files

```
backend/src/main/resources/static/
  index.html          Apps list
  new.html            New app form
  app.html            App page (?name=<app>[&build=<id>])
  favicon.svg
  css/
    app.css           theme variables, layout, table/cards, badges, log panel, stepper, dialogs
  js/
    api.js            fetch wrapper + error mapping; one function per endpoint
    ui.js             h() DOM builder, badge(), timeAgo(), toast(), banner(), confirmDialog(), poller()
    logpanel.js       LogPanel: batched append, auto-scroll, line cap, clear, "jump to end"
    stream.js         EventSource helpers: buildLogStream(), podLogStream()
    apps.js           page script for index.html
    new-app.js        page script for new.html
    app.js            page script for app.html
backend/src/test/java/dev/minipaas/backend/web/DashboardTest.java
```

Separate pages instead of a hash-router SPA: no router code, browser back/refresh just work, each
page script stays small. Shared code is imported as modules. Estimated ~1 500 lines in total.

## Look

- Colors as CSS variables: background `#0a0a0a`, surfaces `#111`/`#171717`, borders `#262626`,
  text `#ededed`, muted `#a1a1a1`, accent blue.
- Fonts: `system-ui, -apple-system, "Segoe UI", Roboto, "Noto Sans", sans-serif`; logs
  `ui-monospace, "JetBrains Mono", "DejaVu Sans Mono", monospace` (whatever is installed).
- Projector-friendly: base font 18 px, log panels 15 px, high contrast. A **"A+" toggle** in the
  header switches to large text (root `font-size` scale, remembered in `localStorage`).
- **Badges** (dot + text, never color alone):

  | Status | Color |
  |---|---|
  | RUNNING / SUCCEEDED | green |
  | BUILDING / build RUNNING | blue, pulsing dot (off with `prefers-reduced-motion`) |
  | QUEUED | blue outline |
  | STARTING | yellow |
  | FAILED | red |
  | DOWN, UNKNOWN, NOT_DEPLOYED, CANCELLED | grey |

- Responsive: the apps table becomes stacked cards below ~760 px; the app page goes from two
  columns (log | runtime + history) to one below 960 px, so a 1024×768 projector still gets
  two columns (also with "A+").
- Times: "3 min ago", absolute local time in the `title` tooltip; refreshed on every poll.

## Error handling (api.js)

Every call goes through `request()` and either returns data or throws an `ApiError
{status, title, message, fieldErrors}`:

| Case | What the user sees |
|---|---|
| `fetch` throws (backend down) | Red top banner "Can't reach the MiniPaaS backend at 127.0.0.1:8080 — is it running? Retrying…"; last data stays visible, dimmed. Banner disappears on the next success. |
| `application/problem+json` | `detail` as the message, `errors` as field errors (form). Never raw JSON. |
| 404 | Page-specific text ("App 'x' doesn't exist", with a link back to the list). |
| 409 | Shown as a yellow notice with the backend's `detail` (already written for humans). |
| 503 (k3s) | "Kubernetes (k3s) isn't reachable — `systemctl status k3s`". |
| other non-JSON / 5xx | "Unexpected error (HTTP 500)". |
| `runtime.state = UNREACHABLE` (status UNKNOWN) | Yellow banner "k3s isn't reachable: app states are unknown" + `runtime.message`. |

Polling uses `setTimeout` after each response (never overlapping requests), pauses while the tab
is hidden, and backs off to 10 s while the backend is down.

## Pages and API use

### 1. Apps list — `index.html`

| API | Use |
|---|---|
| `GET /api/apps` | On load and every **3 s**. Rows updated in place, keyed by name (no flicker). |

- Columns: **Name** (link to `app.html?name=`), **Status** badge, **URL** (`url`, opens in a new
  tab; dimmed unless RUNNING), **Last build** `#12 · SUCCEEDED · 3 min ago` (time =
  `finishedAt ?? startedAt ?? queuedAt`; FAILED shows the step: "failed in BUILD").
- Header: "New app" button; summary "3 apps · 2 running".
- Empty state: "No apps yet" + "Create your first app".
- UNKNOWN banner when any app's runtime is UNREACHABLE.
- Flash message after a delete ("App demo deleted"), passed via `sessionStorage`.

### 2. New app — `new.html`

| API | Use |
|---|---|
| `POST /api/apps` `{name, gitUrl, subfolder?, port?}` | Submit. Empty subfolder/port are left out (backend defaults `.` / 8080). |
| `POST /api/apps/{name}/deploy` | Only if "Deploy right away" is ticked (default on). |

- Fields with help text: name ("lowercase letters, digits, '-'; becomes `<name>.localhost`",
  live preview of the URL), Git URL (`https://…` or `file:///…`), subfolder (placeholder `.`),
  port (placeholder 8080).
- **201** → go to `app.html?name=<name>` (with the new build open if deployed).
- **400** → each entry of `errors` under its field (red border + message); keys that match no field
  and a `detail` without `errors` (e.g. malformed JSON) go to a summary box above the button. First
  invalid field gets focus. Errors clear when the field is edited.
- **409** (name taken) → the message under the name field.
- Submit button disabled with a spinner while the request runs (no double submit).

### 3. App page — `app.html?name=<app>[&build=<id>]`

Layout: header (name, badge, URL, git URL / subfolder / port, **Deploy**, **Delete**) → build panel
(stepper + log) → app logs panel → side column: runtime card, build history.

| API | Use |
|---|---|
| `GET /api/apps/{name}` | On load and every **3 s**: badge, URL, `runtime`, `lastBuild`. 404 → "not found" page. When `lastBuild.id`/`status` changes (e.g. a deploy from curl), history is reloaded and a new active build is opened in the log panel. |
| `GET /api/apps/{name}/builds` | On load, after deploy/cancel, after a build's `end`, on `lastBuild` change. |
| `POST /api/apps/{name}/deploy` | **Deploy** button. 202 → open that build's log. If it was already queued: note "Build #12 is already queued". |
| `GET /api/builds/{id}/logs` (SSE) | Build log, live **and** replay (finished builds replay and send `end` at once: one code path). |
| `POST /api/builds/{id}/cancel` | **Cancel** button. |
| `GET /api/builds/{id}` | Only after an SSE failure, to tell "build deleted" (404) from "backend down". |
| `GET /api/builds/{id}/log` | "Raw log" link (opens the text in a new tab). |
| `GET /api/apps/{name}/logs?tail=N[&previous=true]` | App log, follow off; header `X-Minipaas-Pod` shown as "pod demo-7d9…". Also used to get the error message when a follow stream fails. |
| `GET /api/apps/{name}/logs?follow=true&tail=N` (SSE) | App log, follow on. |
| `DELETE /api/apps/{name}` | **Delete** after confirmation. |

**Build log + stepper**
- Opened for: `?build=` if given, else the active build, else the latest one. The open build is
  kept in the URL (`history.replaceState`), so refresh keeps it.
- Events: `build` (JSON) → title "Build #12 · RUNNING · commit abc1234", stepper position from
  `step`; `line` → append, and a line `==> CLONE|WARM|BUILD|PUSH|DEPLOY` advances the stepper
  live; `end` (JSON, final build) → stepper final state, **`es.close()`** (otherwise EventSource
  would reconnect), refresh app + history.
- Stepper `CLONE → WARM → BUILD → PUSH → DEPLOY`: done ✓ green, current blue pulsing, failed ✗ red
  (= `step` of a FAILED build), not reached grey; CANCELLED greys out from the current step;
  QUEUED shows "Waiting in queue…". Elapsed time of the running build ticks every second; final
  duration from `durationSeconds`.
- FAILED → red box with `error` above the log. SUCCEEDED → green "Live at <url>" link.
- Connection drop mid-build: EventSource reconnects by itself and the backend resumes after
  `Last-Event-ID` (no duplicates); the panel shows "reconnecting…" meanwhile. A permanent failure
  (non-200) → `GET /api/builds/{id}` to explain.
- Opening another build closes the previous stream first (browsers allow only 6 connections per
  host over HTTP/1.1); all streams are closed on `pagehide`.

**LogPanel** (build + app logs): monospace, dark inset, lines appended in batches per animation
frame (replay of thousands of lines stays smooth), ANSI escape codes stripped, keeps the last
10 000 lines. Auto-scroll while at the bottom; scrolling up pauses it and shows a "↓ Jump to end"
button. Lines with `ERROR` / `WARN` / `==>` subtly highlighted. "Copy" and "Clear" buttons.

**Cancel**
- Shown only while the open build is QUEUED/RUNNING; disabled (tooltip "can't cancel during
  DEPLOY") once `==> DEPLOY` is seen.
- 200 → "Build #12 cancelled"; 202 → "Stopping…" (the `end` event follows); **409** → yellow
  notice with the backend's message ("…can no longer be cancelled: the DEPLOY step has started"),
  button hidden; 404 → reload history.

**Build history**: newest first; per row `#id`, status badge, step ("failed in PUSH"), short
commit, duration, time ago; error as tooltip. The open build is highlighted; click = open its log
(replay). Active rows pulse.

**App logs**
- Controls: tail (100 / 200 / 1000), "Previous container (after a crash)" checkbox (disabled while
  following), **Follow** toggle, Refresh.
- Follow off: one `GET …/logs?tail=N`; pod name shown.
- Follow on: EventSource; `pod` → "Following pod demo-7d9… (build #12)"; `line` → append; `end`
  `{reason}` → close, grey line "— stream ended: pod replaced —". If Follow is still on, it
  reopens after 3 s (so after a redeploy it picks up the new pod by itself).
- `onerror` → **close at once** (no ids: a browser reconnect would repeat the tail), then
  `GET …/logs?tail=1` to get the real reason: 404 "No pod running (not deployed yet?)", 409
  "Container is starting — no log yet", 503 k3s down. With Follow on, retry every 5 s.

**Runtime card** (from `runtime`): state, `ready/desired` ("1/1 ready"), image (monospace, copy
button), `message` highlighted when STARTING/DOWN/UNREACHABLE; pods table: name, build #, phase,
ready ✓/✗, restarts, reason, age, "stopping" tag.

**Delete**: native `<dialog>`: "This deletes the Deployment, Service, Ingress, all builds and logs
of demo." Type the app name to enable the red button. 204 → back to the list with a flash message;
409 → "A build is running — cancel it first"; 503 → "k3s isn't reachable — nothing was deleted".

## Automated test

`web/DashboardTest` (`@SpringBootTest` + MockMvc, same mocks as `AppControllerTest`, so it never
touches k3s):
1. `GET /` → welcome page forwards to `index.html`; `GET /index.html` → 200, `text/html`, contains
   `<title>MiniPaaS`.
2. `new.html`, `app.html`, `css/app.css`, `js/api.js` → 200 with the right content types (JS must be
   `text/javascript` / `application/javascript` or ES modules don't load).
3. **Offline guard**: scans every file under `static/` and fails on any external reference —
   `http(s)://` or protocol-relative `//` in `src`/`href`/`url(...)`/`@import`/`import … from`.

## Manual test checklist

Start: `cd backend && mvn -q clean package -DskipTests && java -jar target/*.jar`, open
`http://127.0.0.1:8080/`. Run once online, then once with the cable unplugged.

1. [ ] List loads; empty state shown with no apps; DevTools Network shows only requests to 127.0.0.1.
2. [ ] New app with an invalid name (`Demo_1`), `ftp://x` URL, subfolder `../x`, port `70000` → a
       message under each field, nothing raw.
3. [ ] Duplicate name → message under the name field.
4. [ ] Valid app (`file:///home/andrej/minipaas`, `demo-app`), "Deploy right away" → app page with the
       live log; stepper walks CLONE→…→DEPLOY; log auto-scrolls; scrolling up pauses it; "Jump to
       end" works.
5. [ ] Build ends: stepper all green, "Live at" link works, badge RUNNING (list too, within 3 s);
       the log stream is closed (Network: no reconnect).
6. [ ] Deploy again; **Cancel** during BUILD → CANCELLED, stepper greyed from BUILD.
7. [ ] Deploy again; Cancel during DEPLOY → yellow 409 notice, build still SUCCEEDS.
8. [ ] Click an old build in the history → its log replays; URL has `&build=`; refresh keeps it.
9. [ ] App logs: tail shows pod name; Follow on → `curl http://demo.localhost` lines appear live.
10. [ ] Follow on, redeploy → "stream ended: pod replaced", then the new pod's log follows by itself.
11. [ ] Deploy from curl (`POST /api/apps/demo/deploy`) while the page is open → page picks up the
        new build.
12. [ ] App with the wrong port (e.g. 9090) → FAILED in DEPLOY, red error box, stepper ✗ on DEPLOY.
13. [ ] `sudo systemctl stop k3s` → yellow "k3s isn't reachable" banner, badges UNKNOWN, app logs show
        the 503 message, Delete shows "nothing was deleted". Start k3s → back to normal.
14. [ ] Stop the backend → red "backend not reachable" banner on every page, no JS errors; start it →
        banner goes away on its own.
15. [ ] `app.html?name=nope` → friendly "not found" page.
16. [ ] Delete: button stays disabled until the name is typed; delete while building → 409 message;
        delete → list with "App demo deleted".
17. [ ] Projector: 1280×720 / 1024×768 window, "A+" on → everything readable, no horizontal scroll;
        phone width → cards layout.
18. [ ] Firefox and Chromium.

App page, tested in headless Firefox (2026-12-10): 4, 5, 6, 7 (cancel forced during DEPLOY),
10, 11, 15, 16, 17 (1024×768 with and without "A+", phone width). Not yet tested there: 8, 9,
12, 13, 14, Chromium.

## Built: differences from the plan

What was built differs from the sections above in these points:

- **New-app validation** (step 2) needed one backend change after all: `POST /api/apps` now
  reports *every* invalid field in `errors` at once (before, only the first), so the form can
  mark all of them in one go.
- **"Live at <url>"** after a SUCCEEDED build is shown only when that build is the app's latest
  and the app is RUNNING. Otherwise: "Deployed successfully", plus why it isn't live (a newer
  build replaced it, or the app isn't running, e.g. its Deployment was removed).
- **Pods table** in the runtime card has three columns: pod (name without the `<app>-` prefix,
  "stopping" tag, then age · restarts and the reason below it), build #, state (phase + ✓/✗).
  This keeps it inside the narrow side column.
- **Two columns down to 960 px** (plan: ~1100). The side column shrinks with the window
  (`clamp(17rem, 34%, 24rem)`).
- **Build history** shows the open build's newest state from its live stream, so its row
  doesn't lag behind the log (e.g. "in DEPLOY" while the list still says CLONE).
- **QUEUED → RUNNING** is detected from the first `==> STEP` line of the stream, since the
  `build` event at the start of the stream still says QUEUED.

### Firefox workaround: don't close an EventSource inside its `end` handler

Both streams end with an `end` event, after which the client must close the EventSource
(otherwise it reconnects). Calling `es.close()` **inside** the `end` handler made Firefox
drop the *other* open stream a few seconds later: the pod log stream failed with "The
connection … was interrupted while the page was loading" and the backend logged a broken
pipe, instead of the pod stream's own `end`. It happened only with a build stream and a pod
stream open at the same time (the normal case on the app page while deploying with Follow on);
curl and a single stream were fine.

Workaround (`js/stream.js`, `closeAfterEnd()`): on `end`, mark the stream finished (no handler
runs after that) and close it on the `error` event that EventSource fires when the server
completes the response, or after 1.5 s at the latest.

## Decisions (confirmed)

1. Separate HTML pages (not a single-page app with a router).
2. New-app form: "Deploy right away" checkbox, on by default.
3. Delete confirmation by typing the app name.
4. "A+" large-text toggle for the projector.
5. Poll every 3 s (list and app page).
