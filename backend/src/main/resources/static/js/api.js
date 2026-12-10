// MiniPaaS API client. Every call either returns data or throws an ApiError with a message
// written for people (never raw JSON).

export const BACKEND_DOWN = "Can't reach the MiniPaaS backend at 127.0.0.1:8080 — is it running?";
export const K3S_HINT = "check with: systemctl status k3s";

export class ApiError extends Error {
  /**
   * @param {number} status       HTTP status, 0 if the backend couldn't be reached
   * @param {string} message      for people
   * @param {object} [extra]      title, fieldErrors ({field: message}), offline
   */
  constructor(status, message, { title = null, fieldErrors = null, offline = false } = {}) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.title = title;
    this.fieldErrors = fieldErrors;
    this.offline = offline;
  }
}

const JSON_ACCEPT = "application/json, application/problem+json";
// Error answers of text endpoints are problem JSON: accept both, or Spring can't send the error.
const TEXT_ACCEPT = "text/plain, application/problem+json";

async function request(method, path, { body, accept = JSON_ACCEPT } = {}) {
  const headers = { Accept: accept };
  if (body !== undefined) headers["Content-Type"] = "application/json";
  let res;
  try {
    res = await fetch(path, {
      method,
      headers,
      body: body === undefined ? undefined : JSON.stringify(body),
      cache: "no-store",
    });
  } catch {
    throw new ApiError(0, BACKEND_DOWN, { offline: true });
  }
  if (res.ok) return res;
  throw await toError(res);
}

async function toError(res) {
  let problem = null;
  const type = res.headers.get("Content-Type") || "";
  if (type.includes("json")) {
    try {
      problem = await res.json();
    } catch {
      /* not JSON after all */
    }
  }
  const detail = problem && typeof problem.detail === "string" ? problem.detail : null;
  const fieldErrors = problem && problem.errors && typeof problem.errors === "object" ? problem.errors : null;
  const title = problem && typeof problem.title === "string" ? problem.title : null;

  let message;
  switch (res.status) {
    case 503:
      message = "Kubernetes (k3s) isn't reachable — " + K3S_HINT + ".";
      if (detail) message += "\n" + detail;
      break;
    case 502:
    case 504:
      message = BACKEND_DOWN;
      break;
    default:
      message = detail || (res.status >= 500
        ? `Unexpected error in the backend (HTTP ${res.status}).`
        : `Request failed (HTTP ${res.status}).`);
  }
  return new ApiError(res.status, message, { title, fieldErrors, offline: res.status === 502 || res.status === 504 });
}

async function json(method, path, body) {
  const res = await request(method, path, { body });
  if (res.status === 204) return null;
  const text = await res.text();
  return text ? JSON.parse(text) : null;
}

const enc = encodeURIComponent;

// ---- apps

export const listApps = () => json("GET", "/api/apps");
export const getApp = (name) => json("GET", `/api/apps/${enc(name)}`);
export const createApp = (app) => json("POST", "/api/apps", app);
export const deleteApp = (name) => json("DELETE", `/api/apps/${enc(name)}`);

/** Returns the build (202). If one was already queued, that one, with {alreadyQueued: true}. */
export async function deployApp(name, knownBuildIds = []) {
  const build = await json("POST", `/api/apps/${enc(name)}/deploy`);
  return { ...build, alreadyQueued: knownBuildIds.includes(build.id) };
}

/** Pod log so far: {text, pod}. */
export async function podLog(name, tail = 200, previous = false) {
  const q = new URLSearchParams({ tail: String(tail) });
  if (previous) q.set("previous", "true");
  const res = await request("GET", `/api/apps/${enc(name)}/logs?${q}`, { accept: TEXT_ACCEPT });
  return { text: await res.text(), pod: res.headers.get("X-Minipaas-Pod") };
}

export const podLogStreamUrl = (name, tail) =>
  `/api/apps/${enc(name)}/logs?follow=true&tail=${enc(String(tail))}`;

// ---- builds

export const listBuilds = (name) => json("GET", `/api/apps/${enc(name)}/builds`);
export const getBuild = (id) => json("GET", `/api/builds/${enc(String(id))}`);
export const buildLogStreamUrl = (id) => `/api/builds/${enc(String(id))}/logs`;
export const buildLogTextUrl = (id) => `/api/builds/${enc(String(id))}/log`;

/** 200: final build; 202: still stopping ({stopping: true}). 409/404 throw. */
export async function cancelBuild(id) {
  const res = await request("POST", `/api/builds/${enc(String(id))}/cancel`);
  const build = await res.json();
  return { ...build, stopping: res.status === 202 };
}
