// Changes of the configuration: what is possible, the operations, and the note about changes that are not saved.
import { el, div, icon, button, ask } from "./ui.js"
import * as api from "./api.js"
import { data, keyOf, nameOf, pathOf, related, typeName } from "./store.js"

// An operation usually takes up to 30 s, a failed update also starts the old configuration again.
const TIMEOUT = 120000
const RESULT = "{ ok code message id restart }"

export const config = {
  available: false, // the server has the function
  unsaved: false,
  pageServer: null, // Id of the GraphQL server of this page
  saving: false,
  result: null, // { ok, message } of the last time the file was written
}
let explained = false

export const canConfigure = () => config.available && api.isAdmin()
export const isPageServer = (c) => c.Type === "GraphQLServer" && c.Id === config.pageServer

export async function loadConfigState() {
  if (!canConfigure()) return
  try {
    const answer = await api.configure("{ hasUnsavedChanges pageServer }")
    config.unsaved = answer.hasUnsavedChanges
    config.pageServer = answer.pageServer
  } catch (e) {
    if (e.code === "AUTH") throw e // everything else must not hide the data of the other queries
  }
}

/** Runs one of the operations. The result is { ok, code, message, id, restart }. */
export async function operate(name, type, { id, config } = {}) {
  const parts = [
    ["type", "ComponentType!", type],
    ["id", "ID!", id],
    ["config", "String!", config],
  ].filter(([, , value]) => value != null)
  const text = `mutation(${parts.map(([n, t]) => `$${n}: ${t}`).join()}) {
    result: ${name}Component(${parts.map(([n]) => `${n}: $${n}`).join()}) ${RESULT}
  }`
  const variables = Object.fromEntries(parts.map(([n, , value]) => [n, value]))
  return (await api.configure(text, variables, TIMEOUT)).result
}

/** The configuration of a component as an object, null if it does not exist. */
export async function configOf(type, id) {
  const answer = await api.configure(
    "query($type: ComponentType, $id: ID) { getComponents(type: $type, id: $id) { config } }",
    { type, id }
  )
  return answer.getComponents.length ? JSON.parse(answer.getComponents[0].config) : null
}

// Save to file

async function save({ rerender, refresh, failed }) {
  if (!explained) {
    const confirmed = await ask({
      title: "Save to the configuration file",
      text: [
        el("p", null, "The gateway replaces the file that it has loaded at its start."),
        el(
          "ul",
          null,
          el("li", null, "Comments in a YAML file get lost."),
          el(
            "li",
            null,
            "The previous file is kept with the ending ",
            el("code", null, ".bak"),
            ". It still has the comments, until you save again."
          ),
          el("li", null, "Changes that somebody made in the file since the start are only in the previous file.")
        ),
      ],
      action: "Save to file",
    })
    if (!confirmed) return
  }
  config.saving = true
  config.result = null
  rerender()
  try {
    const { result } = await api.configure(`mutation { result: writeConfigurationToFile ${RESULT} }`, {}, TIMEOUT)
    config.result = result
    explained ||= result.ok
  } catch (e) {
    if (e.code === "AUTH") failed(e)
    else config.result = { ok: false, message: e.message }
  } finally {
    config.saving = false
  }
  await refresh()
}

/** The notes at the top of all pages. */
export function saveNotice(context) {
  if (!canConfigure()) return []
  const { result } = config
  return [
    (config.unsaved || config.saving) &&
      div(
        "notice unsaved",
        icon("alert"),
        div("notice-text", el("strong", null, "Changes are not saved."), " They are lost at the next start of the gateway."),
        button(config.saving ? "Saving…" : "Save to file", () => save(context), "save", "small", {
          disabled: config.saving,
        })
      ),
    result &&
      (result.ok ? !config.unsaved : true) &&
      div(
        "notice " + (result.ok ? "saved" : "failed"),
        icon(result.ok ? "check" : "alert"),
        div("notice-text", result.message),
        button(
          "Close",
          () => {
            config.result = null
            context.rerender()
          },
          null,
          "small bare"
        )
      ),
  ]
}

// Buttons of a component

const action = { key: null, busy: null, error: null }

async function run(c, name, { refresh, rerender, failed }) {
  Object.assign(action, { key: keyOf(c), busy: name, error: null })
  rerender()
  let ok = false
  try {
    const result = await operate(name, c.Type, { id: c.Id })
    ok = result.ok
    if (!ok) action.error = result.message
  } catch (e) {
    if (e.code === "AUTH") failed(e)
    else action.error = e.message
  }
  if (ok && name === "delete") {
    data.components = data.components.filter((x) => keyOf(x) !== keyOf(c))
    if (location.hash === "#components/" + pathOf(c)) location.replace("#components")
  }
  await refresh()
  action.busy = null
  rerender()
}

async function remove(c, context) {
  const users = c.Group === "Driver" ? related(c) : []
  const confirmed = await ask({
    title: "Delete " + nameOf(c) + "?",
    text: [
      el(
        "p",
        null,
        "The " + typeName(c) + " ",
        el("strong", null, nameOf(c)),
        " is stopped and removed from the configuration."
      ),
      users.length > 0 && [
        el("p", null, "These components get no more values from it. Its topics stay in their configuration:"),
        el(
          "ul",
          null,
          users.map((x) => el("li", null, el("strong", null, nameOf(x)), ", " + typeName(x)))
        ),
      ],
      el(
        "p",
        null,
        c.Group === "Driver"
          ? "Clients of the servers also get no more values from it."
          : c.Group === "Server"
          ? "All its clients lose their connection."
          : "Values are not written there anymore. Values that are still in its queue can get lost."
      ),
    ],
    action: "Delete",
    danger: true,
  })
  if (confirmed) await run(c, "delete", context)
}

export function componentActions(c, context) {
  if (!canConfigure()) return []
  const mine = action.key === keyOf(c) ? action.busy : null,
    busy = Boolean(action.busy)
  const fixed = isPageServer(c) ? "This server provides the page, so it can't be disabled or deleted here" : null
  const off = c.Enabled === false
  return [
    el("a", { class: "button small", href: "#edit/" + pathOf(c) }, icon("edit", 15), "Edit"),
    button(
      mine === "disable" ? "Disabling…" : mine === "enable" ? "Enabling…" : off ? "Enable" : "Disable",
      () => run(c, off ? "enable" : "disable", context),
      off ? "play" : "pause",
      "small",
      { disabled: busy || Boolean(fixed), title: fixed }
    ),
    button(mine === "delete" ? "Deleting…" : "Delete", () => remove(c, context), "remove", "small remove", {
      disabled: busy || Boolean(fixed),
      title: fixed,
    }),
  ]
}
export const actionError = (c) =>
  action.key === keyOf(c) &&
  action.error &&
  div(
    "message-box bad",
    icon("alert", 18),
    div("", el("strong", null, "The component could not be changed"), el("p", { class: "error-text" }, action.error))
  )
/** An error is only shown until the user goes to another page. */
export const forgetAction = () => {
  if (!action.busy) action.error = null
}
