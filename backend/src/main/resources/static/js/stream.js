// EventSource helpers for the two log streams. Each returns {close()}; close() is idempotent
// and no handler runs after it.

import { buildLogStreamUrl, podLogStreamUrl } from "./api.js";

/**
 * Closes `es` once the server has completed the response after an `end` event. The close
 * itself must not happen inside the `end` handler: in Firefox, closing an EventSource while
 * its final chunk is being delivered broke the *other* open stream a few seconds later
 * ("connection interrupted"). The server completes right after `end`, which fires `error`
 * (EventSource is about to reconnect): close there, or after a short fallback delay.
 */
function closeAfterEnd(es) {
  const timer = setTimeout(() => es.close(), 1500);
  es.addEventListener("error", () => {
    clearTimeout(timer);
    es.close();
  });
}

const parse = (data) => {
  try {
    return JSON.parse(data);
  } catch {
    return null;
  }
};

/**
 * Build log: `build` (JSON) first, then `line`s (replay, then live), then `end` (final build).
 * Lines carry ids, so EventSource's own reconnect resumes after the last line (Last-Event-ID)
 * without duplicates. Finished builds replay and send `end` at once: the same code path.
 *
 * handlers: onBuild(build), onLine(text), onEnd(build), onReconnecting(), onOpen(),
 *           onFail() — the server refused the stream (non-200), EventSource gave up.
 */
export function buildLogStream(id, handlers) {
  const es = new EventSource(buildLogStreamUrl(id));
  let closed = false;
  const close = () => {
    closed = true;
    es.close();
  };
  const on = (type, fn) => es.addEventListener(type, (e) => {
    if (!closed) fn(e);
  });

  on("build", (e) => handlers.onBuild?.(parse(e.data)));
  on("line", (e) => handlers.onLine?.(e.data));
  on("end", (e) => {
    closed = true; // no handler runs after this
    closeAfterEnd(es); // otherwise EventSource reconnects when the server completes the response
    handlers.onEnd?.(parse(e.data));
  });
  es.onopen = () => {
    if (!closed) handlers.onOpen?.();
  };
  es.onerror = () => {
    if (closed) return;
    if (es.readyState === EventSource.CLOSED) {
      closed = true;
      handlers.onFail?.();
    } else {
      handlers.onReconnecting?.();
    }
  };
  return { close };
}

/**
 * Pod log, follow on: `pod` {name, build}, then `line`s (tail, then live), then `end` {reason}.
 * Lines have no ids, so a browser reconnect would repeat the tail: the stream is closed on the
 * first error and onError() decides what to do.
 *
 * handlers: onPod(pod), onLine(text), onEnd(reason), onError()
 */
export function podLogStream(name, tail, handlers) {
  const es = new EventSource(podLogStreamUrl(name, tail));
  let closed = false;
  const close = () => {
    closed = true;
    es.close();
  };
  const on = (type, fn) => es.addEventListener(type, (e) => {
    if (!closed) fn(e);
  });

  on("pod", (e) => handlers.onPod?.(parse(e.data)));
  on("line", (e) => handlers.onLine?.(e.data));
  on("end", (e) => {
    closed = true;
    closeAfterEnd(es);
    handlers.onEnd?.(parse(e.data)?.reason || "stream ended");
  });
  es.onerror = () => {
    if (closed) return;
    close();
    handlers.onError?.();
  };
  return { close };
}
