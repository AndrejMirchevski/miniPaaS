// LogPanel: a monospace log view for build and pod logs. Lines are appended in batches once per
// animation frame (a replay of thousands of lines stays smooth), ANSI codes are stripped, only
// the last MAX_LINES are kept. Auto-scrolls while at the bottom; scrolling up pauses it.

import { h, toast } from "./ui.js";

const MAX_LINES = 10000;
// CSI sequences (colors, cursor moves), OSC sequences, and stray carriage returns
// eslint-disable-next-line no-control-regex
const ANSI = /\x1b\[[0-?]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)|\x1b[@-Z\\-_]|\r/g;

function lineClass(text) {
  if (/==>|<==/.test(text)) return "ln-step";
  if (/\b(ERROR|FATAL|FAILED|Exception)\b/.test(text)) return "ln-error";
  if (/\bWARN(ING)?\b/.test(text)) return "ln-warn";
  return null;
}

export class LogPanel {
  /**
   * @param {HTMLElement} host  replaced by the panel
   * @param {object} opts       empty: text when there are no lines; label: aria-label
   */
  constructor(host, { empty = "No log lines yet.", label = "Log" } = {}) {
    this.emptyText = empty;
    this.pending = [];
    this.count = 0;
    this.frame = 0;
    this.follow = true;

    this.body = h("div", { class: "log-body", role: "log", "aria-label": label, tabindex: "0" });
    this.placeholder = h("div", { class: "log-empty" }, empty);
    this.body.append(this.placeholder);
    this.jump = h("button", { class: "btn btn-sm log-jump", type: "button", hidden: true, onclick: () => this.toEnd() },
      "↓ Jump to end");
    this.tools = h("div", { class: "log-tools" },
      h("button", { class: "btn btn-ghost btn-sm", type: "button", title: "Copy the log", onclick: () => this.copy() }, "Copy"),
      h("button", { class: "btn btn-ghost btn-sm", type: "button", title: "Clear the view", onclick: () => this.clear() }, "Clear"));
    this.el = h("div", { class: "log-panel" }, this.tools, this.body, this.jump);
    host.replaceWith(this.el);

    this.body.addEventListener("scroll", () => {
      const atBottom = this.body.scrollHeight - this.body.scrollTop - this.body.clientHeight < 24;
      this.follow = atBottom;
      this.jump.hidden = atBottom;
    }, { passive: true });
  }

  /** Lines shown or about to be shown. */
  get size() {
    return this.count + this.pending.length;
  }

  /** Appends one line; kind "system" for MiniPaaS's own notes (grey, italic). */
  append(text, kind = null) {
    this.pending.push([String(text).replace(ANSI, ""), kind]);
    if (this.pending.length > MAX_LINES) this.pending.splice(0, this.pending.length - MAX_LINES);
    if (!this.frame) this.frame = requestAnimationFrame(() => this.flush());
  }

  /** Appends a block of text (several lines). */
  appendText(text) {
    const lines = String(text).split("\n");
    if (lines.length && lines[lines.length - 1] === "") lines.pop();
    lines.forEach((l) => this.append(l));
  }

  system(text) {
    this.append(text, "system");
  }

  flush() {
    this.frame = 0;
    if (!this.pending.length) return;
    const frag = document.createDocumentFragment();
    for (const [text, kind] of this.pending) {
      const cls = kind === "system" ? "ln ln-system" : "ln" + (lineClass(text) ? " " + lineClass(text) : "");
      const div = document.createElement("div");
      div.className = cls;
      div.textContent = text || " ";
      frag.append(div);
    }
    this.count += this.pending.length;
    this.pending = [];
    this.placeholder.remove();
    this.body.append(frag);
    while (this.count > MAX_LINES) {
      this.body.firstChild.remove();
      this.count--;
    }
    if (this.follow) this.body.scrollTop = this.body.scrollHeight;
  }

  clear() {
    if (this.frame) cancelAnimationFrame(this.frame);
    this.frame = 0;
    this.pending = [];
    this.count = 0;
    this.placeholder.textContent = this.emptyText;
    this.body.replaceChildren(this.placeholder);
    this.toEnd();
  }

  /** Clears and shows a different empty text (e.g. "Loading…"). */
  reset(emptyText = this.emptyText) {
    this.clear();
    this.placeholder.textContent = emptyText;
  }

  toEnd() {
    this.follow = true;
    this.jump.hidden = true;
    this.body.scrollTop = this.body.scrollHeight;
  }

  text() {
    this.flush();
    return [...this.body.querySelectorAll(".ln")].map((d) => d.textContent).join("\n");
  }

  async copy() {
    const text = this.text();
    try {
      await navigator.clipboard.writeText(text);
      toast("Log copied.", "ok", 2000);
    } catch {
      // clipboard API needs a secure context; 127.0.0.1 is one, but be safe: select the text
      const range = document.createRange();
      range.selectNodeContents(this.body);
      getSelection().removeAllRanges();
      getSelection().addRange(range);
      toast("Copy blocked by the browser — the log is selected, press Ctrl+C.", "warn");
    }
  }
}
