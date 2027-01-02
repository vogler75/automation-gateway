// Building blocks of the page: elements, icons, numbers and times.
// Parts are taken from the console of MonsterDB, Copyright (c) 2026 Andreas Vogler, MIT License.
// All texts of the gateway are inserted as text, never as HTML.

export const $ = (selector, root = document) => root.querySelector(selector)

const dispatch = (event) => event.currentTarget.on?.[event.type]?.(event)

/** Creates an element. Attributes that start with "on" are event handlers, "key" identifies it for patch(). */
export function el(tag, attrs, ...items) {
  const node = document.createElement(tag)
  let value
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v == null || v === false) continue
    if (k === "value") value = v
    else if (k === "key") node.key = v
    else if (k.startsWith("on")) {
      node.on ??= {}
      node.on[k.slice(2)] = v
      node.addEventListener(k.slice(2), dispatch)
    } else node.setAttribute(k, v === true ? "" : v)
  }
  node.append(...items.flat(Infinity).filter((x) => x != null && x !== false))
  if (value != null) node.value = value
  return node
}
export function svg(tag, attrs, ...items) {
  const node = document.createElementNS("http://www.w3.org/2000/svg", tag)
  for (const [k, v] of Object.entries(attrs)) if (v != null) node.setAttribute(k, v)
  node.append(...items.flat())
  return node
}

// A node with a draw function paints its own content after it was added, resized or got new data.
const drawn = new Set()
const sizes = new ResizeObserver((entries) => entries.forEach((e) => e.target.draw()))

/**
 * Changes the tree `from` so that it looks like `to`, and keeps all elements that exist in both.
 * So focus, scroll positions and running animations survive a refresh.
 */
export function patch(from, to) {
  const changed = []
  morph(from, to, changed)
  for (const node of drawn)
    if (!node.isConnected) {
      sizes.unobserve(node)
      drawn.delete(node)
    }
  for (const node of from.querySelectorAll(".drawn"))
    if (!drawn.has(node)) {
      drawn.add(node)
      sizes.observe(node)
    }
  changed.forEach((node) => node.draw())
}
/** Shows `items` as the content of `node`, see patch(). */
export function fill(node, ...items) {
  const to = node.cloneNode(false)
  to.append(...items.flat(Infinity).filter((x) => x != null && x !== false && x !== ""))
  patch(node, to)
}
const alike = (a, b) => a.nodeType === b.nodeType && a.nodeName === b.nodeName && a.key === b.key

function morph(from, to, changed) {
  if (from.nodeType !== Node.ELEMENT_NODE) {
    if (from.data !== to.data) from.data = to.data
    return
  }
  for (const { name } of [...from.attributes]) if (!to.hasAttribute(name)) from.removeAttribute(name)
  for (const { name, value } of to.attributes)
    if (from.getAttribute(name) !== value) from.setAttribute(name, value)
  for (const type of Object.keys(to.on || {})) if (!from.on?.[type]) from.addEventListener(type, dispatch)
  from.on = to.on
  if (to.draw) {
    from.data = to.data
    changed.push(from)
    return
  }
  const old = [...from.childNodes],
    keyed = new Map(old.filter((n) => n.key != null).map((n) => [n.key, n])),
    plain = old.filter((n) => n.key == null)
  const next = [...to.childNodes].map((node) => {
    let match
    if (node.key != null) {
      match = keyed.get(node.key)
      keyed.delete(node.key)
    } else {
      const index = plain.findIndex((n) => alike(n, node))
      if (index >= 0) match = plain.splice(0, index + 1)[index]
    }
    return match && alike(match, node) ? [match, node] : [node, null]
  })
  const kept = new Set(next.map(([node]) => node))
  for (const node of old) if (!kept.has(node)) node.remove()
  let cursor = from.firstChild
  for (const [node, update] of next) {
    if (node === cursor) cursor = cursor.nextSibling
    else from.insertBefore(node, cursor)
    if (update) morph(node, update, changed)
  }
  if (["INPUT", "SELECT"].includes(from.nodeName) && from.value !== to.value) from.value = to.value
}

const shapes = {
  grid: "M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z",
  flow: "M3 6h4c5 0 4 6 9 6h5M3 18h4c5 0 4-6 9-6m2-3 3 3-3 3",
  server: "M3 4h18v6H3z M3 14h18v6H3z M7 7h1m-1 10h1",
  db: "M4 6a8 3 0 1 1 16 0 8 3 0 1 1-16 0m0 0v12c0 4 16 4 16 0V6M4 12c0 4 16 4 16 0",
  driver: "M9 2v5m6-5v5M6 7h12v5a6 6 0 0 1-12 0zM12 18v4",
  logs: "M4 5h16M4 10h16M4 15h10M4 20h7",
  settings: "M3 6h4m4 0h10M3 18h10m4 0h4M7 3v6h4V3z M13 15v6h4v-6z",
  chip: "M6 6h12v12H6zM10 10h4v4h-4zM9 2v4m6-4v4M9 18v4m6-4v4M2 9h4m-4 6h4m12-6h4m-4 6h4",
  next: "M9 5l7 7-7 7",
  back: "M15 5l-7 7 7 7",
  down: "M5 9l7 7 7-7",
  in: "M12 3v12m-5-5 5 5 5-5M4 20h16",
  out: "M12 16V4m-5 5 5-5 5 5M4 20h16",
  drop: "M12 3c4 5 6 8 6 11a6 6 0 0 1-12 0c0-3 2-6 6-11z",
  queue: "M4 6h16v4H4zM4 14h16v4H4z",
  refresh: "M20 11a8 8 0 1 0-1 6M20 4v7h-7",
  check: "M3 12a9 9 0 1 1 18 0 9 9 0 1 1-18 0m5 0 3 3 5-6",
  cross: "M3 12a9 9 0 1 1 18 0 9 9 0 1 1-18 0m6-3 6 6m0-6-6 6",
  off: "M3 12a9 9 0 1 1 18 0 9 9 0 1 1-18 0m5 0h8",
  alert: "M12 3 2 21h20L12 3zm0 6v5m0 3v.2",
  clock: "M3 12a9 9 0 1 1 18 0 9 9 0 1 1-18 0m9-5v5l3 2",
  pause: "M8 5v14M16 5v14",
  play: "M7 4l12 8-12 8z",
  pulse: "M2 12h5l3-9 4 18 3-9h5",
  signin: "M14 4h6v16h-6M4 12h12m-5-5 5 5-5 5",
  signout: "M10 4H4v16h6m-1-8h12m-5-5 5 5-5 5",
  external: "M14 4h6v6M20 4l-9 9M18 14v6H4V6h6",
}
export const icon = (name, size = 17) =>
  svg(
    "svg",
    {
      "aria-hidden": true,
      width: size,
      height: size,
      viewBox: "0 0 24 24",
      fill: "none",
      stroke: "currentColor",
      "stroke-linecap": "round",
      "stroke-linejoin": "round",
      "stroke-width": 1.8,
    },
    svg("path", { d: shapes[name] })
  )
export const div = (cls, ...parts) => el("div", { class: cls }, parts)
export const span = (cls, ...parts) => el("span", { class: cls }, parts)
export const note = (...parts) => el("p", { class: "note" }, parts)
export const button = (text, onclick, symbol, cls = "", attrs = {}) =>
  el("button", { type: "button", class: "button " + cls, onclick, ...attrs }, symbol && icon(symbol), text)
export const link = (text, href, symbol, cls = "", attrs = {}) =>
  el("a", { class: "button " + cls, href, ...attrs }, text, symbol && icon(symbol, 15))
export const title = (text, sub, ...actions) =>
  div("title", div("title-text", el("h1", null, text), sub && note(sub)), div("actions", actions))
export const section = (name, body, tools, cls = "") =>
  el("section", { class: "card " + cls }, div("section-head", el("h2", null, name), tools), body)
export const empty = (symbol, text, sub, action) =>
  div("empty", icon(symbol, 26), el("strong", null, text), sub && note(sub), action)
/** A row of buttons of which one is selected. */
export const choice = (label, options, value, change) =>
  el(
    "div",
    { class: "segments", role: "group", "aria-label": label },
    options.map(([v, text]) =>
      button(text, () => change(v), null, "segment", { "aria-pressed": String(v === value) })
    )
  )
export const select = (label, options, value, change) =>
  el(
    "select",
    { "aria-label": label, value, onchange: (e) => change(e.target.value) },
    options.map(([v, text]) => el("option", { value: v }, text))
  )

const format = (v, digits) => v.toLocaleString("en-US", { maximumFractionDigits: digits })
const compact = new Intl.NumberFormat("en-US", { notation: "compact", maximumFractionDigits: 2 })
/** A readable number, large ones are shortened. */
export function number(v) {
  if (v == null) return "—"
  const size = Math.abs(v)
  return size >= 1e6 ? compact.format(v) : format(v, size >= 100 ? 0 : size >= 10 ? 1 : 2)
}
export const exact = (v) => (v == null ? null : format(v, 3))
export const rate = (v) => (v == null ? "—" : number(v) + " /s")
export const percent = (v) => (v == null ? "—" : Math.round(v * 100) + " %")
export const count = (n, one, many = one + "s") => number(n) + " " + (n === 1 ? one : many)
export function bytes(v) {
  if (v == null) return "—"
  let i = 0
  while (v >= 1024 && i < 5) {
    v /= 1024
    i++
  }
  return format(v, v >= 100 || i === 0 ? 0 : 1) + " " + ["B", "KiB", "MiB", "GiB", "TiB", "PiB"][i]
}
export function duration(ms) {
  const s = Math.max(0, Math.round(ms / 1000)),
    parts = (a, x, b, y) => a + " " + x + (b ? " " + b + " " + y : "")
  if (s < 60) return s + " s"
  if (s < 3600) return Math.floor(s / 60) + " min"
  if (s < 86400) return parts(Math.floor(s / 3600), "h", Math.floor((s % 3600) / 60), "min")
  return parts(Math.floor(s / 86400), "d", Math.floor((s % 86400) / 3600), "h")
}
const pad = (n) => String(n).padStart(2, "0")
const day = (d) => d.toLocaleDateString("en-GB", { day: "numeric", month: "short", year: "numeric" })
export function clock(ts, seconds = true) {
  const d = new Date(ts)
  return pad(d.getHours()) + ":" + pad(d.getMinutes()) + (seconds ? ":" + pad(d.getSeconds()) : "")
}
export function zone(ts) {
  const minutes = -new Date(ts).getTimezoneOffset(),
    size = Math.abs(minutes)
  return "UTC" + (minutes < 0 ? "-" : "+") + pad(Math.floor(size / 60)) + ":" + pad(size % 60)
}
/** A local time. The date is added if it is not the day of `now`, the tooltip has everything. */
export function time(ts, now = Date.now()) {
  if (ts == null) return span("", "—")
  const d = new Date(ts),
    today = d.toDateString() === new Date(now).toDateString()
  return el(
    "time",
    { datetime: d.toISOString(), title: day(d) + ", " + clock(d) + " (" + zone(d) + ")" },
    today ? clock(d) : day(d) + ", " + clock(d)
  )
}
