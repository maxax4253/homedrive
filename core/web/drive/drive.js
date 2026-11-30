// HomeDrive in the browser. No libraries; file names are only ever put on the
// page as text (never as HTML).
"use strict";

const $ = (id) => document.getElementById(id);
const small = matchMedia("(max-width: 760px)");
const touch = matchMedia("(pointer: coarse)");

// ------------------------------------------------------------------ helpers

function h(tag, props, ...kids) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(props || {})) {
    if (v == null || v === false) continue;
    if (k === "class") el.className = v;
    else if (k.startsWith("on")) el.addEventListener(k.slice(2), v);
    else if (k in el && k !== "list") el[k] = v;
    else el.setAttribute(k, v === true ? "" : v);
  }
  for (const kid of kids.flat()) {
    if (kid == null || kid === false) continue;
    el.append(kid instanceof Node ? kid : document.createTextNode(String(kid)));
  }
  return el;
}

const ICONS = {
  folder: '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>',
  file: '<path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8z"/><path d="M14 3v5h5"/>',
  image: '<rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="9" cy="9" r="2"/><path d="m21 15-5-5L5 21"/>',
  video: '<rect x="3" y="5" width="14" height="14" rx="2"/><path d="m17 10 4-2v8l-4-2"/>',
  audio: '<path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/>',
  pdf: '<path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8z"/><path d="M14 3v5h5M9 13h6M9 17h4"/>',
  zip: '<path d="M14 3H7a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h10a2 2 0 0 0 2-2V8z"/><path d="M11 5h1M11 8h1M11 11h1M11 14h1v3h-1z"/>',
  more: '<circle cx="12" cy="5" r="1"/><circle cx="12" cy="12" r="1"/><circle cx="12" cy="19" r="1"/>',
  star: '<path d="m12 3 2.7 5.6 6.1.9-4.4 4.3 1 6.1L12 17l-5.4 2.9 1-6.1L3.2 9.5l6.1-.9z"/>',
  download: '<path d="M12 4v11M7 10l5 5 5-5M5 20h14"/>',
  share: '<path d="M10 14a4 4 0 0 0 5.7 0l3-3a4 4 0 0 0-5.7-5.7l-1 1M14 10a4 4 0 0 0-5.7 0l-3 3a4 4 0 0 0 5.7 5.7l1-1"/>',
  move: '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/><path d="M10 13h6M13 10l3 3-3 3"/>',
  trash: '<path d="M4 7h16M9 7V4h6v3M6 7l1 13h10l1-13"/>',
  close: '<path d="M6 6l12 12M18 6 6 18"/>',
  left: '<path d="m15 6-6 6 6 6"/>',
  right: '<path d="m9 6 6 6-6 6"/>',
  up: '<path d="m15 6-6 6 6 6"/>',
  restore: '<path d="M3 12a9 9 0 1 0 3-6.7L3 8M3 3v5h5"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  empty: '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>',
};
function icon(name, cls) {
  const s = document.createElementNS("http://www.w3.org/2000/svg", "svg");
  s.setAttribute("viewBox", "0 0 24 24");
  if (cls) s.setAttribute("class", cls);
  s.innerHTML = ICONS[name] || ICONS.file; // fixed markup, never file names
  return s;
}

function kindOf(e) {
  if (e.is_dir) return "folder";
  const m = e.mime || "", n = e.name.toLowerCase();
  if (m.startsWith("image/")) return "image";
  if (m.startsWith("video/")) return "video";
  if (m.startsWith("audio/")) return "audio";
  if (m === "application/pdf") return "pdf";
  if (/\.(zip|7z|rar|tar|gz|tgz|bz2|xz)$/.test(n)) return "zip";
  if (/\.(docx?|odt|rtf|pages)$/.test(n)) return "doc";
  if (/\.(xlsx?|ods|csv|numbers)$/.test(n)) return "sheet";
  if (m.startsWith("text/") || /\.(md|json|js|ts|py|go|c|h|cpp|java|sh|yml|yaml|toml|ini|log|txt)$/.test(n)) return "code";
  return "file";
}
const THUMBS = /\.(jpe?g|png|gif|webp|bmp|heic|heif|tiff?)$/i;
const viewable = (e) => !e.is_dir && (["image", "video", "audio", "pdf"].includes(kindOf(e)) || e.mime === "text/plain") && e.mime !== "image/svg+xml";

function size(n) {
  if (n == null) return "";
  if (n === 1) return "1 byte";
  const u = ["bytes", "KB", "MB", "GB", "TB"];
  let i = 0;
  while (n >= 1000 && i < u.length - 1) { n /= 1000; i++; }
  return (i === 0 ? n : n.toFixed(n < 10 ? 1 : 0)) + " " + u[i];
}
function when(t) {
  if (!t) return "";
  const d = new Date(t * 1000), now = new Date();
  if (d.toDateString() === now.toDateString()) return d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
  return d.toLocaleDateString([], { month: "short", day: "numeric", year: d.getFullYear() === now.getFullYear() ? undefined : "numeric" });
}
const enc = encodeURIComponent;
const parentOf = (p) => (p.includes("/") ? p.slice(0, p.lastIndexOf("/")) : "");
const join = (a, b) => (a ? a + "/" + b : b);
const fileURL = (p, inline) => "/api/download?path=" + enc(p) + (inline ? "&inline=true" : "");

// ------------------------------------------------------------------ talking to HomeDrive

class ApiError extends Error {
  constructor(status, msg) { super(msg); this.status = status; }
}
const isPairing = (e) => e instanceof ApiError && e.status === 403 && /paired/i.test(e.message);

async function api(method, url, body) {
  const opt = { method, headers: { "X-HomeDrive-Web": "1" }, credentials: "same-origin" };
  if (body !== undefined) {
    opt.headers["Content-Type"] = "application/json";
    opt.body = JSON.stringify(body);
  }
  let r;
  try {
    r = await fetch(url, opt);
  } catch {
    throw new ApiError(0, "Can't reach your HomeDrive. Check your internet connection.");
  }
  if (r.status === 204) return null;
  let data = null;
  try { data = await r.json(); } catch { /* not JSON */ }
  if (!r.ok) {
    const err = new ApiError(r.status, (data && data.detail) || "Something went wrong (" + r.status + ").");
    if (state.me && url !== "/api/login" && url !== "/api/pair" && (r.status === 401 || isPairing(err))) {
      showSignIn(isPairing(err));
    }
    throw err;
  }
  return data;
}

// ------------------------------------------------------------------ state

const state = {
  me: null,
  view: "files", path: "", query: "",
  entries: [], selected: new Set(), anchor: null,
};

// ------------------------------------------------------------------ sign in

let pairNeeded = false;

async function showSignIn(needCode) {
  state.me = null;
  closeAll();
  $("app").hidden = true;
  $("boot").hidden = true;
  $("signin").hidden = false;
  if (needCode === undefined) {
    try { needCode = !(await api("GET", "/api/web/device")).paired; } catch { needCode = false; }
  }
  pairNeeded = needCode;
  $("si-code-box").hidden = !needCode;
  $("si-code").required = needCode;
  $("si-error").hidden = true;
  ($("si-user").value ? $("si-pass") : $("si-user")).focus();
}

function deviceName() {
  const ua = navigator.userAgent;
  const browser = /Edg\//.test(ua) ? "Edge" : /Firefox\//.test(ua) ? "Firefox" : /Chrome\//.test(ua) ? "Chrome" : /Safari\//.test(ua) ? "Safari" : "Browser";
  const os = /iPhone/.test(ua) ? "iPhone" : /iPad/.test(ua) ? "iPad" : /Android/.test(ua) ? "Android" : /Windows/.test(ua) ? "Windows"
    : /Mac OS X/.test(ua) ? "Mac" : /CrOS/.test(ua) ? "Chromebook" : /Linux/.test(ua) ? "Linux" : "";
  return browser + (os ? " on " + os : "");
}

$("si-code").addEventListener("input", (ev) => {
  const d = ev.target.value.replace(/\D/g, "").slice(0, 6);
  ev.target.value = d.length > 3 ? d.slice(0, 3) + " " + d.slice(3) : d;
});

$("signin-form").addEventListener("submit", async (ev) => {
  ev.preventDefault();
  const btn = ev.target.querySelector("button[type=submit]");
  const err = $("si-error");
  err.hidden = true;
  const username = $("si-user").value.trim(), password = $("si-pass").value;
  const code = $("si-code").value.replace(/\D/g, "");
  if (pairNeeded && code.length !== 6) {
    err.textContent = "Enter the 6-digit pairing code.";
    err.hidden = false;
    $("si-code").focus();
    return;
  }
  btn.disabled = true;
  try {
    if (pairNeeded) {
      await api("POST", "/api/pair", { code, username, password, device_name: deviceName() });
    } else {
      await api("POST", "/api/login", { username, password });
    }
    $("si-pass").value = "";
    $("si-code").value = "";
    await start();
  } catch (e) {
    if (isPairing(e)) {
      pairNeeded = true;
      $("si-code-box").hidden = false;
      $("si-code").required = true;
      err.textContent = "This browser needs a pairing code the first time. Enter it below.";
      $("si-code").focus();
    } else {
      err.textContent = e.message;
    }
    err.hidden = false;
  } finally {
    btn.disabled = false;
  }
});

async function signOut() {
  try { await api("POST", "/api/logout"); } catch { /* signed out anyway */ }
  state.me = null;
  showSignIn(false);
}

// ------------------------------------------------------------------ start

async function start() {
  try {
    state.me = await api("GET", "/api/me");
  } catch (e) {
    if (e.status === 401 || isPairing(e)) return showSignIn(isPairing(e) ? true : undefined);
    $("boot").textContent = e.message;
    return;
  }
  $("boot").hidden = true;
  $("signin").hidden = true;
  $("app").hidden = false;
  showStorage();
  route();
}

window.addEventListener("hashchange", () => state.me && route());

function route() {
  const hash = location.hash.slice(1) || "/files/";
  const [, view, ...rest] = hash.split("/");
  const arg = decodeURIComponent(rest.join("/"));
  state.view = ["files", "recent", "starred", "links", "trash", "settings", "search"].includes(view) ? view : "files";
  state.path = state.view === "files" ? arg.replace(/^\/+|\/+$/g, "") : "";
  state.query = state.view === "search" ? arg : "";
  if (state.view !== "search") $("search").value = "";
  state.selected.clear();
  closeSide();
  for (const a of document.querySelectorAll(".side a")) a.classList.toggle("on", a.dataset.view === state.view);
  render();
}

function go(view, arg) {
  const hash = "#/" + view + (arg !== undefined ? "/" + arg.split("/").map(enc).join("/") : "");
  if (location.hash === hash) route(); else location.hash = hash;
}

// ------------------------------------------------------------------ main views

let loadSeq = 0;

async function render() {
  const seq = ++loadSeq;
  const content = $("content");
  renderCrumbs();
  renderSelection();
  newButton();
  try {
    switch (state.view) {
      case "files": {
        const data = await api("GET", "/api/list?path=" + enc(state.path));
        if (seq !== loadSeq) return;
        state.entries = data.entries;
        content.replaceChildren(fileList(state.entries, "This folder is empty", "Drop files here, or use New to upload."));
        break;
      }
      case "recent":
      case "starred": {
        const data = await api("GET", "/api/" + state.view);
        if (seq !== loadSeq) return;
        state.entries = data.entries;
        content.replaceChildren(fileList(state.entries,
          state.view === "recent" ? "No recent files" : "Nothing starred yet",
          state.view === "recent" ? "Files you add or change show up here." : "Star files and folders to find them quickly here.", true));
        break;
      }
      case "search": {
        content.replaceChildren(h("div", { class: "empty" }, "Searching…"));
        const data = await api("GET", "/api/search?q=" + enc(state.query));
        if (seq !== loadSeq) return;
        state.entries = data.entries;
        content.replaceChildren(fileList(state.entries, "No matches", "Try a different name.", true));
        break;
      }
      case "trash": return renderTrash(seq);
      case "links": return renderLinks(seq);
      case "settings": return renderSettings(seq);
    }
  } catch (e) {
    if (seq !== loadSeq) return;
    content.replaceChildren(h("div", { class: "empty" }, h("h2", {}, "Couldn't open this"), e.message,
      h("div", {}, h("button", { onclick: () => go("files", "") , class: "wide-ish" }, "Go to My files"))));
  }
}

function renderCrumbs() {
  const c = $("crumbs");
  const titles = { recent: "Recent", starred: "Starred", links: "Shared links", trash: "Trash", settings: "Settings" };
  if (state.view === "search") return c.replaceChildren(h("span", {}, "Results for “" + state.query + "”"));
  if (state.view !== "files") return c.replaceChildren(h("span", {}, titles[state.view]));
  const parts = state.path ? state.path.split("/") : [];
  const kids = [h("a", { href: "#/files/" }, "My files")];
  parts.forEach((p, i) => {
    kids.push(h("span", { class: "sep" }, "›"));
    const to = parts.slice(0, i + 1).join("/");
    kids.push(i === parts.length - 1 ? h("span", {}, p) : h("a", { href: "#/files/" + to.split("/").map(enc).join("/") }, p));
  });
  c.replaceChildren(...kids);
}

function newButton() {
  let fab = document.querySelector(".new-fab");
  const show = small.matches && state.view === "files";
  if (show && !fab) {
    fab = h("button", { class: "primary new-fab", "aria-label": "New", onclick: (ev) => newMenu(ev.currentTarget) }, icon("plus"));
    document.body.append(fab);
  }
  if (fab) fab.hidden = !show;
}
small.addEventListener("change", newButton);

// A table of files; showWhere adds the folder each one is in.
function fileList(entries, emptyTitle, emptyText, showWhere) {
  if (!entries.length) {
    return h("div", { class: "empty" }, icon("empty"), h("h2", {}, emptyTitle), emptyText);
  }
  const all = h("input", { type: "checkbox", "aria-label": "Select all", onchange: (ev) => {
    state.selected = ev.target.checked ? new Set(entries.map((e) => e.path)) : new Set();
    paintSelection();
  } });
  const table = h("table", { class: "list" },
    h("thead", {}, h("tr", {},
      h("th", { class: "check" }, all),
      h("th", {}, "Name"),
      h("th", { class: "hide-small" }, showWhere ? "Folder" : "Modified"),
      h("th", { class: "hide-small" }, "Size"),
      h("th", { class: "col-more" }))),
    h("tbody", {}, entries.map((e) => row(e, showWhere))));
  return table;
}

function thumb(e) {
  const k = kindOf(e);
  const box = h("div", { class: "thumb k-" + k + (e.is_dir ? " folder" : "") });
  if (!e.is_dir && e.path && THUMBS.test(e.name)) {
    const img = h("img", { src: "/api/thumbnail?size=96&path=" + enc(e.path), loading: "lazy", alt: "" });
    img.addEventListener("error", () => img.replaceWith(icon("image")));
    box.append(img);
  } else {
    box.append(icon(["folder", "image", "video", "audio", "pdf", "zip"].includes(k) ? k : "file"));
  }
  return box;
}

function row(e, showWhere) {
  const check = h("input", { type: "checkbox", "aria-label": "Select " + e.name, onclick: (ev) => ev.stopPropagation(), onchange: (ev) => {
    if (ev.target.checked) state.selected.add(e.path); else state.selected.delete(e.path);
    state.anchor = e.path;
    paintSelection();
  } });
  const where = parentOf(e.path);
  const tr = h("tr", { class: "item" },
    h("td", { class: "check" }, check),
    h("td", { class: "name" }, h("div", { class: "nm" }, thumb(e), h("span", { title: e.name }, e.name), e.starred ? icon("star", "star") : null)),
    h("td", { class: "hide-small" }, showWhere ? (where || "My files") : when(e.modified)),
    h("td", { class: "hide-small" }, e.is_dir ? "—" : size(e.size)),
    h("td", { class: "col-more" }, h("button", { class: "icon-btn", "aria-label": "More actions", onclick: (ev) => {
      ev.stopPropagation();
      if (!state.selected.has(e.path)) { state.selected = new Set([e.path]); paintSelection(); }
      itemMenu(ev.currentTarget, e);
    } }, icon("more"))));
  tr.dataset.path = e.path;
  tr.addEventListener("click", (ev) => {
    if (touch.matches || small.matches) {
      if (state.selected.size) { toggle(e.path); return; }
      return openEntry(e);
    }
    clickSelect(e.path, ev);
  });
  tr.addEventListener("dblclick", () => !touch.matches && openEntry(e));
  tr.addEventListener("contextmenu", (ev) => {
    ev.preventDefault();
    if (!state.selected.has(e.path)) { state.selected = new Set([e.path]); paintSelection(); }
    itemMenu({ x: ev.clientX, y: ev.clientY }, e);
  });
  let press;
  tr.addEventListener("touchstart", () => { press = setTimeout(() => { press = null; toggle(e.path); navigator.vibrate?.(10); }, 500); }, { passive: true });
  const cancel = () => press && clearTimeout(press);
  tr.addEventListener("touchend", (ev) => { if (press === null) ev.preventDefault(); cancel(); });
  tr.addEventListener("touchmove", cancel, { passive: true });
  return tr;
}

function toggle(p) {
  if (state.selected.has(p)) state.selected.delete(p); else state.selected.add(p);
  paintSelection();
}

function clickSelect(p, ev) {
  const order = state.entries.map((e) => e.path);
  if (ev.shiftKey && state.anchor && order.includes(state.anchor)) {
    const [a, b] = [order.indexOf(state.anchor), order.indexOf(p)].sort((x, y) => x - y);
    if (!(ev.metaKey || ev.ctrlKey)) state.selected.clear();
    order.slice(a, b + 1).forEach((x) => state.selected.add(x));
  } else if (ev.metaKey || ev.ctrlKey) {
    toggle(p);
    state.anchor = p;
    return;
  } else {
    state.selected = new Set([p]);
    state.anchor = p;
  }
  paintSelection();
}

function paintSelection() {
  for (const tr of document.querySelectorAll("tr.item")) {
    const on = state.selected.has(tr.dataset.path);
    tr.classList.toggle("sel", on);
    const cb = tr.querySelector("input[type=checkbox]");
    if (cb) cb.checked = on;
  }
  const list = document.querySelector(".list");
  if (list) list.classList.toggle("selecting", state.selected.size > 0);
  renderSelection();
}

function selectedEntries() {
  return state.entries.filter((e) => state.selected.has(e.path));
}

function renderSelection() {
  const box = $("sel-actions");
  const items = ["files", "recent", "starred", "search"].includes(state.view) ? selectedEntries() : [];
  if (!items.length) { box.hidden = true; return; }
  const btn = (name, label, fn) => h("button", { class: "icon-btn", title: label, "aria-label": label, onclick: fn }, icon(name));
  box.replaceChildren(
    h("span", { class: "count" }, items.length + " selected"),
    btn("download", "Download", () => download(items)),
    items.length === 1 ? btn("share", "Share link", () => shareDialog(items[0])) : null,
    btn("move", "Move", () => moveDialog(items)),
    btn("trash", "Move to trash", () => trashItems(items)),
    btn("close", "Clear selection", () => { state.selected.clear(); paintSelection(); }));
  box.hidden = false;
}

function openEntry(e) {
  if (e.is_dir) return go("files", e.path);
  if (viewable(e)) return viewer(e);
  download([e]);
}

function download(items) {
  const url = items.length === 1 && !items[0].is_dir
    ? fileURL(items[0].path)
    : "/api/zip?" + items.map((e) => "path=" + enc(e.path)).join("&");
  const a = h("a", { href: url, download: "" });
  document.body.append(a);
  a.click();
  a.remove();
}

// ------------------------------------------------------------------ menus

let openMenu = null;

function menu(at, items) {
  closeMenu();
  const m = h("div", { class: "menu", role: "menu" }, items.map((it) =>
    it === "-" ? h("hr") : h("button", { class: it.danger ? "danger" : "", role: "menuitem", onclick: () => { closeMenu(); it.fn(); } },
      it.icon ? icon(it.icon) : null, it.label)));
  document.body.append(m);
  let x, y;
  if (at instanceof Element) {
    const r = at.getBoundingClientRect();
    x = r.right - m.offsetWidth; y = r.bottom + 4;
    if (x < 8) x = r.left;
  } else ({ x, y } = at);
  x = Math.max(8, Math.min(x, innerWidth - m.offsetWidth - 8));
  if (y + m.offsetHeight > innerHeight - 8) y = Math.max(8, innerHeight - m.offsetHeight - 8);
  m.style.left = x + "px";
  m.style.top = y + "px";
  openMenu = m;
  setTimeout(() => document.addEventListener("click", closeMenu, { once: true }), 0);
}
function closeMenu() {
  if (openMenu) { openMenu.remove(); openMenu = null; }
}

function itemMenu(at, e) {
  const items = selectedEntries();
  if (items.length > 1) {
    return menu(at, [
      { icon: "download", label: "Download " + items.length + " items", fn: () => download(items) },
      { icon: "star", label: "Star", fn: () => starItems(items, true) },
      { icon: "move", label: "Move…", fn: () => moveDialog(items) },
      "-",
      { icon: "trash", label: "Move to trash", danger: true, fn: () => trashItems(items) },
    ]);
  }
  menu(at, [
    e.is_dir ? { icon: "folder", label: "Open", fn: () => openEntry(e) } : viewable(e) ? { icon: "image", label: "Preview", fn: () => viewer(e) } : null,
    { icon: "download", label: e.is_dir ? "Download as zip" : "Download", fn: () => download([e]) },
    { icon: "share", label: "Share link…", fn: () => shareDialog(e) },
    { icon: "star", label: e.starred ? "Remove star" : "Star", fn: () => starItems([e], !e.starred) },
    "-",
    { icon: "file", label: "Rename…", fn: () => renameDialog(e) },
    { icon: "move", label: "Move…", fn: () => moveDialog([e]) },
    state.view !== "files" ? { icon: "folder", label: "Show in folder", fn: () => go("files", parentOf(e.path)) } : null,
    "-",
    { icon: "trash", label: "Move to trash", danger: true, fn: () => trashItems([e]) },
  ].filter(Boolean));
}

function newMenu(at) {
  menu(at, [
    { icon: "folder", label: "New folder…", fn: newFolder },
    "-",
    { icon: "file", label: "Upload files", fn: () => pickFiles(false) },
    { icon: "folder", label: "Upload a folder", fn: () => pickFiles(true) },
  ]);
}
$("new-btn").addEventListener("click", (ev) => {
  ev.stopPropagation();
  if (state.view !== "files") go("files", state.path);
  newMenu(ev.currentTarget);
});

// ------------------------------------------------------------------ dialogs

let modalDone = null;

// ask: an in-page dialog. Resolves with the button's value (or null if closed).
function ask({ title, text, body, ok = "OK", cancel = "Cancel", danger, onOk }) {
  closeModal();
  const card = $("modal").firstElementChild;
  const err = h("div", { class: "error", hidden: true });
  const okBtn = h("button", { class: "primary" + (danger ? " danger" : ""), type: "submit" }, ok);
  const form = h("form", {},
    h("h2", {}, title),
    text ? h("p", {}, text) : null,
    body || null,
    err,
    h("div", { class: "buttons" },
      cancel ? h("button", { type: "button", onclick: () => closeModal(null) }, cancel) : null,
      ok ? okBtn : null));
  card.replaceChildren(form);
  $("modal").hidden = false;
  return new Promise((resolve) => {
    modalDone = resolve;
    form.addEventListener("submit", async (ev) => {
      ev.preventDefault();
      if (!onOk) return closeModal(true);
      okBtn.disabled = true;
      err.hidden = true;
      try {
        const v = await onOk();
        if (v !== false) closeModal(v === undefined ? true : v);
      } catch (e) {
        err.textContent = e.message;
        err.hidden = false;
      } finally {
        okBtn.disabled = false;
      }
    });
    const first = form.querySelector("input, select");
    (first || okBtn).focus();
    if (first && first.select) first.select();
  });
}
function closeModal(v = null) {
  if ($("modal").hidden) return;
  $("modal").hidden = true;
  $("modal").firstElementChild.replaceChildren();
  const done = modalDone;
  modalDone = null;
  if (done) done(v);
}
$("modal").addEventListener("mousedown", (ev) => { if (ev.target === $("modal")) closeModal(null); });

function toast(msg) {
  const t = $("toast");
  t.textContent = msg;
  t.hidden = false;
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => { t.hidden = true; }, 3500);
}

async function newFolder() {
  const input = h("input", { placeholder: "Untitled folder", value: "Untitled folder", maxLength: 255 });
  await ask({
    title: "New folder", body: input, ok: "Create",
    onOk: async () => {
      const name = input.value.trim();
      if (!name) throw new Error("Type a name.");
      await api("POST", "/api/mkdir", { path: join(state.path, name) });
      render();
    },
  });
}

async function renameDialog(e) {
  const input = h("input", { value: e.name, maxLength: 255 });
  const p = ask({
    title: "Rename", body: input, ok: "Rename",
    onOk: async () => {
      const name = input.value.trim();
      if (!name) throw new Error("Type a name.");
      if (name === e.name) return;
      await api("POST", "/api/move", { src: e.path, dst: join(parentOf(e.path), name) });
      render();
    },
  });
  // Select the name without the extension, like a desktop.
  const dot = e.is_dir ? -1 : e.name.lastIndexOf(".");
  if (dot > 0) input.setSelectionRange(0, dot);
  await p;
}

async function trashItems(items) {
  let failed = 0;
  for (const e of items) {
    try { await api("POST", "/api/delete", { path: e.path }); } catch { failed++; }
  }
  state.selected.clear();
  toast(failed ? failed + " couldn't be moved to the trash" : items.length === 1 ? "Moved to the trash" : items.length + " items moved to the trash");
  render();
  showStorage();
}

async function starItems(items, on) {
  for (const e of items) await api("POST", "/api/star", { path: e.path, starred: on });
  render();
}

async function moveDialog(items) {
  let at = items.length === 1 ? parentOf(items[0].path) : state.path;
  const moving = new Set(items.map((e) => e.path));
  const where = h("p", {});
  const list = h("div", { class: "picker" });
  async function show(p) {
    at = p;
    where.textContent = "Move to: " + (p ? "My files › " + p.split("/").join(" › ") : "My files");
    list.replaceChildren(h("div", { class: "up" }, "Loading…"));
    try {
      const data = await api("GET", "/api/list?path=" + enc(p));
      const kids = [];
      if (p) kids.push(h("div", { class: "up", onclick: () => show(parentOf(p)) }, icon("up"), "Back"));
      for (const e of data.entries) {
        if (!e.is_dir || moving.has(e.path)) continue;
        kids.push(h("div", { onclick: () => show(e.path) }, icon("folder"), e.name));
      }
      if (kids.length === (p ? 1 : 0)) kids.push(h("div", { class: "up" }, "No folders in here"));
      list.replaceChildren(...kids);
    } catch (e) {
      list.replaceChildren(h("div", { class: "up" }, e.message));
    }
  }
  show(at);
  await ask({
    title: items.length === 1 ? "Move “" + items[0].name + "”" : "Move " + items.length + " items",
    body: h("div", {}, where, list), ok: "Move here",
    onOk: async () => {
      for (const e of items) {
        if (parentOf(e.path) === at) continue;
        await api("POST", "/api/move", { src: e.path, dst: join(at, e.name) });
      }
      state.selected.clear();
      render();
      toast("Moved");
    },
  });
}

async function shareDialog(e) {
  const expires = h("select", {},
    h("option", { value: "" }, "Never"),
    h("option", { value: "1" }, "After 1 day"),
    h("option", { value: "7", selected: true }, "After 7 days"),
    h("option", { value: "30" }, "After 30 days"));
  const pw = h("input", { type: "text", placeholder: "No password", autocomplete: "off" });
  const made = await ask({
    title: "Share “" + e.name + "”",
    text: "Anyone with the link can " + (e.is_dir ? "see and download this folder." : "download this file.") + " You can stop sharing any time in Shared links.",
    body: h("div", {}, h("label", {}, "Link stops working"), expires, h("label", {}, "Password (optional)"), pw),
    ok: "Create link",
    onOk: async () => {
      const body = { path: e.path };
      if (expires.value) body.expires_days = Number(expires.value);
      if (pw.value) body.password = pw.value;
      return api("POST", "/api/shares", body);
    },
  });
  if (made) showLink(made);
}

function showLink(share) {
  if (!share.url) {
    return ask({ title: "Link made, but it won't work yet", cancel: null,
      text: "Share links need HomeDrive to be reachable from anywhere. Turn that on in HomeDrive on the computer it runs on." });
  }
  const input = h("input", { value: share.url, readOnly: true });
  const copy = h("button", { type: "button", onclick: () => copyText(share.url) }, "Copy");
  return ask({ title: "Link ready", text: share.has_password ? "People will need the password you set." : "", body: h("div", { class: "link-box" }, input, copy), ok: "Done", cancel: null });
}

async function copyText(t) {
  try {
    await navigator.clipboard.writeText(t);
    toast("Link copied");
  } catch {
    toast("Couldn't copy. Select the link and copy it yourself.");
  }
}

// ------------------------------------------------------------------ viewer

function viewer(e) {
  const v = $("viewer");
  const list = state.entries.filter(viewable);
  let i = Math.max(0, list.findIndex((x) => x.path === e.path));
  function show() {
    const cur = list[i] || e;
    const k = kindOf(cur);
    const url = fileURL(cur.path, true);
    let media;
    if (k === "image") media = h("img", { src: url, alt: cur.name });
    else if (k === "video") media = h("video", { src: url, controls: true, autoplay: true, playsInline: true });
    else if (k === "audio") media = h("audio", { src: url, controls: true, autoplay: true });
    else if (k === "pdf") media = h("iframe", { src: url, title: cur.name });
    else if (cur.size > 2e6) media = h("div", { class: "none" }, "This file is too big to show here.", h("br"), h("button", { onclick: () => download([cur]) }, "Download"));
    else {
      media = h("pre", {}, "Loading…");
      fetch(url, { credentials: "same-origin" }).then((r) => r.text()).then((t) => { media.textContent = t; }, () => { media.textContent = "Couldn't open this file."; });
    }
    const btn = (name, label, fn, cls) => h("button", { class: "icon-btn " + (cls || ""), "aria-label": label, title: label, onclick: fn }, icon(name));
    v.replaceChildren(
      h("header", {}, btn("close", "Close", closeViewer), h("span", { class: "t" }, cur.name),
        btn("share", "Share link", () => { closeViewer(); shareDialog(cur); }),
        btn("download", "Download", () => download([cur]))),
      h("div", { class: "stage" }, media),
      list.length > 1 && i > 0 ? btn("left", "Previous", () => { i--; show(); }, "nav prev") : null,
      list.length > 1 && i < list.length - 1 ? btn("right", "Next", () => { i++; show(); }, "nav next") : null);
  }
  v.hidden = false;
  show();
  viewer.keys = (ev) => {
    if (ev.key === "ArrowLeft" && i > 0) { i--; show(); }
    if (ev.key === "ArrowRight" && i < list.length - 1) { i++; show(); }
  };
}
function closeViewer() {
  const v = $("viewer");
  v.hidden = true;
  v.replaceChildren();
  viewer.keys = null;
}

// ------------------------------------------------------------------ uploads

function pickFiles(folder) {
  const input = $("file-input");
  input.value = "";
  input.webkitdirectory = folder;
  input.onchange = () => {
    const files = [...input.files].map((f) => ({ file: f, rel: folder ? f.webkitRelativePath : f.name }));
    upload(files, state.path);
  };
  input.click();
}

const uploads = { queue: [], running: false, done: 0, list: null };

function upload(files, into) {
  if (!files.length) return;
  const box = $("uploads");
  if (!uploads.list || box.hidden) {
    uploads.done = 0;
    uploads.list = h("ul");
    box.replaceChildren(h("header", {}, h("span", {}, "Uploading"), h("button", { class: "icon-btn", "aria-label": "Close", onclick: () => { box.hidden = true; } }, icon("close"))), uploads.list);
    box.hidden = false;
  }
  for (const f of files) {
    const bar = h("div");
    const st = h("div", { class: "st" }, "Waiting…");
    const li = h("li", {}, h("div", { class: "n" }, f.rel), st, h("div", { class: "meter" }, bar));
    uploads.list.append(li);
    uploads.queue.push({ ...f, into, li, st, bar });
  }
  box.querySelector("header span").textContent = "Uploading " + (uploads.queue.length + uploads.done) + " items";
  if (!uploads.running) runUploads();
}

async function runUploads() {
  uploads.running = true;
  const made = new Set();
  while (uploads.queue.length) {
    const job = uploads.queue.shift();
    const parts = job.rel.split("/");
    const name = parts.pop();
    let folder = job.into;
    try {
      for (const p of parts) { // make the folders of a dropped or picked folder
        folder = join(folder, p);
        if (made.has(folder)) continue;
        try { await api("POST", "/api/mkdir", { path: folder }); } catch (e) { if (e.status !== 409) throw e; }
        made.add(folder);
      }
      await sendFile(job, folder, name);
      job.st.textContent = size(job.file.size) + " · Done";
      job.bar.style.width = "100%";
    } catch (e) {
      job.li.classList.add("bad");
      job.st.textContent = e.message;
    }
    uploads.done++;
    if (state.view === "files" && (folder === state.path || parentOf(folder) === state.path || job.into === state.path)) refreshSoon();
  }
  uploads.running = false;
  const box = $("uploads");
  const bad = box.querySelectorAll("li.bad").length;
  box.querySelector("header span").textContent = bad ? bad + " couldn't be uploaded" : uploads.done + " uploaded";
  showStorage();
  if (!bad) setTimeout(() => { if (!uploads.running) box.hidden = true; }, 4000);
}

function sendFile(job, folder, name) {
  return new Promise((resolve, reject) => {
    const form = new FormData();
    form.append("files", job.file, name);
    const x = new XMLHttpRequest();
    x.open("POST", "/api/upload?path=" + enc(folder));
    x.setRequestHeader("X-HomeDrive-Web", "1");
    x.upload.onprogress = (ev) => {
      if (!ev.lengthComputable) return;
      job.bar.style.width = (100 * ev.loaded / ev.total).toFixed(1) + "%";
      job.st.textContent = size(ev.loaded) + " of " + size(ev.total);
    };
    x.onload = () => {
      if (x.status >= 200 && x.status < 300) return resolve();
      let msg = "Upload failed (" + x.status + ")";
      try { msg = JSON.parse(x.responseText).detail || msg; } catch { /* not JSON */ }
      if (x.status === 401) showSignIn();
      reject(new Error(msg));
    };
    x.onerror = () => reject(new Error("The connection dropped."));
    job.st.textContent = "Starting…";
    x.send(form);
  });
}

let refreshTimer;
function refreshSoon() {
  clearTimeout(refreshTimer);
  refreshTimer = setTimeout(() => state.view === "files" && render(), 400);
}

// Drag and drop, folders included.
let dragDepth = 0;
const hasFiles = (ev) => [...(ev.dataTransfer?.types || [])].includes("Files");
document.addEventListener("dragenter", (ev) => {
  if (!state.me || !hasFiles(ev)) return;
  ev.preventDefault();
  dragDepth++;
  $("drop").hidden = false;
});
document.addEventListener("dragover", (ev) => { if (state.me && hasFiles(ev)) ev.preventDefault(); });
document.addEventListener("dragleave", () => { if (--dragDepth <= 0) { dragDepth = 0; $("drop").hidden = true; } });
document.addEventListener("drop", async (ev) => {
  if (!state.me || !hasFiles(ev)) return;
  ev.preventDefault();
  dragDepth = 0;
  $("drop").hidden = true;
  const into = state.view === "files" ? state.path : "";
  const entries = [...ev.dataTransfer.items].map((it) => it.webkitGetAsEntry?.()).filter(Boolean);
  let files = [];
  if (entries.length) {
    for (const en of entries) files.push(...await walk(en, ""));
  } else {
    files = [...ev.dataTransfer.files].map((f) => ({ file: f, rel: f.name }));
  }
  if (state.view !== "files") go("files", "");
  upload(files, into);
});

async function walk(entry, prefix) {
  if (entry.isFile) {
    const file = await new Promise((res, rej) => entry.file(res, rej));
    return [{ file, rel: prefix + entry.name }];
  }
  const reader = entry.createReader();
  const out = [];
  for (;;) {
    const batch = await new Promise((res, rej) => reader.readEntries(res, rej));
    if (!batch.length) break;
    for (const e of batch) out.push(...await walk(e, prefix + entry.name + "/"));
  }
  return out;
}

// ------------------------------------------------------------------ trash

async function renderTrash(seq) {
  const data = await api("GET", "/api/trash");
  if (seq !== loadSeq) return;
  const content = $("content");
  if (!data.entries.length) {
    return content.replaceChildren(h("div", { class: "empty" }, icon("trash"), h("h2", {}, "The trash is empty"),
      "Things you delete stay here for " + (state.me.cleanup_days || 30) + " days."));
  }
  const rows = data.entries.map((e) => h("tr", { class: "item" },
    h("td", { class: "name" }, h("div", { class: "nm" }, thumb({ ...e, path: "", name: e.original.split("/").pop() }),
      h("span", { title: e.original }, e.original.split("/").pop()))),
    h("td", { class: "hide-small" }, parentOf(e.original) || "My files"),
    h("td", { class: "hide-small" }, when(e.deleted)),
    h("td", { class: "col-more" }, h("button", { class: "icon-btn", "aria-label": "More actions", onclick: (ev) => {
      ev.stopPropagation();
      menu(ev.currentTarget, [
        { icon: "restore", label: "Restore", fn: async () => { await api("POST", "/api/trash/restore", { name: e.trash_name }); toast("Restored"); render(); showStorage(); } },
        { icon: "trash", label: "Delete forever…", danger: true, fn: async () => {
          if (await ask({ title: "Delete forever?", text: "“" + e.original.split("/").pop() + "” will be deleted and can't be brought back.", ok: "Delete forever", danger: true })) {
            await api("POST", "/api/trash/delete", { name: e.trash_name });
            render();
          }
        } },
      ]);
    } }, icon("more")))));
  content.replaceChildren(
    h("div", { class: "bar" }, h("p", { class: "hint" }, "Things in the trash are deleted for good after " + (state.me.cleanup_days || 30) + " days."),
      h("button", { class: "danger", onclick: async () => {
        if (await ask({ title: "Empty the trash?", text: "Everything in the trash will be deleted and can't be brought back.", ok: "Empty trash", danger: true })) {
          await api("POST", "/api/trash/empty");
          render();
          showStorage();
        }
      } }, "Empty trash")),
    h("table", { class: "list" },
      h("thead", {}, h("tr", {}, h("th", {}, "Name"), h("th", { class: "hide-small" }, "Was in"), h("th", { class: "hide-small" }, "Deleted"), h("th", { class: "col-more" }))),
      h("tbody", {}, rows)));
}

// ------------------------------------------------------------------ shared links

async function renderLinks(seq) {
  const data = await api("GET", "/api/shares");
  if (seq !== loadSeq) return;
  const content = $("content");
  const note = data.links_enabled ? null
    : h("div", { class: "card page" }, h("p", {}, "Share links won't open for other people until HomeDrive is reachable from anywhere. Turn that on in HomeDrive on the computer it runs on."));
  const shares = data.shares.filter((s) => s.active);
  if (!shares.length) {
    return content.replaceChildren(note || "", h("div", { class: "empty" }, icon("share"), h("h2", {}, "No shared links"),
      "Use “Share link” on a file or folder to send it to anyone."));
  }
  const rows = shares.map((s) => h("tr", { class: "item" },
    h("td", { class: "name" }, h("div", { class: "nm" }, thumb({ name: s.name, path: s.path, is_dir: s.is_dir, mime: "" }), h("span", { title: s.path }, s.name),
      s.has_password ? h("span", { class: "pill" }, "Password") : null)),
    h("td", { class: "hide-small" }, s.expires ? "Until " + when(s.expires) : "No end date"),
    h("td", { class: "hide-small" }, s.downloads + (s.downloads === 1 ? " download" : " downloads")),
    h("td", { class: "col-more" }, h("button", { class: "icon-btn", "aria-label": "More actions", onclick: (ev) => {
      ev.stopPropagation();
      menu(ev.currentTarget, [
        s.url ? { icon: "share", label: "Copy link", fn: () => copyText(s.url) } : null,
        { icon: "folder", label: "Show in folder", fn: () => go("files", parentOf(s.path)) },
        "-",
        { icon: "close", label: "Stop sharing", danger: true, fn: async () => {
          await api("DELETE", "/api/shares/" + enc(s.token));
          toast("The link no longer works");
          render();
        } },
      ].filter(Boolean));
    } }, icon("more")))));
  content.replaceChildren(note || "",
    h("table", { class: "list" },
      h("thead", {}, h("tr", {}, h("th", {}, "Name"), h("th", { class: "hide-small" }, "Expires"), h("th", { class: "hide-small" }, "Downloads"), h("th", { class: "col-more" }))),
      h("tbody", {}, rows)));
}

// ------------------------------------------------------------------ settings

async function renderSettings(seq) {
  const me = (state.me = await api("GET", "/api/me"));
  const devices = await api("GET", "/api/devices");
  const users = me.is_admin ? await api("GET", "/api/users") : null;
  if (seq !== loadSeq) return;

  const account = h("div", { class: "card" },
    h("h2", {}, "Your account"),
    h("div", { class: "rows" },
      h("div", {}, h("div", { class: "grow" }, h("div", {}, me.username, " ", me.is_admin ? h("span", { class: "pill ok" }, "Admin") : null),
        h("div", { class: "sub" }, me.scope === "quota" ? size(me.used) + " of " + size(me.total) + " used"
          : size(me.drive_used) + " in HomeDrive · " + size(me.free) + " free on the disk")),
      h("button", { onclick: changePassword }, "Change password")),
      h("div", {}, h("div", { class: "grow" }, "Sign out of this browser", h("div", { class: "sub" }, "You'll need your password to sign in again here.")),
        h("button", { onclick: signOut }, "Sign out"))));

  const devRows = devices.devices.map((d) => h("div", {},
    h("div", { class: "grow" }, h("div", {}, d.name || "Device", " ", d.this_device ? h("span", { class: "pill ok" }, "This browser") : null),
      h("div", { class: "sub" }, "Added " + when(d.created) + (d.last_seen ? " · last used " + when(d.last_seen) : ""))),
    d.this_device ? null : h("button", { class: "danger", onclick: async () => {
      if (await ask({ title: "Remove “" + (d.name || "device") + "”?", text: "It won't be able to use HomeDrive until it's paired again with a new code.", ok: "Remove", danger: true })) {
        await api("DELETE", "/api/devices/" + enc(d.id));
        render();
      }
    } }, "Remove")));
  const devicesCard = h("div", { class: "card" },
    h("h2", {}, "Devices"),
    h("p", {}, "Phones, computers and browsers that can use your HomeDrive."),
    h("div", { class: "rows" }, devRows),
    h("button", { class: "primary", onclick: () => pairCode(me.username) }, icon("plus"), "Add a device"));

  const cards = [account, devicesCard];
  if (users) {
    const userRows = users.users.map((u) => h("div", {},
      h("div", { class: "grow" }, h("div", {}, u.username, " ", u.is_admin ? h("span", { class: "pill ok" }, "Admin") : null),
        u.used != null ? h("div", { class: "sub" }, size(u.used) + " used" + (u.quota ? " of " + size(u.quota) : "")) : null),
      u.is_admin ? null : h("button", { class: "icon-btn", "aria-label": "More actions", onclick: (ev) => {
        ev.stopPropagation();
        menu(ev.currentTarget, [
          { icon: "plus", label: "Pairing code for a device", fn: () => pairCode(u.username) },
          { icon: "file", label: "Set a new password…", fn: () => resetPassword(u.username) },
          "-",
          { icon: "trash", label: "Remove person…", danger: true, fn: async () => {
            if (await ask({ title: "Remove " + u.username + "?", text: "Their account is removed. Their files are kept on the HomeDrive computer.", ok: "Remove", danger: true,
              onOk: () => api("DELETE", "/api/users/" + enc(u.username)) })) render();
          } },
        ]);
      } }, icon("more"))));
    cards.push(h("div", { class: "card" },
      h("h2", {}, "People"),
      h("p", {}, "Everyone gets their own private files. Things in the Shared folder are for everyone."),
      h("div", { class: "rows" }, userRows),
      h("button", { onclick: addPerson }, icon("plus"), "Add a person")));
  }
  $("content").replaceChildren(h("div", { class: "page" }, cards));
}

function passwordField(placeholder, ac) {
  return h("input", { type: "password", placeholder, autocomplete: ac || "new-password" });
}

async function changePassword() {
  const old = passwordField("", "current-password"), nw = passwordField(""), again = passwordField("");
  const ok = await ask({
    title: "Change password", ok: "Change",
    body: h("div", {}, h("label", {}, "Current password"), old, h("label", {}, "New password"), nw, h("label", {}, "New password again"), again,
      h("p", { class: "hint" }, "Your other devices will ask for the new password (no new pairing code needed).")),
    onOk: async () => {
      if (nw.value !== again.value) throw new Error("The new passwords don't match.");
      await api("POST", "/api/me/password", { old_password: old.value, new_password: nw.value });
    },
  });
  if (ok) toast("Password changed");
}

async function resetPassword(name) {
  const nw = passwordField("");
  const ok = await ask({ title: "New password for " + name, body: h("div", {}, h("label", {}, "New password"), nw), ok: "Set password",
    onOk: () => api("POST", "/api/users/" + enc(name) + "/password", { password: nw.value }) });
  if (ok) toast("Password set");
}

async function addPerson() {
  const name = h("input", { autocapitalize: "none", spellcheck: "false", autocomplete: "off" }), pw = passwordField("");
  const made = await ask({ title: "Add a person", ok: "Add",
    body: h("div", {}, h("label", {}, "Username"), name, h("label", {}, "Password"), pw,
      h("p", { class: "hint" }, "Next you'll get a pairing code for their first device.")),
    onOk: () => api("POST", "/api/users", { username: name.value.trim(), password: pw.value }) });
  if (made) {
    render();
    pairCode(made.username);
  }
}

async function pairCode(user) {
  let data;
  try {
    data = await api("POST", "/api/devices/code", user === state.me.username ? {} : { username: user });
  } catch (e) {
    return toast(e.message);
  }
  const left = h("p", { class: "hint" });
  const tick = () => {
    const s = Math.max(0, Math.round(data.expires - Date.now() / 1000));
    left.textContent = s ? "Works once, for " + Math.floor(s / 60) + ":" + String(s % 60).padStart(2, "0") + " more." : "This code has run out. Close this and make a new one.";
  };
  tick();
  const timer = setInterval(tick, 1000);
  const where = state.me.address || location.origin;
  await ask({
    title: user === state.me.username ? "Add a device" : "Code for " + user, cancel: null, ok: "Done",
    body: h("div", {},
      h("p", {}, "On the new device, open HomeDrive (the app, or " + where + " in a browser), sign in" + (user === state.me.username ? "" : " as " + user) + " and type this code:"),
      h("div", { class: "code-big" }, data.code.slice(0, 3) + " " + data.code.slice(3)),
      left),
  });
  clearInterval(timer);
  if (state.view === "settings") render();
}

// ------------------------------------------------------------------ storage, sidebar, keys

async function showStorage() {
  try {
    const me = (state.me = await api("GET", "/api/me"));
    const used = me.scope === "quota" ? me.used : me.drive_used;
    const total = me.total || 1;
    const bar = h("div");
    bar.style.width = Math.min(100, (100 * me.used / total)).toFixed(1) + "%";
    $("storage").replaceChildren(h("div", { class: "meter" }, bar),
      me.scope === "quota" ? size(me.used) + " of " + size(me.total) + " used" : size(used) + " in HomeDrive · " + size(me.free) + " free");
  } catch { /* shown on the next page load */ }
}

function closeSide() {
  $("side").classList.remove("open");
  $("scrim").hidden = true;
}
$("menu-btn").addEventListener("click", () => {
  $("side").classList.add("open");
  $("scrim").hidden = false;
});
$("scrim").addEventListener("click", closeSide);

$("search-form").addEventListener("submit", (ev) => {
  ev.preventDefault();
  const q = $("search").value.trim();
  if (q) go("search", q); else go("files", "");
  $("search").blur();
});

function closeAll() {
  closeMenu();
  closeModal(null);
  closeViewer();
}

document.addEventListener("keydown", (ev) => {
  if (ev.key === "Escape") {
    if (openMenu) return closeMenu();
    if (!$("modal").hidden) return closeModal(null);
    if (!$("viewer").hidden) return closeViewer();
    if (state.selected.size) { state.selected.clear(); paintSelection(); }
    return;
  }
  if (!$("viewer").hidden) return viewer.keys && viewer.keys(ev);
  if (!state.me || !$("modal").hidden || ev.target.closest("input, select, textarea")) return;
  const items = selectedEntries();
  if ((ev.key === "Delete" || ev.key === "Backspace") && items.length) { ev.preventDefault(); trashItems(items); }
  else if (ev.key === "Enter" && items.length === 1) openEntry(items[0]);
  else if (ev.key === "F2" && items.length === 1) renameDialog(items[0]);
  else if ((ev.metaKey || ev.ctrlKey) && ev.key === "a" && ["files", "recent", "starred", "search"].includes(state.view)) {
    ev.preventDefault();
    state.selected = new Set(state.entries.map((e) => e.path));
    paintSelection();
  } else if (ev.key === "/") { ev.preventDefault(); $("search").focus(); }
});

// Click on empty space clears the selection.
$("content").addEventListener("click", (ev) => {
  if (!ev.target.closest("tr.item, button, input") && state.selected.size) {
    state.selected.clear();
    paintSelection();
  }
});

start();
