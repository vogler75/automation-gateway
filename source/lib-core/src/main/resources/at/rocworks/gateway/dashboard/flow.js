// Data flow: drivers on the left, the gateway in the middle, loggers and servers on the right.
import { div, el, span, svg, icon, note, link, number, rate, count, patch } from "./ui.js"
import {
  data,
  group,
  keyOf,
  pathOf,
  related,
  onDemand,
  problems,
  throughput,
  typeName,
  stateName,
  nameOf,
} from "./store.js"

const PREVIEW = 6 // components on each side of the small picture, and at least half of it for each group
let selected = null

export const stateIcon = { good: "check", warn: "alert", bad: "cross", idle: "off" }

/** The components that are connected to the selected one, and the component itself. */
function highlighted() {
  const c = data.components.find((x) => keyOf(x) === selected)
  if (!c) return null
  const others =
    c.Group === "Driver"
      ? [...related(c), ...group("Server").filter(onDemand)]
      : onDemand(c)
      ? group("Driver")
      : related(c)
  return new Set([c, ...others].map(keyOf))
}

/** Picks what fits into the small picture, components with problems first, in the order of the configuration. */
function pick(list, limit) {
  if (list.length <= limit) return list
  const first = new Set(
    [...list].sort((a, b) => b.down - a.down || (b.tone === "warn") - (a.tone === "warn")).slice(0, limit - 1)
  )
  return list.filter((c) => first.has(c))
}

export function flow(rerender, all = false) {
  if (!data.components.some((c) => keyOf(c) === selected)) selected = null
  const marked = highlighted()
  const choose = (key) => {
    selected = selected === key ? null : key
    rerender()
  }
  const [drivers, loggers, servers] = ["Driver", "Logger", "Server"].map(group)
  const limit = (others) => (all ? Infinity : Math.max(PREVIEW / 2, PREVIEW - others.length)),
    left = pick(drivers, limit([])),
    written = pick(loggers, limit(servers)),
    served = pick(servers, limit(loggers))
  const many = Math.max(left.length, written.length + served.length) > 10
  const edges = []
  const node = (c) => {
    const key = keyOf(c),
      value = throughput(c)
    const dim = marked && !marked.has(key)
    edges.push({
      key,
      side: c.Group === "Driver" ? "left" : "right",
      tone: c.tone,
      dim,
      active: marked?.has(key),
      // The width and the speed grow with the logarithm of the values per second.
      width: c.up && value > 0 ? Math.min(6, 1.5 + Math.log10(1 + value)) : 1.5,
      speed: c.up && value > 0 ? Math.min(5, 1 + Math.floor(Math.log10(1 + value))) : 0,
    })
    return el(
      "button",
      {
        type: "button",
        key,
        "data-key": key,
        class: "node " + c.tone + (dim ? " dim" : "") + (marked?.has(key) ? " marked" : ""),
        "aria-pressed": String(selected === key),
        title: nameOf(c) + " · " + typeName(c) + " · " + stateName(c),
        onclick: () => choose(key),
        onkeydown: (e) => {
          if (e.key === "Escape" && selected) choose(selected)
        },
      },
      icon(stateIcon[c.tone], 18),
      span("node-name", el("strong", null, nameOf(c)), span("node-type", typeName(c))),
      span(
        "node-value",
        el("strong", null, c.Group === "Server" && value == null ? "" : rate(value)),
        span("node-state", nodeState(c))
      )
    )
  }
  const rest = (list, shown, side, name) => {
    const hidden = list.length - shown.length
    if (!hidden) return null
    const key = "more-" + name
    edges.push({ key, side, tone: "idle", width: 1.5, speed: 0, dim: !!marked })
    return el(
      "a",
      { class: "node more", key, "data-key": key, href: "#flow" },
      count(hidden, "more " + name),
      icon("next", 14)
    )
  }
  const none = (text) => el("p", { class: "node-none" }, text)
  const heading = (text, n) => el("h3", { key: "h-" + text }, text, n > 0 && span("amount", number(n)))
  const last = data.history.at(-1)
  const sources = div(
    "flow-side",
    heading("Drivers", drivers.length),
    left.map(node),
    rest(drivers, left, "left", "driver"),
    !drivers.length && none("No drivers are configured.")
  )
  const hub = div(
    "hub",
    div(
      "hub-inner",
      el("img", { src: "logo.svg", alt: "", width: 40, height: 40 }),
      el("strong", null, "Gateway"),
      div("hub-rate", icon("in", 14), span("", rate(last?.InRate)), span("hub-label", "in")),
      div("hub-rate", icon("out", 14), span("", rate(last?.OutRate)), span("hub-label", "out"))
    )
  )
  const destinations = div(
    "flow-side",
    heading("Loggers", loggers.length),
    written.map(node),
    rest(loggers, written, "right", "logger"),
    !loggers.length && none("No loggers are configured."),
    heading("Servers", servers.length),
    served.map(node),
    rest(servers, served, "right", "server"),
    !servers.length && none("No servers are configured.")
  )
  const wires = div("wires drawn", svg("svg", { "aria-hidden": true }))
  wires.data = edges
  wires.draw = () => drawWires(wires)
  return [
    div("flow" + (many ? " many" : ""), wires, sources, hub, destinations),
    div(
      "flow-foot" + (selected ? " selected" : ""),
      caption(),
      el(
        "ul",
        { class: "flow-legend" },
        legend("good", "OK"),
        legend("warn", "Warning"),
        legend("bad", "Not connected"),
        legend("idle", "Stopped")
      )
    ),
  ]
}
const legend = (tone, text) => el("li", { class: tone }, icon(stateIcon[tone], 14), text)

function nodeState(c) {
  if (c.up && c.queue >= 0.8) return "Queue " + Math.round(c.queue * 100) + " %"
  if (c.up && c.lost > 0) return number(c.lost) + " lost"
  return stateName(c)
}

/** Says in words what the highlighting shows. */
function caption() {
  const c = data.components.find((x) => keyOf(x) === selected)
  if (!c)
    return el("p", { role: "status", class: "note" }, "Select a component to see what it is connected with.")
  const list = related(c)
  const demand = group("Server").filter(onDemand)
  let text
  if (onDemand(c)) text = " serves the topics of all drivers on demand."
  else if (c.Group === "Driver")
    text =
      (list.length ? " is used by " + count(list.length, "component") : " is not used by a logger") +
      (demand.length ? ", and " + count(demand.length, "server") + " can read it on demand." : ".")
  else
    text = list.length
      ? " gets its values from " + count(list.length, "driver") + "."
      : " has no topics of a driver."
  return el(
    "p",
    { role: "status", class: "note" },
    el("strong", null, nameOf(c)),
    text + " ",
    el("a", { class: "text-link", href: "#components/" + pathOf(c) }, "Show details")
  )
}

/** Connects the nodes with the gateway. Existing lines are changed in place, so their dots keep moving. */
function drawWires(wires) {
  const box = wires.parentElement,
    hub = box.querySelector(".hub"),
    old = wires.firstChild
  const next = svg("svg", { "aria-hidden": true, width: wires.clientWidth, height: wires.clientHeight })
  // On a small screen the lists are below each other, without lines.
  if (getComputedStyle(wires).display !== "none")
    for (const side of ["left", "right"]) {
      const edges = wires.data.filter((e) => e.side === side)
      edges.forEach((edge, i) => {
        const node = [...box.querySelectorAll(".node")].find((n) => n.dataset.key === edge.key)
        if (!node) return
        const y1 = node.offsetTop + node.offsetHeight / 2,
          x1 = side === "left" ? node.offsetLeft + node.offsetWidth : node.offsetLeft,
          x2 = side === "left" ? hub.offsetLeft : hub.offsetLeft + hub.offsetWidth
        const inner = Math.min(hub.offsetHeight - 40, edges.length * 26)
        const y2 = box.classList.contains("many")
          ? Math.min(Math.max(y1, hub.offsetTop + 20), hub.offsetTop + hub.offsetHeight - 20)
          : hub.offsetTop + hub.offsetHeight / 2 + ((i + 0.5) / edges.length - 0.5) * inner
        const middle = (x1 + x2) / 2
        // Always in the direction of the values.
        const d =
          side === "left"
            ? `M${x1} ${y1}C${middle} ${y1} ${middle} ${y2} ${x2} ${y2}`
            : `M${x2} ${y2}C${middle} ${y2} ${middle} ${y1} ${x1} ${y1}`
        const group = svg(
          "g",
          { class: "wire " + edge.tone + (edge.dim ? " dim" : "") + (edge.active ? " marked" : "") },
          svg("path", { d, class: "line", "stroke-width": edge.width.toFixed(1) }),
          ...(edge.speed
            ? [
                svg("path", {
                  d,
                  class: "dots speed-" + edge.speed,
                  "stroke-width": Math.max(2.4, edge.width * 0.8).toFixed(1),
                }),
              ]
            : []),
          svg("circle", { cx: x1, cy: y1, r: 3.5 }),
          svg("circle", { cx: x2, cy: y2, r: 3.5 })
        )
        group.key = edge.key
        next.append(group)
      })
    }
  patch(old, next)
}

/** Short texts for everything that is wrong, the worst first. */
export function issues(c) {
  const list = []
  if (c.State === "Failed") list.push("Not running")
  if (c.State === "Disconnected" && c.down) list.push("Disconnected")
  if (c.queue >= 0.8) list.push("Queue at " + Math.round(c.queue * 100) + " %")
  if (c.lost > 0) list.push(count(c.lost, "value") + " lost in the last hour")
  return list
}
export const sorted = () => problems().sort((a, b) => b.down - a.down)
