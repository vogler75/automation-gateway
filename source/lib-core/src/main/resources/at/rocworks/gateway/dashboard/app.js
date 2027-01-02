// The frame of the page: login, navigation and the refresh of the data.
import { $, el, div, span, icon, button, note, fill, clock, duration, zone, count, openDialog } from "./ui.js"
import * as api from "./api.js"
import { data, load, forget, problems, typeName } from "./store.js"
import { overview, dataFlow, components, logs, system } from "./pages.js"
import { config, loadConfigState, saveNotice, forgetAction } from "./config.js"
import { add, edit, hasChanges, confirmLeave, closeEditor, editorHash, isEditing } from "./editor.js"

const POLL = 5000
const routes = {
  overview: { name: "Overview", icon: "grid", page: overview },
  flow: { name: "Data flow", icon: "flow", page: dataFlow },
  components: { name: "Components", icon: "driver", page: components },
  logs: { name: "Logs", icon: "logs", page: logs },
  system: { name: "System", icon: "settings", page: system },
  // Not in the navigation, they belong to the components
  add: { name: "Add", parent: "components", page: add },
  edit: { name: "Edit", parent: "components", page: edit },
}
const content = $("#content")
let running = false, // signed in, or no login needed
  live = true,
  problem = null, // error of the last request
  busy = false,
  shown = null // route that is on the screen

function route() {
  const [id, ...rest] = location.hash.slice(1).split("/")
  if (!Object.hasOwn(routes, id)) return { id: "overview", path: [] }
  try {
    return { id, path: rest.map(decodeURIComponent) }
  } catch {
    return { id, path: [] }
  }
}
const context = () => ({ ...route(), rerender: render, reload, refresh, failed })
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)

// Frame

function frame() {
  const { id, path } = route(),
    issues = problems().length
  const [tone, text, info] =
    problem?.code === "STARTING"
      ? ["warn", "Starting", "Please wait"]
      : problem
      ? ["bad", "Disconnected", "No answer from the gateway"]
      : issues
      ? ["warn", "Degraded", count(issues, "component needs", "components need") + " attention"]
      : ["good", "Healthy", count(data.components.length, "component")]
  fill(
    $("#health"),
    span(
      "health " + tone,
      icon(tone === "good" ? "check" : tone === "bad" ? "cross" : "alert", 18),
      el("strong", null, text)
    ),
    span("muted", info)
  )
  fill(
    $("#navigation"),
    Object.entries(routes)
      .filter(([, r]) => !r.parent)
      .map(([key, r]) =>
        el(
          "a",
          { href: "#" + key, "aria-current": key === (routes[id].parent || id) ? "page" : null },
          icon(r.icon, 19),
          span("", r.name)
        )
      )
  )
  const user = api.user(),
    version = data.gateway?.Version && "Version " + data.gateway.Version
  fill(
    $("#account"),
    user &&
      div(
        "identity",
        span("avatar", user.slice(0, 2).toUpperCase()),
        div("identity-text", el("strong", { title: user }, user), span("muted", version))
      ),
    user
      ? button(
          "Sign out",
          async () => {
            if (hasChanges() && !(await confirmLeave())) return
            closeEditor()
            api.signOut()
            login()
          },
          "signout",
          "small",
          { title: "Sign out" }
        )
      : span("muted", version)
  )
  const crumbs = crumbsOf(id, path)
  document.title = [...crumbs.map(([text]) => text).reverse(), "Automation Gateway"].join(" · ")
  fill(
    $("#breadcrumbs"),
    icon("server"),
    span("crumb-first", "Gateway"),
    crumbs.map(([text, href], i) => [
      icon("next", 13),
      i < crumbs.length - 1
        ? el("a", { class: "text-link", href, title: text }, text)
        : el("strong", { title: text }, text),
    ])
  )
  fill(
    $("#tools"),
    el(
      "button",
      {
        type: "button",
        class: "live" + (live && !problem ? " enabled" : ""),
        title: live ? "Stop the automatic refresh" : "Refresh automatically every 5 seconds",
        "aria-pressed": String(live),
        onclick: () => {
          live = !live
          frame()
          if (live) tick()
        },
      },
      span("dot"),
      live ? "Live" : "Paused"
    ),
    data.now > 0 &&
      el("span", { class: "clock", title: "Time of the last data, " + zone(data.now) }, clock(data.now)),
    button(null, () => tick(true), "refresh", "icon bare", {
      title: "Refresh now",
      "aria-label": "Refresh now",
    })
  )
  const old = data.gateway && problem
  fill(
    $("#notice"),
    old &&
      div(
        "notice",
        icon("alert"),
        div(
          "",
          el("strong", null, notice()),
          " The data on this page is from " + clock(data.now) + " and not up to date."
        )
      ),
    saveNotice(context())
  )
  document.body.classList.toggle("stale", Boolean(old))
  document.body.classList.toggle("still", Boolean(old) || !live)
}
/** Names and links of the current page and of those above it. */
function crumbsOf(id, path) {
  const { name, parent } = routes[id]
  const result = [[name, "#" + id]]
  if (parent) result.unshift([routes[parent].name, "#" + parent])
  if (id === "components" && path.length === 2) result.push([path[1] || path[0]])
  if (id === "edit" && path.length === 2)
    result.splice(1, 0, [path[1] || path[0], "#components/" + path.map(encodeURIComponent).join("/")])
  if (id === "add" && path[0]) result.push([typeName({ Type: path[0] })])
  return result
}
const notice = () =>
  problem.code === "STARTING"
    ? "The gateway is starting."
    : problem.code === "OFFLINE"
    ? "No connection to the gateway for " + duration(Date.now() - problem.since) + "."
    : problem.message

// Pages

let listPosition = 0 // of the list of components
function render() {
  if (!running) return
  const now = route(),
    changed = !same(now, shown)
  document.body.classList.remove("signed-out")
  frame()
  // The filters of the logs are part of the address, so their page stays the same.
  const root = el("div", { class: "page", key: now.id === "logs" ? now.id : JSON.stringify(now) })
  try {
    root.append(...(data.gateway ? routes[now.id].page(context()).flat().filter(Boolean) : [waiting()]))
  } catch (e) {
    // A wrong answer must not stop the refresh.
    console.error(e)
    root.append(el("section", { class: "card" }, message("alert", "This page can not be shown", e.message)))
  }
  if (changed && shown?.id === "components" && !shown.path.length) listPosition = scrollY
  fill(content, root)
  if (changed) {
    // The list of components continues where it was left.
    const back = shown && now.id === "components" && !now.path.length && shown.id === "components"
    if (shown) scrollTo(0, back ? listPosition : 0)
    if (shown && [document.body, content, null].includes(document.activeElement)) {
      const row =
        back &&
        [...content.querySelectorAll(".row-link")].find((a) =>
          a.hash.endsWith(shown.path.map(encodeURIComponent).join("/"))
        )
      ;(row || content).focus({ preventScroll: true })
    }
    shown = now
  }
}
const message = (symbol, text, sub, action) =>
  div("empty", icon(symbol, 28), el("strong", null, text), note(sub), action)
/** Shown as long as there is no data at all. */
function waiting() {
  if (!problem) return div("connecting", "Connecting to the gateway…")
  const retry = button("Try again", () => tick(true), "refresh")
  return el(
    "section",
    { class: "card" },
    problem.code === "STARTING"
      ? message(
          "clock",
          "The gateway is starting",
          "It waits for the drivers of its GraphQL schemas. This page continues by itself when they are connected. If it takes long, check the log of the gateway."
        )
      : problem.code === "OFFLINE"
      ? message("alert", "The gateway does not answer", "This page tries it again every few seconds.", retry)
      : message("alert", "The data could not be loaded", problem.message, retry)
  )
}

// Data

async function loadPage() {
  await loadConfigState()
  await routes[route().id].page.load?.(context())
}
function failed(e, text = e.message) {
  if (e.code === "AUTH") return login(text)
  if (!e.code) console.error(e)
  e.since = problem?.since ?? Date.now()
  problem = e
}
/** Loads everything and shows it. */
async function tick(manual = false) {
  if (!running || busy || (!manual && ((!live && data.gateway) || document.hidden))) return
  busy = true
  try {
    await load()
    // After a restart the gateway can have another configuration.
    if (problem) config.available = (await api.info()).configuration === true
    problem = null
    await loadPage()
  } catch (e) {
    failed(e)
  } finally {
    busy = false
  }
  render()
}
/** Loads everything after a change, also if older data is just on its way. */
async function refresh() {
  while (busy) await new Promise((resolve) => setTimeout(resolve, 50))
  await tick(true)
}
/** Loads only what the current page needs in addition, after a change of its filters. */
async function reload() {
  render()
  if (!data.gateway) return
  // Also finds out if the gateway is back, and no poll does this while the page is paused.
  if (problem) return tick(true)
  try {
    await loadPage()
  } catch (e) {
    failed(e)
  }
  render()
}

// Login

function login(text = "") {
  running = false
  problem = null
  shown = null
  forget()
  openDialog()?.close()
  document.body.classList.add("signed-out")
  document.body.classList.remove("stale", "still")
  document.title = "Sign in · Automation Gateway"
  const name = el("input", {
    type: "text",
    name: "username",
    autocomplete: "username",
    required: true,
    autocapitalize: "none",
    spellcheck: "false",
  })
  const password = el("input", {
    type: "password",
    name: "password",
    autocomplete: "current-password",
    required: true,
  })
  const submit = button("Sign in", null, "signin", "primary", { type: "submit" })
  const alert = el("div", { class: "error-box", role: "alert" }, text)
  const field = (label, input) => el("label", { class: "field" }, span("label", label), input)
  const form = el(
    "form",
    {
      class: "login card",
      onsubmit: async (event) => {
        event.preventDefault()
        if (submit.disabled) return
        submit.disabled = true
        alert.textContent = ""
        try {
          await api.signIn(name.value.trim(), password.value)
          start()
        } catch (e) {
          alert.textContent = e.message
          password.value = ""
          password.focus()
        } finally {
          submit.disabled = false
        }
      },
    },
    div(
      "brand",
      el("img", { src: "logo.svg", width: 40, height: 40, alt: "" }),
      span("", "Automation Gateway")
    ),
    div("", el("h1", null, "Sign in"), note(location.host)),
    field("User name", name),
    field("Password", password),
    alert,
    submit
  )
  content.replaceChildren(form)
  name.focus()
}
function start() {
  running = true
  content.replaceChildren()
  render()
  tick(true)
}
async function boot() {
  try {
    const info = await api.info()
    config.available = info.configuration === true
    if (info.authEnabled !== false && !api.user()) login()
    else start()
  } catch (e) {
    content.replaceChildren(
      message("alert", "The gateway does not answer", "This page tries it again every few seconds.")
    )
    setTimeout(boot, POLL)
  }
}

// The address of the link would be taken for a page.
$(".skip").addEventListener("click", (e) => {
  e.preventDefault()
  content.focus()
})
// The page sets the position itself, the browser would do it at another time.
history.scrollRestoration = "manual"
addEventListener("hashchange", async () => {
  forgetAction()
  if (isEditing(route())) return reload()
  if (running && hasChanges()) {
    const target = location.hash
    history.replaceState(null, "", editorHash())
    if (openDialog() || !(await confirmLeave())) return
    closeEditor()
    location.hash = target
    return
  }
  // Without a login the changes wait for the next one.
  if (running) closeEditor()
  return reload()
})
addEventListener("beforeunload", (e) => hasChanges() && e.preventDefault())
addEventListener("render", render)
document.addEventListener("visibilitychange", () => tick())
addEventListener("online", () => tick())
setInterval(tick, POLL)
// Keeps the session also while the page is paused or hidden.
setInterval(async () => {
  if (!running) return
  try {
    await api.renew()
  } catch (e) {
    failed(e)
  }
}, 30000)
boot()
