// New app form (new.html): POST /api/apps, then optionally POST /api/apps/{name}/deploy.

import { createApp, deployApp, listApps } from "./api.js";
import { h, notice, initChrome, showFlash, setFlash, handleOffline, setBackendDown, appPageUrl } from "./ui.js";

initChrome();
showFlash();

const FIELDS = ["name", "gitUrl", "subfolder", "port"];
const LABELS = { name: "Name", gitUrl: "Git URL", subfolder: "Subfolder", port: "Port" };

const form = document.getElementById("new-app");
const submit = document.getElementById("submit");
const formErrors = document.getElementById("form-errors");
const preview = document.getElementById("url-preview");
const input = (f) => document.getElementById(f);

// ---- live URL preview

input("name").addEventListener("input", () => {
  const name = input("name").value.trim();
  preview.replaceChildren("http://", name ? h("strong", {}, name) : h("em", {}, "name"), ".localhost");
});

// ---- errors clear when the field is edited

for (const f of FIELDS) {
  input(f).addEventListener("input", () => setFieldError(f, null));
}

// ---- suggest Git URLs of existing apps (best effort)

listApps()
  .then((apps) => {
    const urls = [...new Set(apps.map((a) => a.gitUrl))];
    document.getElementById("git-urls").replaceChildren(...urls.map((u) => h("option", { value: u })));
  })
  .catch(handleOffline);

// ---- submit

form.addEventListener("submit", async (e) => {
  e.preventDefault();
  clearErrors();

  const body = {
    name: input("name").value.trim(),
    gitUrl: input("gitUrl").value.trim(),
  };
  const subfolder = input("subfolder").value.trim();
  if (subfolder) body.subfolder = subfolder;

  const port = input("port").value.trim();
  if (port) {
    if (!/^\d+$/.test(port)) {
      showErrors({ port: "must be a whole number, e.g. 8080" });
      return;
    }
    body.port = Number(port);
  }

  setBusy(true, "Creating…");
  let app;
  try {
    app = await createApp(body);
    setBackendDown(false);
  } catch (err) {
    setBusy(false);
    if (err.status === 409) showErrors({ name: err.message });
    else if (err.fieldErrors) showErrors(err.fieldErrors);
    else showErrors({}, err.message);
    return;
  }

  let buildId = null;
  if (document.getElementById("deploy").checked) {
    setBusy(true, "Starting deploy…");
    try {
      buildId = (await deployApp(app.name)).id;
      setFlash(`App ${app.name} created — build #${buildId} started.`);
    } catch (err) {
      setFlash(`App ${app.name} created, but the deploy couldn't start: ${err.message}`, "warn");
    }
  } else {
    setFlash(`App ${app.name} created.`);
  }
  location.href = appPageUrl(app.name, buildId);
});

// ---- helpers

function setBusy(busy, label) {
  submit.disabled = busy;
  submit.replaceChildren(...(busy ? [h("span", { class: "spinner", "aria-hidden": "true" }), label] : ["Create app"]));
  form.setAttribute("aria-busy", String(busy));
}

const sentence = (m) => (m ? m.charAt(0).toUpperCase() + m.slice(1) : m);

function setFieldError(field, message) {
  const box = form.querySelector(`.field[data-field="${field}"]`);
  box.classList.toggle("invalid", !!message);
  input(field).setAttribute("aria-invalid", String(!!message));
  document.getElementById(`${field}-error`).textContent = message ? sentence(message) : "";
}

function clearErrors() {
  FIELDS.forEach((f) => setFieldError(f, null));
  formErrors.replaceChildren();
}

/** Field errors under their fields; unknown keys and a general message above the button. */
function showErrors(fieldErrors, general = null) {
  const other = [];
  for (const [field, message] of Object.entries(fieldErrors || {})) {
    if (FIELDS.includes(field)) setFieldError(field, message);
    else other.push(`${LABELS[field] || field}: ${message}`);
  }
  if (general || other.length) {
    const lines = [general, ...other].filter(Boolean);
    formErrors.replaceChildren(notice("error", lines.join("\n")));
  }
  const first = FIELDS.find((f) => form.querySelector(`.field[data-field="${f}"]`).classList.contains("invalid"));
  if (first) input(first).focus();
  else formErrors.scrollIntoView({ block: "nearest" });
}
