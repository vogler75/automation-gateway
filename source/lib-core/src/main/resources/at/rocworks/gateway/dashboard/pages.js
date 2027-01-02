// The pages. Each function returns the content for the current data.
import {
  div,
  el,
  span,
  svg,
  icon,
  note,
  button,
  link,
  title,
  section,
  empty,
  choice,
  select,
  number,
  exact,
  rate,
  percent,
  count,
  bytes,
  duration,
  time,
  zone,
} from "./ui.js"
import {
  data,
  group,
  keyOf,
  pathOf,
  samplesOf,
  known,
  related,
  onDemand,
  throughput,
  typeName,
  stateName,
  nameOf,
  sum,
  messages,
} from "./store.js"
import { lineChart, sparkline } from "./charts.js"
import { actionError, canConfigure, componentActions, isPageServer } from "./config.js"
import { flow, issues, sorted, stateIcon } from "./flow.js"

let minutes = 15 // the time range of all charts

const since = (ts) => duration(data.now - Date.parse(ts))
const range = () => [data.now - minutes * 60000, data.now]
const points = (samples, name) => samples.map((s) => ({ x: s.t, y: s[name] }))
const detailsPath = (c) => "#components/" + pathOf(c)
const state = (c) =>
  span(
    "state " + (c.down ? "bad" : c.up ? "good" : "idle"),
    icon(stateIcon[c.down ? "bad" : c.up ? "good" : "idle"], 15),
    stateName(c)
  )
const period = (rerender) =>
  choice(
    "Time range",
    [
      [5, "5 min"],
      [15, "15 min"],
      [60, "1 hour"],
    ],
    minutes,
    (v) => {
      minutes = v
      rerender()
    }
  )

function stat(label, value, info, symbol, tone = "", extra) {
  return div(
    "card stat " + tone,
    div("stat-title", span("", label), icon(symbol, 18)),
    el("strong", null, value),
    extra,
    span("stat-info", info)
  )
}
/** A bar for the level of a queue. The attributes avoid inline styles, the security policy forbids them. */
const bar = (level) =>
  svg(
    "svg",
    { class: "bar " + (level >= 0.8 ? "warn" : ""), width: "100%", height: 6, "aria-hidden": true },
    svg("rect", { width: "100%", height: 6, rx: 3, class: "track" }),
    svg("rect", { width: Math.min(100, Math.max(level * 100, level > 0 ? 2 : 0)) + "%", height: 6, rx: 3 })
  )

const nothing = () =>
  empty(
    "flow",
    "No components yet",
    canConfigure()
      ? "The gateway runs, but its configuration has no drivers, loggers or servers."
      : "The gateway runs, but its configuration has no drivers, loggers or servers. Add them to the configuration file and restart the gateway.",
    canConfigure() && addButton()
  )
const addButton = () =>
  el("a", { class: "button primary small", href: "#add" }, icon("add", 15), "Add component")

// Overview

export function overview({ rerender }) {
  const wanted = data.components.filter((c) => c.Enabled !== false || c.up),
    up = wanted.filter((c) => c.up).length,
    stopped = data.components.length - wanted.length
  const last = data.history.at(-1),
    lost = sum(data.history)
  const fullest = data.components.filter((c) => c.queue != null).sort((a, b) => b.queue - a.queue)[0]
  return [
    title("Overview", "State and throughput of your gateway"),
    div(
      "stats",
      stat(
        "Connected",
        up + " / " + wanted.length,
        [
          wanted.length === 0
            ? "Nothing configured"
            : up < wanted.length
            ? wanted.length - up + " not connected"
            : "All components",
          stopped > 0 && ", " + stopped + " disabled",
        ],
        "pulse",
        wanted.some((c) => c.down) ? "bad" : ""
      ),
      stat("Values in", rate(last?.InRate), "Received by " + count(group("Driver").length, "driver"), "in"),
      stat("Values out", rate(last?.OutRate), "Written by " + count(group("Logger").length, "logger"), "out"),
      stat("Lost values", number(lost), "In the last hour", "drop", lost > 0 ? "warn" : ""),
      stat(
        "Highest queue level",
        percent(fullest?.queue),
        fullest ? (fullest.queue > 0 ? nameOf(fullest) : "All queues are empty") : "No logger has a queue",
        "queue",
        fullest?.queue >= 0.8 ? "warn" : "",
        fullest && bar(fullest.queue)
      )
    ),
    data.components.length === 0 && el("section", { class: "card" }, nothing()),
    data.components.length > 0 && attention(),
    data.components.length > 0 &&
      section("Data flow", flow(rerender), link("Large view", "#flow", "next", "small bare"), "flow-card"),
    data.components.length > 0 &&
      section(
        "Throughput",
        rates(data.history, "Values in and out of the gateway", "Values in", "Values out"),
        period(rerender)
      ),
  ]
}
const rates = (samples, label, input, output) =>
  lineChart({
    label,
    range: range(),
    unit: " /s",
    series: [
      { name: input, points: points(samples, "InRate") },
      { name: output, points: points(samples, "OutRate") },
    ],
  })

const SHOWN = 5
let everything = false
function attention() {
  const list = sorted()
  const pending = data.components.filter((c) => c.Enabled !== false && !c.up).length
  if (!list.length)
    return el(
      "section",
      { class: "card calm", key: "attention" },
      icon(pending ? "clock" : "check", 22),
      div(
        "",
        el("h2", null, pending ? "No problems so far" : "Everything is fine"),
        note(
          pending
            ? count(pending, "component has", "components have") + " not been started yet."
            : "All enabled components are connected, no values were lost in the last hour and no queue is filling up."
        )
      )
    )
  const shown = everything ? list : list.slice(0, SHOWN)
  return el(
    "section",
    { class: "card", key: "attention" },
    div(
      "section-head",
      el(
        "h2",
        null,
        "Needs attention",
        span("amount " + (list.some((c) => c.down) ? "bad" : "warn"), number(list.length))
      )
    ),
    el(
      "ul",
      { class: "issues" },
      shown.map((c) =>
        el(
          "li",
          { key: keyOf(c), class: c.tone },
          icon(stateIcon[c.tone], 19),
          div(
            "issue-text",
            div(
              "issue-head",
              el("a", { class: "text-link", href: detailsPath(c) }, nameOf(c)),
              span("muted", typeName(c))
            ),
            el("strong", null, issues(c).join(" · ")),
            c.down && c.LastError && el("p", { class: "error-text clip", title: c.LastError }, c.LastError)
          ),
          span(
            "issue-time",
            c.down
              ? c.Since && ["for ", since(c.Since)]
              : c.lostAt && [
                  "last loss ",
                  data.now - c.lostAt < 10000 ? "just now" : duration(data.now - c.lostAt) + " ago",
                ]
          )
        )
      )
    ),
    list.length > SHOWN &&
      el(
        "div",
        { class: "card-foot" },
        button(
          everything ? "Show less" : "Show all " + list.length,
          () => {
            everything = !everything
            window.dispatchEvent(new Event("render"))
          },
          null,
          "small bare",
          { "aria-expanded": String(everything) }
        )
      )
  )
}

// Data flow

export function dataFlow({ rerender }) {
  return [
    title("Data flow", "From the devices through the gateway to databases, brokers and clients"),
    data.components.length
      ? el("section", { class: "card flow-card" }, flow(rerender, true))
      : el("section", { class: "card" }, nothing()),
  ]
}

// Components

const filter = { group: "", problems: false, text: "" }
export function components(context) {
  const { path, rerender } = context
  if (path.length === 2) return details(path, context)
  const text = filter.text.trim().toLowerCase()
  const list = data.components.filter(
    (c) =>
      (!filter.group || c.Group === filter.group) &&
      (!filter.problems || c.tone === "bad" || c.tone === "warn") &&
      (!text ||
        [c.Id, typeName(c), c.Endpoint, stateName(c)].some((s) => (s || "").toLowerCase().includes(text)))
  )
  const set = (name) => (value) => {
    filter[name] = value
    rerender()
  }
  const groups = ["Driver", "Server", "Logger"].map((name) => [name, list.filter((c) => c.Group === name)])
  return [
    title(
      "Components",
      count(data.components.length, "component") + " in the configuration",
      canConfigure() && data.components.length > 0 && addButton()
    ),
    !data.components.length && el("section", { class: "card" }, nothing()),
    data.components.length > 0 &&
      div(
        "filters",
        choice(
          "Group",
          [
            ["", "All"],
            ["Driver", "Drivers"],
            ["Server", "Servers"],
            ["Logger", "Loggers"],
          ],
          filter.group,
          set("group")
        ),
        button("Only problems", () => set("problems")(!filter.problems), "alert", "toggle", {
          "aria-pressed": String(filter.problems),
        }),
        search("Filter by name, type or endpoint", filter.text, set("text"))
      ),
    data.components.length > 0 &&
      (list.length
        ? groups
            .filter(([, items]) => items.length)
            .map(([name, items]) =>
              el(
                "section",
                { class: "card", key: name },
                div("section-head", el("h2", null, name + "s", span("amount", number(items.length)))),
                componentTable(name, items)
              )
            )
        : el(
            "section",
            { class: "card", key: "none" },
            empty(
              "grid",
              "No component matches the filter",
              null,
              button("Reset the filter", () => {
                Object.assign(filter, { group: "", problems: false, text: "" })
                rerender()
              })
            )
          )),
  ]
}
const search = (label, value, change) =>
  el("input", {
    type: "search",
    class: "search",
    placeholder: label,
    "aria-label": label,
    value,
    autocomplete: "off",
    spellcheck: "false",
    oninput: (e) => change(e.target.value),
  })

function componentTable(name, items) {
  const server = name === "Server",
    logger = name === "Logger"
  const heads = [
    "Name",
    "State",
    "Endpoint",
    !server && "Trend",
    !server && (name === "Driver" ? "Values in" : "Values out"),
    logger && "Lost, 1 h",
    logger && "Queue",
  ]
  return div(
    "scroll",
    el(
      "table",
      { class: "components " + name.toLowerCase() },
      el(
        "thead",
        null,
        el(
          "tr",
          null,
          heads
            .filter(Boolean)
            .map((h) => el("th", { scope: "col", class: "col-" + h.split(/[ ,]/)[0].toLowerCase() }, h))
        )
      ),
      el(
        "tbody",
        null,
        items.map((c) => {
          const open = (e) => {
            if (!e.target.closest("a") && !String(getSelection())) location.hash = detailsPath(c)
          }
          return el(
            "tr",
            { key: keyOf(c), onclick: open },
            el(
              "td",
              { class: "col-name" },
              el("a", { href: detailsPath(c), class: "row-link", title: c.Id }, nameOf(c)),
              span("sub", typeName(c))
            ),
            el("td", { class: "col-state" }, state(c), c.Since && span("sub", "for " + since(c.Since))),
            el(
              "td",
              { class: "col-endpoint", title: c.Endpoint },
              c.Endpoint ? el("code", null, c.Endpoint) : span("muted", "—")
            ),
            !server &&
              el(
                "td",
                { class: "col-trend" },
                sparkline(
                  points(
                    samplesOf(c).filter((s) => s.t > data.now - 900000),
                    logger ? "OutRate" : "InRate"
                  )
                )
              ),
            !server && el("td", { class: "col-values", title: exact(throughput(c)) }, rate(throughput(c))),
            logger &&
              el(
                "td",
                { class: "col-lost" + (c.lost > 0 ? " warn" : ""), title: exact(c.lost) },
                number(c.lost)
              ),
            logger &&
              el(
                "td",
                { class: "col-queue" },
                c.queue == null ? span("muted", "—") : div("queue", span("", percent(c.queue)), bar(c.queue))
              )
          )
        })
      )
    )
  )
}

// Details of a component

const recent = { key: null, list: null, error: null }
async function loadRecent(c) {
  const key = keyOf(c)
  if (recent.key !== key) Object.assign(recent, { key, list: null, error: null })
  try {
    const list = await messages({ type: c.Type, id: c.Id, level: "FINE", last: 20 })
    if (recent.key === key) Object.assign(recent, { list, error: null })
  } catch (e) {
    if (e.code === "AUTH") throw e
    if (recent.key === key) recent.error = e.message
  }
}

function details(path, context) {
  const { rerender } = context
  const c = known({ Type: path[0], Id: path[1] })
  const back = link("All components", "#components", null, "small")
  if (!c)
    return [
      title(path[1] || path[0], "This component does not exist", back),
      el(
        "section",
        { class: "card" },
        empty("grid", "Component not found", "It is not in the configuration of the gateway anymore.")
      ),
    ]
  const samples = samplesOf(c),
    isQueue = c.QueueCapacity > 0,
    size = c.QueueUnit === "Bytes" ? bytes : number
  const metrics = c.ValuesIn != null || c.ValuesOut != null
  const [input, output] =
    c.Group === "Driver"
      ? ["Values from the device", "Values to the device"]
      : ["Values from the drivers", "Values written"]
  const numbers = [
    ["Values in", number(c.ValuesIn), c.ValuesIn],
    ["Values out", number(c.ValuesOut), c.ValuesOut],
    ["Lost values", number(c.ValuesLost), c.ValuesLost, c.ValuesLost > 0],
    ["Write failures", number(c.WriteFailures), c.WriteFailures, c.WriteFailures > 0],
    [
      "Subscription failures",
      number(c.SubscriptionFailures),
      c.SubscriptionFailures,
      c.SubscriptionFailures > 0,
    ],
    ["Subscribed topics", number(c.SubscribedTopics), c.SubscribedTopics],
  ].filter(([, , v]) => v != null)
  const earlier = c.up && !(Date.parse(c.LastErrorTime) > Date.parse(c.Since))
  return [
    title(nameOf(c), typeName(c) + (canConfigure() && isPageServer(c) ? ", provides this page" : ""), state(c), ...componentActions(c, context), back),
    actionError(c),
    c.tone === "warn" &&
      div("message-box warn", icon("alert", 18), div("", el("strong", null, issues(c).join(" · ")))),
    c.LastError &&
      div(
        "message-box " + (earlier ? "idle" : c.down ? "bad" : "warn"),
        icon(earlier ? "clock" : "alert", 18),
        div(
          "",
          el("strong", null, earlier ? "Earlier error" : "Last error"),
          c.LastErrorTime &&
            span("muted", " · ", time(c.LastErrorTime, data.now), ", " + since(c.LastErrorTime) + " ago"),
          el("p", { class: "error-text" }, c.LastError)
        )
      ),
    div(
      "detail-grid",
      section(
        "Connection",
        facts([
          [
            "State",
            [stateName(c), c.Since && [" for " + since(c.Since) + ", since ", time(c.Since, data.now)]],
          ],
          [
            c.Group === "Server" ? "Listens on" : "Endpoint",
            c.Endpoint ? el("code", null, c.Endpoint) : "Unknown",
          ],
          ["Enabled", c.Enabled === false ? "No" : "Yes"],
          c.Group === "Driver"
            ? ["Used by", references(related(c), "No logger")]
            : [
                "Sources",
                onDemand(c) ? "All drivers, on demand" : references(c.Sources || [], "No topics of a driver"),
              ],
        ])
      ),
      (numbers.length > 0 || isQueue) &&
        section("Since the start of the gateway", [
          div(
            "numbers",
            numbers.map(([label, value, raw, warn]) =>
              div(
                "number" + (warn ? " warn" : ""),
                span("label", label),
                el("strong", { title: exact(raw) }, value)
              )
            )
          ),
          isQueue &&
            div(
              "queue-box",
              div(
                "queue-line",
                span("label", "Queue"),
                span(
                  "",
                  size(c.QueueSize) +
                    " of " +
                    size(c.QueueCapacity) +
                    (c.QueueUnit === "Bytes" ? "" : " values"),
                  el("strong", null, percent(c.queue))
                )
              ),
              bar(c.queue)
            ),
        ])
    ),
    metrics &&
      section("Throughput", rates(samples, "Throughput of " + nameOf(c), input, output), period(rerender)),
    isQueue &&
      section(
        "Queue",
        lineChart({
          label: "Queue of " + nameOf(c),
          range: range(),
          format: size,
          max: c.QueueCapacity,
          base: c.QueueUnit === "Bytes" ? 1024 : 10,
          unit: c.QueueUnit === "Bytes" ? "" : " values",
          series: [{ name: "Used", points: points(samples, "QueueSize") }],
        }),
        metrics ? null : period(rerender)
      ),
    section(
      "Last messages",
      recent.key !== keyOf(c) || (!recent.list && !recent.error)
        ? div("connecting", "Loading…")
        : recent.list
        ? recent.list.length
          ? messageList(recent.list, false)
          : empty("logs", "No messages", "This component has not logged anything yet.")
        : empty("alert", "The messages could not be loaded", recent.error),
      link("Open in logs", "#logs/" + pathOf(c), "next", "small bare")
    ),
  ]
}
components.load = async ({ path }) => {
  const c = path.length === 2 && known({ Type: path[0], Id: path[1] })
  if (c) await loadRecent(c)
}
const facts = (rows) =>
  el(
    "dl",
    { class: "facts" },
    rows.map(([name, value]) => div("", el("dt", null, name), el("dd", null, value)))
  )
const references = (refs, none) =>
  refs.length
    ? el(
        "ul",
        { class: "references" },
        refs.map((r) =>
          el(
            "li",
            null,
            known(r)
              ? el("a", { class: "chip", href: detailsPath(r), title: typeName(r) }, nameOf(r))
              : span("chip missing", r.Id + " (not found)")
          )
        )
      )
    : none

// Logs

const LAST = 500
const levels = [
  ["SEVERE", "Errors"],
  ["WARNING", "Warnings"],
  ["INFO", "Info"],
  ["FINE", "All"],
]
const log = { level: "INFO", text: "", paused: false, list: null, query: null, error: null }
const expanded = new Set()

/** A key for each message that stays the same when newer ones arrive. */
function identify(list) {
  const seen = new Map()
  for (const m of [...list].reverse()) {
    const key = [m.Time, m.Type, m.Id, m.Message].join("|"),
      n = (seen.get(key) || 0) + 1
    seen.set(key, n)
    m.key = key + "|" + n
  }
  return list
}
export function logs({ path, rerender, reload }) {
  const selected = path.length === 2 ? path.join("/") : ""
  const text = log.text.trim().toLowerCase()
  const list = (log.list || []).filter(
    (m) => !text || [m.Message, m.Id, m.Type].some((s) => (s || "").toLowerCase().includes(text))
  )
  const options = [
    ["", "All components"],
    ...data.components.map((c) => [keyOf(c), nameOf(c) + " · " + typeName(c)]),
  ]
  if (selected && !options.some(([v]) => v === selected)) options.push([selected, path[1]])
  let body
  if (log.error) body = empty("alert", "The messages could not be loaded", log.error)
  else if (!log.list || log.query !== queryOf(path)) body = div("connecting", "Loading…")
  else if (!list.length)
    body = empty(
      "logs",
      "No messages",
      log.list.length ? "No message contains this text." : "Nothing was logged with this level yet."
    )
  else body = messageList(list, true)
  return [
    title("Logs", "Messages of all components, the newest first"),
    div(
      "filters",
      select("Component", options, selected, (v) => {
        const c = data.components.find((x) => keyOf(x) === v)
        location.replace(c ? "#logs/" + pathOf(c) : "#logs")
      }),
      choice("Minimum level", levels, log.level, (v) => {
        log.level = v
        return reload()
      }),
      search("Search in the messages", log.text, (v) => {
        log.text = v
        rerender()
      }),
      button(
        log.paused ? "Continue" : "Pause",
        () => {
          log.paused = !log.paused
          return log.paused ? rerender() : reload()
        },
        log.paused ? "play" : "pause",
        "toggle",
        { "aria-pressed": String(log.paused) }
      )
    ),
    el("section", { class: "card" }, body),
    log.list &&
      !log.error &&
      note(
        (text ? number(list.length) + " of " : "") +
          count(log.list.length, "message") +
          (log.list.length === LAST ? ", older ones are not shown" : "") +
          (log.paused ? ". Paused, new messages are not shown." : "")
      ),
  ]
}
const queryOf = (path) => JSON.stringify([log.level, ...path])
logs.load = async ({ path }) => {
  const query = queryOf(path)
  log.wanted = query // the answer to an older filter can come later
  if (log.paused && log.query === query) return
  try {
    const list = await messages({ type: path[1] && path[0], id: path[1], level: log.level, last: LAST })
    if (log.wanted === query) Object.assign(log, { list: identify(list), query, error: null })
  } catch (e) {
    if (e.code !== "QUERY") throw e
    if (log.wanted !== query) return
    Object.assign(log, { query, error: e.message })
  }
}
const tones = { SEVERE: "bad", WARNING: "warn", INFO: "info" }
function messageList(list, source) {
  if (!source) identify(list)
  const today = new Date(data.now).toDateString(),
    dated = list.some((m) => new Date(m.Time).toDateString() !== today)
  return el(
    "ol",
    { class: "messages" + (source ? "" : " single") + (dated ? " dated" : "") },
    list.map((m) => {
      const text = (m.Message || "").trimEnd(),
        long = text.length > 240 || text.includes("\n"),
        open = expanded.has(m.key)
      return el(
        "li",
        { key: m.key, class: tones[m.Level] || "" },
        time(m.Time, data.now),
        span("level", m.Level),
        source &&
          el(
            "a",
            { class: "text-link source", title: m.Type + "/" + m.Id, href: "#components/" + pathOf(m) },
            m.Id || m.Type
          ),
        div(
          "message-text",
          el("pre", { class: long && !open ? "clip" : "" }, text),
          long &&
            button(
              open ? "Show less" : "Show all",
              () => {
                if (!expanded.delete(m.key)) expanded.add(m.key)
                window.dispatchEvent(new Event("render"))
              },
              null,
              "inline",
              { "aria-expanded": String(open) }
            )
        )
      )
    })
  )
}

// System

export function system({ rerender }) {
  const g = data.gateway
  const resource = (name, label, options) =>
    lineChart({
      label,
      range: range(),
      series: [{ name, points: points(data.history, options.field) }],
      ...options,
    })
  return [
    title("System", "The process of the gateway", period(rerender)),
    div(
      "stats four",
      stat("Version", g.Version || "Unknown", "Automation Gateway", "server"),
      stat("Uptime", duration(g.UptimeSeconds * 1000), ["Since ", time(g.StartTime, data.now)], "clock"),
      stat(
        "CPU",
        g.CpuCores == null ? "—" : number(g.CpuCores) + (number(g.CpuCores) === "1" ? " core" : " cores"),
        "Busy, of " + number(g.Processors) + " available",
        "chip"
      ),
      stat(
        "Memory",
        bytes(g.HeapUsed),
        "Java heap, of " + bytes(g.HeapMax),
        "db",
        "",
        g.HeapMax > 0 && bar(g.HeapUsed / g.HeapMax)
      )
    ),
    div(
      "detail-grid",
      section("CPU", resource("Busy cores", "CPU usage", { field: "CpuCores" })),
      section("Memory", resource("Heap", "Used heap", { field: "HeapUsed", format: bytes, base: 1024 }))
    ),
    div(
      "detail-grid",
      section(
        "Environment",
        facts([
          ["Java", g.Java || "Unknown"],
          ["Operating system", g.Os || "Unknown"],
          ["Processors", number(g.Processors)],
          ["Threads", number(g.Threads)],
          ["Time of the gateway", [time(g.Time, data.now), " " + zone(data.now)]],
        ])
      ),
      section(
        "Endpoints for monitoring",
        el(
          "ul",
          { class: "endpoints" },
          [
            ["healthz", "Is the process alive?"],
            ["ready", "Are all drivers and loggers connected?"],
            ["metrics", "Metrics for Prometheus"],
          ].map(([path, text]) =>
            el(
              "li",
              null,
              el(
                "a",
                { class: "text-link", href: "../" + path, target: "_blank", rel: "noreferrer" },
                el("code", null, "/" + path),
                icon("external", 14)
              ),
              span("muted", text)
            )
          )
        )
      )
    ),
  ]
}
