// Line charts as SVG. Based on the console of MonsterDB, Copyright (c) 2026 Andreas Vogler, MIT License.
import { div, el, span, svg, number, clock, zone, fill } from "./ui.js"

// Checked on the color of the cards for contrast and color vision deficiencies.
const colors = ["#12a587", "#7a86f0"]
const GAP = 20000 // no line between samples that are further apart

/**
 * options: series [{name, points [{x, y}]}], range [from, to], format, label, unit,
 * max (upper end of the scale, otherwise from the values), base (1024 for round scale values of bytes)
 */
export function lineChart(options) {
  const node = div("chart drawn")
  node.data = options
  node.draw = () => draw(node)
  return node
}

/** Round values for the scale, starting at 0. */
function scale(max, base = 10) {
  const raw = (max || 1) / 4
  const power = base ** Math.floor(Math.log(raw) / Math.log(base))
  const steps = base === 1024 ? [1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024] : [1, 2, 2.5, 5, 10]
  const step = steps.find((n) => n * power >= raw * 0.999) * power
  return Array.from({ length: Math.ceil((max || 1) / step - 0.001) + 1 }, (_, i) => i * step)
}

function draw(node) {
  if (!node.parts) {
    const readout = div("readout"),
      graph = svg("svg", { role: "img", tabindex: 0 }),
      plot = div("plot", graph)
    node.parts = { readout, graph, plot }
    node.append(readout, plot)
    listen(node)
  }
  const { graph, plot } = node.parts
  const { series, range, label, format = number, max: fixed, base } = node.data
  const w = plot.clientWidth,
    h = plot.clientHeight
  if (!w) return
  const [start, end] = range
  const values = series.flatMap((s) => s.points).filter((p) => p.y != null && p.x >= start)
  const ticks = scale(fixed || Math.max(0, ...values.map((p) => p.y)) * 1.05, base),
    max = ticks.at(-1)
  const left = 12 + Math.max(...ticks.map((v) => format(v).length)) * 7,
    right = 10,
    top = 10,
    bottom = h - 26
  const X = (x) => left + ((x - start) / (end - start)) * (w - left - right)
  const Y = (y) => bottom - (y / max) * (bottom - top)
  const round = (n) => Math.round(n * 10) / 10
  const shapes = ticks.map((v) => [
    svg("path", { d: `M${left} ${round(Y(v)) + 0.5}H${w - right}`, class: "gridline" }),
    svg("text", { x: left - 9, y: Y(v) + 4, "text-anchor": "end" }, format(v)),
  ])
  // Full minutes as labels, as many as there is room for.
  const every = [1, 2, 5, 10, 15, 30].find((m) => ((end - start) / 60000 / m) * 60 < w - left) * 60000
  for (let t = Math.ceil(start / every) * every; t <= end; t += every)
    if (X(t) > left + 14 && X(t) < w - right - 14)
      shapes.push(svg("text", { x: X(t), y: h - 6, "text-anchor": "middle" }, clock(t, false)))
  series.forEach((s, i) => {
    const points = s.points.filter((p) => p.x >= start)
    let line = []
    const flush = () => {
      if (!line.length) return
      const d = "M" + line.map((p) => round(X(p.x)) + " " + round(Y(p.y))).join("L")
      if (series.length === 1 && line.length > 1)
        shapes.push(
          svg("path", {
            d: `${d}V${bottom}H${round(X(line[0].x))}Z`,
            fill: colors[i],
            "fill-opacity": 0.16,
          })
        )
      shapes.push(svg("path", { d: line.length > 1 ? d : d + "h.1", stroke: colors[i], class: "line" }))
      line = []
    }
    points.forEach((p) => {
      if (p.y == null || (line.length && p.x - line.at(-1).x > GAP)) flush()
      if (p.y != null) line.push(p)
    })
    flush()
  })
  if (!values.length)
    shapes.push(
      svg(
        "text",
        { x: (left + w) / 2, y: (top + bottom) / 2, "text-anchor": "middle", class: "nodata" },
        "No samples yet"
      )
    )
  const guide = svg("g", {})
  graph.setAttribute("width", w)
  graph.setAttribute("height", h)
  graph.setAttribute("aria-label", label + ". Use the arrow keys to read the values.")
  graph.replaceChildren(...shapes.flat(), guide)
  Object.assign(node.parts, { X, Y, top, bottom, guide, left, width: w - left - right })
  inspect(node)
}

const near = (points, x) =>
  points.reduce((best, p) => (!best || Math.abs(p.x - x) < Math.abs(best.x - x) ? p : best), null)

/** Shows the values at the selected time, otherwise the latest ones. */
function inspect(node) {
  const { X, Y, top, bottom, guide, readout } = node.parts
  const { series, range, format = number, unit = "" } = node.data
  const visible = series.map((s) => s.points.filter((p) => p.x >= range[0]))
  const at = near(visible.flat(), node.at ?? range[1])?.x
  guide.replaceChildren()
  if (node.at != null && at != null)
    guide.append(svg("path", { d: `M${X(at)} ${top}V${bottom}`, class: "guide" }))
  // Unchanged values stay, otherwise a screen reader repeats them
  fill(
    readout,
    ...series.map((s, i) => {
      const point = at == null ? null : visible[i].find((p) => p.x === at)
      if (node.at != null && point?.y != null)
        guide.append(svg("circle", { cx: X(at), cy: Y(point.y), r: 4.5, fill: colors[i], class: "marker" }))
      return span(
        "legend-key",
        svg(
          "svg",
          { width: 10, height: 10, "aria-hidden": true },
          svg("circle", { cx: 5, cy: 5, r: 4.5, fill: colors[i] })
        ),
        s.name,
        el("strong", null, format(point?.y) + (point?.y == null ? "" : unit))
      )
    }),
    el(
      "span",
      { class: "readout-time", title: at && zone(at) },
      at == null ? "" : node.at == null ? "Now" : clock(at)
    )
  )
}
function listen(node) {
  const { graph, readout } = node.parts
  const leave = () => {
    node.at = null
    readout.removeAttribute("aria-live")
    inspect(node)
  }
  graph.addEventListener("pointermove", (e) => {
    const [start, end] = node.data.range,
      { left, width } = node.parts
    node.at = start + ((e.clientX - graph.getBoundingClientRect().left - left) / width) * (end - start)
    inspect(node)
  })
  graph.addEventListener("pointerleave", leave)
  graph.addEventListener("blur", leave)
  graph.addEventListener("keydown", (e) => {
    const step = { ArrowLeft: -1, ArrowRight: 1 }[e.key]
    if (!step) return
    e.preventDefault()
    const times = [...new Set(node.data.series.flatMap((s) => s.points.map((p) => p.x)))]
      .filter((x) => x >= node.data.range[0])
      .sort((a, b) => a - b)
    if (!times.length) return
    readout.setAttribute("aria-live", "polite")
    const at = node.at ?? times.at(-1),
      index = times.reduce((best, x, i) => (Math.abs(x - at) < Math.abs(times[best] - at) ? i : best), 0)
    node.at = times[Math.min(times.length - 1, Math.max(0, index + step))]
    inspect(node)
  })
}

/** A small line without a scale that shows the trend in a table. */
export function sparkline(points) {
  const values = points.filter((p) => p.y != null)
  if (values.length < 2) return null
  const start = values[0].x,
    span = values.at(-1).x - start,
    max = Math.max(...values.map((p) => p.y)) || 1
  const d = values
    .map((p) => (((p.x - start) / span) * 100).toFixed(1) + " " + (22 - (p.y / max) * 19).toFixed(1))
    .join("L")
  return svg(
    "svg",
    { class: "sparkline", viewBox: "0 0 100 24", preserveAspectRatio: "none", "aria-hidden": true },
    svg("path", { d: "M" + d })
  )
}
