// The pages to add and change a component. The form is made from the JSON schema of the configuration file.
import { el, div, span, icon, note, button, link, title, section, empty, choice, select, ask } from "./ui.js"
import * as api from "./api.js"
import { config, canConfigure, configOf, isPageServer, operate } from "./config.js"
import { data, keyOf, nameOf, typeName } from "./store.js"

const SECRET = "***" // the server shows this instead of a secret, and keeps the secret if it is sent back
/** The same names as in SecretFilter.kt. */
const SECRET_NAME =
  /password|passwd|pwd|passphrase|secret|token|(?:api|access|private|keystore)[-_.]?key|credential|jaas|user[-_.]?info/i
const MQTT_LOGGER = "MqttLogger"
const OLD_MQTT = "Mqtt"
const MQTT_CONNECTION = [
  "Host", "Port", "Ssl", "TrustAll", "Username", "Password", "ClientId", "CleanSession", "Topic", "Qos", "Retained",
  "MaxMessageSizeKb", "MaxInflightMessages", "AckTimeout", "ReconnectInterval",
]
const ADDRESSES = ["Id", "Host", "Url", "EndpointUrl", "Servers"] // without spaces at the start and the end
const groups = ["Driver", "Server", "Logger"]
const symbols = { Driver: "driver", Server: "server", Logger: "db" }

let description = null // { types, schema } of the server, the schema is null if this build has none
/**
 * The component that is edited. Both tabs show its `config`, so nothing that was typed gets lost by a refresh,
 * an error or a new login.
 */
let draft = null
let loadError = null

// Values and their paths, for example ["Topics", 0, "Topic"]

const copy = (value) => (value === undefined ? undefined : JSON.parse(JSON.stringify(value)))
const isObject = (value) => value !== null && typeof value === "object" && !Array.isArray(value)
const ordered = (key, value) =>
  isObject(value) ? Object.fromEntries(Object.entries(value).sort(([a], [b]) => (a < b ? -1 : 1))) : value
const same = (a, b) => JSON.stringify(a, ordered) === JSON.stringify(b, ordered)
const pretty = (value) => JSON.stringify(value, null, 2)
/** The same text as in the messages of the server. */
const textOf = (path) =>
  path.reduce((text, part) => (typeof part === "number" ? `${text}[${part}]` : text ? `${text}.${part}` : part), "")
const idOf = (path) => "setting-" + encodeURIComponent(textOf(path))
const valueAt = (root, path) => path.reduce((value, part) => value?.[part], root)
/** The value before the changes. Items of lists can move, so they have none. */
const before = (path) =>
  path.some((part) => typeof part === "number") ? undefined : valueAt(draft.original, path)
const get = (path) => valueAt(draft.config, path)

/** Changes a value, undefined removes it. Objects that get empty are removed too, except if they were empty before. */
function put(path, value) {
  // An entry of a list stays until its button removes it, or until the changes are applied
  if (value === undefined && typeof path.at(-1) === "number") value = ""
  const parents = [draft.config]
  for (const part of path.slice(0, -1)) {
    const parent = parents.at(-1)
    if (parent[part] === null || typeof parent[part] !== "object") parent[part] = {}
    parents.push(parent[part])
  }
  if (value !== undefined) {
    parents.at(-1)[path.at(-1)] = value
    return
  }
  delete parents.at(-1)[path.at(-1)]
  for (let i = path.length - 1; i > 0; i--) {
    const isItem = typeof path[i - 1] === "number"
    if (isItem || Object.keys(parents[i]).length || same(before(path.slice(0, i)), {})) break
    if (path[i - 1] === OLD_MQTT) break // the form would change while somebody types
    delete parents[i - 1][path[i - 1]]
  }
}

// Schema

function resolve(property) {
  if (property.anyOf) return resolve(property.anyOf[0])
  if (!property.$ref) return property
  const { $ref, ...rest } = property
  return { ...description.schema.definitions[$ref.split("/").pop()], ...rest }
}
const typeOf = (type) => description?.types.find((t) => t.type === type)
/** `value` is the configuration, for the settings that depend on it. */
function definitionOf(type, value = draft?.type === type ? draft.config : null) {
  const definition = description?.schema?.definitions[typeOf(type)?.definition]
  return definition && type === MQTT_LOGGER && isObject(value?.[OLD_MQTT]) ? withOldMqtt(definition) : definition
}
/** An MQTT logger can also have its connection in the object "Mqtt" of older versions. Then it ignores the other place. */
function withOldMqtt(definition) {
  const own = [],
    moved = []
  for (const entry of Object.entries(definition.properties))
    (MQTT_CONNECTION.includes(entry[0]) ? moved : own).push(entry)
  const connection = {
    type: "object",
    additionalProperties: false,
    "x-common": true,
    description: "Connection to the broker, in the form of older versions",
    properties: Object.fromEntries(moved),
  }
  const [id, ...others] = own
  return {
    ...definition,
    properties: Object.fromEntries([id, [OLD_MQTT, connection], ...others]),
    required: definition.required.filter((key) => !MQTT_CONNECTION.includes(key)),
  }
}
/** The settings of an object that the form shows. */
const propertiesOf = (definition, value) =>
  Object.entries(definition.properties || {})
    .map(([key, property]) => [key, resolve(property)])
    .filter(([key]) => key !== "Target" || draft.type === MQTT_LOGGER || value?.[key] !== undefined)

/** Calls the function for each value that has a description. */
function walk(definition, value, path, visit) {
  visit(definition, value, path)
  if (definition.type === "object" && isObject(value))
    for (const [key, property] of Object.entries(definition.properties || {}))
      if (value[key] !== undefined) walk(resolve(property), value[key], [...path, key], visit)
  if (definition.type === "array" && Array.isArray(value))
    value.forEach((item, i) => walk(resolve(definition.items), item, [...path, i], visit))
}

const isEmpty = (value) => value == null || value === ""
const isRequired = (definition, key) =>
  definition.required?.includes(key) && resolve(definition.properties[key]).default === undefined

function problemOf({ type, minimum, maximum, pattern }, value) {
  if (type === "integer" || type === "number") {
    if (typeof value !== "number") return type === "integer" ? "Enter a whole number" : "Enter a number"
    if (type === "integer" && !Number.isInteger(value)) return "Enter a whole number"
    if (value < minimum || value > maximum)
      return maximum == null ? `Enter at least ${minimum}` : `Enter a number from ${minimum} to ${maximum}`
  }
  if (type === "boolean" && typeof value !== "boolean") return "The value must be true or false"
  if (type === "string" && typeof value === "object") return "The value must be a text"
  // Only the Ids of the drivers have one
  if (pattern && !isEmpty(value) && !new RegExp(pattern).test(value))
    return "Use only letters, digits and _, and start with a letter"
  if (type === "array" && !Array.isArray(value)) return "The value must be a list"
  if (type === "object" && !isObject(value)) return "The value must be an object"
  return null
}
/** The mistakes that the page finds itself. What was there before is accepted, the gateway also runs with it. */
function mistakes() {
  const found = new Map(),
    definition = definitionOf(draft.type)
  if (!definition) return found
  walk(definition, draft.config, [], (definition, value, path) => {
    const problem = value !== null && !same(value, before(path)) && problemOf(definition, value)
    if (problem) found.set(textOf(path), problem)
    if (!draft.tried || !isObject(value)) return
    const old = path.length ? before(path) : draft.original
    for (const key of definition.required || [])
      if (isRequired(definition, key) && isEmpty(value[key]) && (draft.isNew || !old || !isEmpty(old[key])))
        found.set(textOf([...path, key]), "Enter a value")
  })
  return found
}
/** The settings of a new component are in the order of the form and not in the order of the input. */
function sorted(value, definition) {
  const keys = Object.keys(definition?.properties || {}).filter((key) => key in value)
  return Object.fromEntries([...new Set([...keys, ...Object.keys(value)])].map((key) => [key, value[key]]))
}
/** Removes rows that were added but not filled, and adds a setting whose button was not used. */
function tidy() {
  const definition = definitionOf(draft.type)
  if (!definition) return
  addOwnSetting()
  walk(definition, draft.config, [], ({ type }, value, path) => {
    if (type !== "array" || !Array.isArray(value) || same(value, before(path))) return
    const list = value.filter((item) => !isEmpty(item) && !(isObject(item) && !Object.keys(item).length))
    if (list.length !== value.length) setList(path, list)
  })
}

// State of the editor

const keyOfRoute = ({ id, path }) => [id, ...path].join("/")

export const hasChanges = () =>
  Boolean(draft && !draft.done && !draft.restart) &&
  (draft.busy ||
    Boolean(draft.textError || draft.own.name || draft.own.value) ||
    !same(draft.config, draft.original))

/** Asks if there are changes that would get lost. */
export const confirmLeave = () =>
  draft.busy
    ? ask({
        title: "The change is still running",
        text: "It goes on, but you will not see its result.",
        action: "Leave",
        cancel: "Stay",
      })
    : ask({
        title: "Discard your changes?",
        text: "The changes in the editor are not applied yet.",
        action: "Discard",
        cancel: "Keep editing",
        danger: true,
      })
export const closeEditor = () => (draft = null)
export const editorHash = () => draft.hash
export const isEditing = (route) => draft?.key === keyOfRoute(route)

function open(route, type, id, original, initial) {
  draft = {
    key: keyOfRoute(route),
    hash: "#" + [route.id, ...route.path.map(encodeURIComponent)].join("/"),
    user: api.user(),
    type,
    id, // undefined for a new one
    isNew: id === undefined,
    original,
    config: copy(initial),
    tab: definitionOf(type) ? "form" : "json",
    text: pretty(initial), // of the tab with the JSON text
    textError: null,
    more: false,
    tried: false, // then also missing values are shown
    errors: new Map(), // from the server, for a path
    error: null,
    own: { name: "", value: "", problem: null }, // a further setting that is not added yet
    busy: false,
    restart: null,
    done: false,
  }
}

/** What a new component starts with: the required settings that have a usual value. */
function initialOf(type) {
  const definition = definitionOf(type, null),
    result = {}
  for (const key of definition?.required || []) {
    const value = resolve(definition.properties[key]).default
    if (value !== undefined) result[key] = copy(value)
  }
  return result
}

async function loadDescription() {
  if (description) return
  try {
    description = await api.configSchema()
  } catch (e) {
    if (e.status !== 404) throw e
    const answer = await api.configure('{ __type(name: "ComponentType") { enumValues { name } } }')
    const types = answer.__type.enumValues.map(({ name }) => ({
      type: name,
      group: groups.find((g) => name.endsWith(g)),
    }))
    description = { types, schema: null }
  }
}
async function guarded(load) {
  try {
    await load()
    loadError = null
  } catch (e) {
    if (e.code === "AUTH") throw e
    loadError = e.message
  }
}
add.load = (context) =>
  canConfigure() &&
  guarded(async () => {
    await loadDescription()
    const [type] = context.path
    if (!typeOf(type) || (isEditing(context) && draft.user === api.user())) return
    const initial = initialOf(type)
    open(context, type, undefined, initial, initial)
  })
edit.load = (context) =>
  canConfigure() &&
  guarded(async () => {
    if (isEditing(context) && draft.user === api.user()) {
      if (draft.restart) follow(draft, context)
      return
    }
    await loadDescription()
    const [type, id] = context.path,
      original = await configOf(type, id)
    if (original) open(context, type, id, original, original)
    else throw Error("It is not in the configuration of the gateway anymore.")
  })

// Apply

/** Shows the message of the server at the setting that it is about. */
function place({ code, message }) {
  draft.error = message
  const path =
    message.match(/^Enter (.+) again, because/)?.[1] ??
    message.match(/^(\S+) has only the placeholder/)?.[1] ??
    message.match(/^(\S+) must /)?.[1] ??
    (/^Port \d+ is already used|Address already in use/.test(message) ? "Port" : code === 2 || /^The Id /.test(message) ? "Id" : null)
  if (path) draft.errors.set(path, message)
}
/** Goes to the first setting with an error. */
function showErrors(context) {
  const wrong = [...mistakes().keys(), ...draft.errors.keys()],
    definition = definitionOf(draft.type)
  if (definition)
    draft.more ||= propertiesOf(definition).some(
      ([key, property]) => !isCommon(definition, key, property) && wrong.some((path) => path.split(/[.[]/)[0] === key)
    )
  context.rerender()
  showSetting(document.querySelector('.setting-control [aria-invalid="true"]'))
}
/** Not behind the buttons at the bottom, where focus() alone can leave it. */
function showSetting(input) {
  input?.focus({ preventScroll: true })
  input?.closest(".setting").scrollIntoView({ block: "center" })
}

async function apply(context) {
  const d = draft
  if (d.busy) return
  if (d.textError) return document.getElementById("json-text")?.focus()
  if (ownProblem()) {
    addOwnSetting() // shows the problem
    d.tab = "form"
    d.more = true
    context.rerender()
    return showSetting(document.getElementById("own-name"))
  }
  tidy()
  if (d.tab === "json" && !same(JSON.parse(d.text), d.config)) d.text = pretty(d.config)
  d.tried = true
  d.error = null
  d.errors.clear()
  if (mistakes().size) return showErrors(context)
  const ofPage = !d.isNew && isPageServer({ Type: d.type, Id: d.id })
  if (ofPage && !(await confirmServer(d))) return
  if (draft !== d || d.busy) return
  d.busy = true
  context.rerender()
  try {
    if (!d.isNew && !(await isCurrent(d))) return
    if (ofPage) d.lastUpdate = (await lastUpdate())?.number
    const value = d.isNew ? sorted(d.config, definitionOf(d.type)) : d.config
    const result = await operate(d.isNew ? "create" : "update", d.type, { id: d.id, config: JSON.stringify(value) })
    if (!result.ok) {
      if (draft === d) place(result)
    } else if (result.restart) {
      d.restart = { tries: 0, running: false }
      follow(d, context)
    } else await finish(d, d.isNew ? result.id : d.id, context)
  } catch (e) {
    if (e.code === "AUTH") context.failed(e)
    else if (draft === d)
      d.error = e.code === "OFFLINE" ? "The gateway does not answer. Check later if it has the change." : e.message
  } finally {
    if (!d.restart && !d.done) d.busy = false
  }
  if (draft !== d || d.done) return
  if (d.error) showErrors(context)
  else context.rerender()
}
/** Somebody else can have changed the component in the meantime, and the update replaces everything. */
async function isCurrent(d) {
  const current = await configOf(d.type, d.id)
  if (!current || same(current, d.original)) return true // the update tells if it does not exist anymore
  return ask({
    title: "The component was changed in the meantime",
    text: "Somebody else has changed its configuration since you opened the editor. Your version replaces these changes.",
    action: "Replace them",
    danger: true,
  })
}
async function finish(d, id, context) {
  await context.refresh()
  d.done = true
  if (draft === d) location.replace("#components/" + encodeURIComponent(d.type) + "/" + encodeURIComponent(id))
}

// Changes of the server that provides this page

const ALL_ADDRESSES = ["0.0.0.0", "::", ""]
const isLocal = (host) => /^(localhost|127\..+|\[?::1]?)$/.test(host)
const hostOf = (config) => String(config.Host ?? "0.0.0.0").trim()
const portOf = (config) => String(config.Port ?? 4000)
const changed = (d, get) => get(d.config) !== get(d.original)
const pageRemains = (d) => d.config.DashboardEnabled !== false
/** The address of the page after the change, null if it is not known here, for example behind a proxy. */
function newAddress(d) {
  const url = new URL(location.href)
  url.hash = ""
  if (!changed(d, hostOf) && !changed(d, portOf)) return url.href
  if ((url.port || (url.protocol === "https:" ? "443" : "80")) !== portOf(d.original)) return null
  const host = hostOf(d.config)
  if (changed(d, hostOf) && !ALL_ADDRESSES.includes(host)) {
    if (isLocal(host) && !isLocal(url.hostname)) return null // it is another computer
    const name = host.includes(":") ? `[${host}]` : host
    try {
      url.host = new URL("http://" + name).host
    } catch {
      return null
    }
  }
  url.port = portOf(d.config)
  return url.href
}
const isMoved = (d) => newAddress(d) !== location.href.split("#")[0]
const listensOn = (d) => [
  "The server then only answers on the host ",
  el("code", null, hostOf(d.config)),
  " and the port ",
  el("code", null, portOf(d.config)),
  ". You can need another address for the page, or a change of your proxy.",
]

const confirmServer = (d) =>
  ask({
    title: "Change the server of this page?",
    text: [
      el("p", null, "This server provides the page that you see now. It starts again, and the page has no connection for a moment. Clients must connect again too."),
      isMoved(d) &&
        (newAddress(d)
          ? el("p", null, "Its address changes. The page is then at the new one: ", el("code", null, newAddress(d)))
          : el("p", null, listensOn(d))),
      !pageRemains(d) && el("p", null, el("strong", null, "DashboardEnabled is off. This page is not available anymore then.")),
      d.config.DashboardConfiguration !== true &&
        el("p", null, el("strong", null, "DashboardConfiguration is off. You can't change the configuration in this page anymore then.")),
      d.config.AuthEnabled === false &&
        el("p", null, el("strong", null, "AuthEnabled is off. Everybody who reaches the port can then read and write values, and the configuration can't be changed in this page anymore.")),
      el("p", null, "If the server can't start with the new configuration, the old one is used again."),
    ],
    action: "Apply and restart",
    danger: !pageRemains(d) || d.config.DashboardConfiguration !== true || d.config.AuthEnabled === false,
  })

/** The result of the last change of this server, which could not be in the answer. */
const lastUpdate = async () => (await api.configure("{ pageServerUpdate { number error } }")).pageServerUpdate
/** Waits until the server is back, and finds out which configuration it has. */
async function follow(d, context) {
  if (d.restart.running) return
  d.restart.running = true
  while (draft === d && d.restart.tries++ < 90) {
    await new Promise((resolve) => setTimeout(resolve, 1000))
    context.rerender()
    try {
      if ((await api.info()).configuration) {
        const update = await lastUpdate()
        if (update?.number === d.lastUpdate) continue // it still runs
        if (update?.error) {
          d.restart = null
          d.busy = false
          if (draft !== d) return
          place({ message: update.error })
          await context.refresh()
          return showErrors(context)
        }
      }
      d.done = true
      if (draft !== d) return
      location.replace("#components/" + encodeURIComponent(d.type) + "/" + encodeURIComponent(d.id))
      return location.reload() // the login and the functions of the page can be others now
    } catch (e) {
      // Without a fixed key for the tokens a new login is needed. Then it goes on, see edit.load
      if (e.code === "AUTH") {
        d.restart.running = false
        return context.failed(e, "The server has started again. Please sign in again.")
      }
    }
  }
  if (d.restart) d.restart.running = false
}
function restarting(d) {
  const late = d.restart.tries > 4,
    moved = late && isMoved(d) && pageRemains(d),
    address = newAddress(d)
  return el(
    "section",
    { class: "card" },
    div(
      "empty",
      icon(moved ? "external" : "clock", 28),
      el("strong", null, late && !pageRemains(d) ? "The page is turned off now" : "The server starts again"),
      note(
        late && !pageRemains(d)
          ? "The server does not offer this page anymore. Change the configuration file to turn it on again."
          : moved && !address
          ? listensOn(d)
          : moved
          ? "It has a new address. Open the page there. If it does not answer either, wait here. The old configuration is used again if the new one does not work."
          : "This page continues by itself when the server is back."
      ),
      moved && address && el("a", { class: "button primary", href: address }, address)
    )
  )
}

// Form

/** Everything that changes a setting goes through here. */
function change(path, value, context) {
  put(path, value)
  forgetErrors(textOf(path))
  context.rerender()
}
/** Removes the errors of the server that a change of the setting can have solved. */
function forgetErrors(path) {
  const { errors } = draft,
    size = errors.size
  if (same(draft.config, draft.original)) errors.clear()
  for (const [at, message] of [...errors])
    if (at === path || message.match(/ again, because (.+) has changed$/)?.[1] === path) errors.delete(at)
  if (errors.size < size) draft.error = null
}
/** Without entries the setting is removed, because an empty list is not always the same as the default. */
function setList(path, list) {
  put(path, list.length || same(before(path), []) ? list : undefined)
}
const isCommon = (definition, key, property) => property["x-common"] || definition.required?.includes(key)

/** An input for a single value. `label` is only needed if the page has no visible one. */
function control(property, path, context, errors, label) {
  const value = get(path),
    old = before(path),
    invalid = errors.get(textOf(path))
  const attrs = {
    id: idOf(path),
    "aria-label": label,
    "aria-invalid": invalid ? "true" : null,
    "aria-describedby": [idOf(path) + "-help", invalid && idOf(path) + "-error"].filter(Boolean).join(" "),
  }
  const byDefault = isEmpty(property.default) ? null : "Default: " + property.default
  const set = (v) => change(path, v, context)
  if (value !== null && typeof value === "object")
    return el("p", { class: "note", id: idOf(path) }, "This value can only be changed in the JSON tab.")
  if (property.type === "boolean") {
    const on = typeof value === "boolean" ? value : property.default === true
    return el(
      "button",
      {
        type: "button",
        role: "switch",
        class: "switch",
        ...attrs,
        "aria-checked": String(on),
        // Without a value before, the default needs none again
        onclick: () => set(old === undefined && !on === (property.default === true) ? undefined : !on),
      },
      span("knob"),
      span("", on ? "On" : "Off"),
      value === undefined && span("muted", "Default")
    )
  }
  if (property.enum) {
    const options = [
      ["", property.default === undefined ? "Not set" : `Default (${property.default})`],
      ...property.enum.map((v) => [String(v), String(v)]),
    ]
    if (!isEmpty(value) && !property.enum.some((v) => String(v) === String(value)))
      options.push([String(value), String(value)])
    const node = select(label, options, value == null ? "" : String(value), (v) =>
      set(v === "" ? undefined : property.enum.find((x) => String(x) === v) ?? v)
    )
    for (const [name, v] of Object.entries(attrs)) if (v != null) node.setAttribute(name, v)
    return node
  }
  if (property.format === "password") {
    const stored = old === SECRET
    const input = el("input", {
      type: "password",
      autocomplete: "new-password",
      placeholder:
        stored && value === SECRET
          ? "Stored, leave empty to keep"
          : stored && value === undefined
          ? "Removed"
          : byDefault,
      ...attrs,
      value: value === SECRET ? "" : value ?? "",
      oninput: (e) => set(e.target.value || (stored ? SECRET : old === "" ? "" : undefined)),
    })
    // The same elements for every value, otherwise the input loses the focus
    if (!stored) return input
    return div(
      "with-button",
      input,
      value === SECRET
        ? button("Remove", () => set(undefined), null, "small", { "aria-label": "Remove " + textOf(path) })
        : button("Keep", () => set(SECRET), null, "small", { "aria-label": "Keep " + textOf(path) })
    )
  }
  if (property["x-multiline"])
    return el("textarea", {
      spellcheck: "false",
      placeholder: byDefault,
      ...attrs,
      class: "code",
      rows: Math.min(14, Math.max(3, String(value ?? "").split("\n").length)),
      value: value ?? "",
      oninput: (e) => set(e.target.value || (old === "" ? "" : undefined)),
    })
  const isNumber = property.type === "integer" || property.type === "number"
  const number = (text) => (text.trim() !== "" && Number.isFinite(Number(text)) ? Number(text) : undefined)
  return el("input", {
    type: "text",
    inputmode: isNumber ? (property.type === "integer" ? "numeric" : "decimal") : null,
    autocomplete: "off",
    autocapitalize: "none",
    spellcheck: "false",
    placeholder: byDefault,
    readonly: !draft.isNew && path.length === 1 && path[0] === "Id",
    ...attrs,
    class: isNumber ? "short" : null,
    value: value ?? "",
    oninput: (e) => {
      const text = e.target.value,
        n = isNumber ? number(text) : undefined
      // A number that is not complete stays a text, otherwise "1." or "007" would change while it is typed.
      if (text === "") set(old === "" ? "" : undefined)
      else set(n !== undefined && String(n) === text ? n : text)
    },
    onchange: isNumber
      ? (e) => number(e.target.value) !== undefined && set(number(e.target.value))
      : ADDRESSES.includes(path.at(-1))
      ? (e) => e.target.value !== e.target.value.trim() && set(e.target.value.trim() || undefined)
      : null,
  })
}
const errorText = (path, errors) =>
  errors.has(textOf(path)) &&
  el("p", { class: "setting-error", id: idOf(path) + "-error" }, icon("alert", 14), span("", errors.get(textOf(path))))

/** One line of the form. */
function setting(key, property, path, required, context, errors) {
  const isList = property.type === "array",
    value = get(path)
  const items = isList && resolve(property.items)
  const help = [
    property.description,
    path.length === 1 && key === "Id" && (draft.isNew ? "It can't be changed later." : "It can't be changed here."),
    property.type === "string" && typeof value === "string" && value !== SECRET && value.includes(SECRET)
      ? `${SECRET} is a stored secret. To change the value, enter all of it again.`
      : null,
  ].filter(Boolean)
  return div(
    "setting" + (isList ? " list" : ""),
    div(
      "setting-text",
      el(
        isList ? "span" : "label",
        { class: "setting-name", for: isList ? null : idOf(path), id: isList ? idOf(path) + "-name" : null },
        key,
        required && span("required", "required")
      ),
      el("div", { class: "note", id: idOf(path) + "-help" }, help.map((text) => el("p", null, text))),
      items?.type === "object" &&
        el(
          "dl",
          { class: "note item-help" },
          propertiesOf(items)
            .filter(([, p]) => p.description)
            .map(([name, p]) => div("", el("dt", null, name), el("dd", null, p.description)))
        )
    ),
    div(
      "setting-control",
      isList ? listControl(key, property, items, path, context, errors) : control(property, path, context, errors),
      errorText(path, errors)
    )
  )
}
function focusOn(path, suffix = "") {
  document.getElementById(idOf(path) + suffix)?.focus()
}
function listControl(key, property, items, path, context, errors) {
  const value = get(path)
  if (value != null && !Array.isArray(value)) return note("This value can only be changed in the JSON tab.")
  const list = value || [],
    isText = items.type !== "object",
    fields = isText ? [] : propertiesOf(items, Object.assign({}, ...list)).map(([name]) => name)
  const field = (i) => (isText ? [...path, i] : [...path, i, fields[0]])
  const update = (next, focus) => {
    setList(path, next)
    // The places of the following items have changed
    for (const text of [...draft.errors.keys()]) if (text.startsWith(textOf(path) + "[")) draft.errors.delete(text)
    context.rerender()
    if (focus < next.length) focusOn(field(focus))
    else focusOn(path, "-add")
  }
  const remove = (i) =>
    button(null, () => update(list.filter((_, n) => n !== i), i), "remove", "icon bare", {
      title: "Remove",
      "aria-label": `Remove ${key} ${i + 1}`,
    })
  const word = isText ? "entry" : (items.title || "entry").replace(/^BacNet/, "").toLowerCase()
  return [
    list.length === 0 &&
      note(
        property.default?.length
          ? "Default: " + property.default.join(", ")
          : "No " + (word === "entry" ? "entries" : word + "s")
      ),
    list.length > 0 &&
      el(
        "ol",
        { class: "rows", "aria-labelledby": idOf(path) + "-name" },
        list.map((item, i) =>
          el(
            "li",
            { class: isText ? "row" : "row fields" + (fields.length > 1 ? " many" : "") },
            isText
              ? div(
                  "row-field",
                  control(items, [...path, i], context, errors, `${key} ${i + 1}`),
                  errorText([...path, i], errors)
                )
              : div(
                  "row-fields",
                  propertiesOf(items, item).map(([name, p]) => {
                    const at = [...path, i, name]
                    return div(
                      "row-field",
                      el(
                        p.type === "array" ? "span" : "label",
                        { class: "label", for: p.type === "array" ? null : idOf(at), id: idOf(at) + "-name" },
                        name,
                        isRequired(items, name) && span("required", "required")
                      ),
                      p.type === "array"
                        ? listControl(name, p, resolve(p.items), at, context, errors)
                        : control(p, at, context, errors),
                      errorText(at, errors)
                    )
                  })
                ),
            remove(i)
          )
        )
      ),
    button("Add " + word, () => update([...list, isText ? "" : {}], list.length), "add", "small", {
      id: idOf(path) + "-add",
      "aria-describedby": idOf(path) + "-name",
    }),
  ]
}

/** Settings in an object of their own, for example the login of an OPC UA server. */
function nested(key, definition, path, context, errors) {
  const value = get(path)
  if (value != null && !isObject(value))
    return div(
      "setting",
      div("setting-text", span("setting-name", key), note(definition.description)),
      div("setting-control", note("This value can only be changed in the JSON tab."), errorText(path, errors))
    )
  return el(
    "div",
    { class: "nested", role: "group", "aria-labelledby": idOf(path) + "-name" },
    div(
      "nested-head",
      div(
        "",
        el("h3", { id: idOf(path) + "-name" }, key),
        definition.description && note(definition.description)
      ),
      value &&
        button("Clear", () => change(path, undefined, context), null, "small bare", { "aria-label": "Clear " + key })
    ),
    settings(propertiesOf(definition, value), definition, path, context, errors),
    definition.additionalProperties === true && ownSettings(definition, value || {}, path, context)
  )
}
/** Settings with names that the schema does not know, for example those of a Kafka producer. */
function ownSettings(definition, value, path, context) {
  const isSecret = (name, v) => v === SECRET || SECRET_NAME.test(name)
  const names = Object.keys(value).filter((name) => !definition.properties?.[name])
  Object.assign(draft.own, { path, properties: definition.properties })
  const { problem } = draft.own
  const own = (name) => (e) => {
    draft.own[name] = e.target.value
    draft.own.problem = null
    context.rerender()
  }
  const submit = (e) => {
    if (e.key !== "Enter" || e.isComposing) return
    e.preventDefault()
    commit()
  }
  const commit = () => {
    addOwnSetting()
    context.rerender()
    document.getElementById("own-name")?.focus()
  }
  return [
    names.map((name) => {
      const at = [...path, name]
      return div(
        "setting",
        div("setting-text", el("label", { class: "setting-name", for: idOf(at) }, name)),
        div(
          "setting-control",
          div(
            "with-button",
            control({ type: "string", format: isSecret(name, before(at)) ? "password" : null }, at, context, draft.errors),
            before(at) !== SECRET &&
              button(null, () => change(at, undefined, context), "remove", "icon bare", {
                title: "Remove",
                "aria-label": "Remove " + name,
              })
          ),
          errorText(at, draft.errors)
        )
      )
    }),
    div(
      "setting",
      div("setting-text", span("setting-name", "Further setting"), note("Any other setting with its name and value")),
      div(
        "setting-control own",
        el("input", {
          id: "own-name",
          type: "text",
          placeholder: "Name",
          "aria-label": "Name of the further setting",
          "aria-invalid": problem ? "true" : null,
          "aria-describedby": problem ? "own-error" : null,
          autocomplete: "off",
          autocapitalize: "none",
          spellcheck: "false",
          value: draft.own.name,
          oninput: own("name"),
          onkeydown: submit,
        }),
        el("input", {
          type: isSecret(draft.own.name) ? "password" : "text",
          placeholder: "Value",
          "aria-label": "Value of the further setting",
          autocomplete: isSecret(draft.own.name) ? "new-password" : "off",
          autocapitalize: "none",
          spellcheck: "false",
          value: draft.own.value,
          oninput: own("value"),
          onkeydown: submit,
        }),
        button("Add", commit, "add", "small", { disabled: !draft.own.name.trim() }),
        problem && el("p", { class: "setting-error", id: "own-error" }, icon("alert", 14), span("", problem))
      )
    ),
  ]
}
/** Why the further setting can't be added, null if it can or if there is none. */
function ownProblem() {
  const { name, value, path } = draft.own,
    key = name.trim()
  if (!key) return value ? "Enter a name" : null
  return get([...path, key]) === undefined ? null : key + " is already set, change its value there"
}
function addOwnSetting() {
  const { name, value, path, properties } = draft.own,
    key = name.trim()
  draft.own.problem = ownProblem()
  if (draft.own.problem || !key) return
  put([...path, key], typed(value, properties?.[key]?.type))
  Object.assign(draft.own, { name: "", value: "" })
}
/** The text as a value of the type. It stays a text if this is not possible, then the setting shows the mistake. */
function typed(text, type) {
  const value = text.trim()
  if (type === "boolean" && ["true", "false"].includes(value)) return value === "true"
  if ((type === "integer" || type === "number") && value && Number.isFinite(Number(value))) return Number(value)
  return text
}

const settings = (list, definition, path, context, errors) =>
  list.map(([key, property]) =>
    property.type === "object"
      ? nested(key, property, [...path, key], context, errors)
      : setting(key, property, [...path, key], (!path.length || get(path)) && isRequired(definition, key), context, errors)
  )

/** Keys of the configuration that the form does not show. */
function unknownKeys(definition) {
  const found = []
  walk(definition, draft.config, [], ({ type, properties, additionalProperties }, value, path) => {
    if (type === "object" && isObject(value) && additionalProperties !== true)
      found.push(...Object.keys(value).filter((key) => !properties?.[key]).map((key) => textOf([...path, key])))
  })
  return found
}

function formTab(definition, context, errors) {
  const all = propertiesOf(definition),
    isFirst = ([key, property]) => isCommon(definition, key, property),
    further = all.filter((entry) => !isFirst(entry)),
    used = further.filter(([key]) => get([key]) !== undefined).length,
    unknown = unknownKeys(definition)
  return [
    div("settings", settings(all.filter(isFirst), definition, [], context, errors)),
    further.length > 0 && [
      el(
        "button",
        {
          type: "button",
          class: "more",
          "aria-expanded": String(draft.more),
          onclick: () => {
            draft.more = !draft.more
            context.rerender()
          },
        },
        icon(draft.more ? "down" : "next", 15),
        el("strong", null, "More settings"),
        span("muted", used ? `${used} of ${further.length} set` : "All have their default values")
      ),
      draft.more && div("settings", settings(further, definition, [], context, errors)),
    ],
    unknown.length > 0 &&
      div(
        "form-note",
        icon("alert", 15),
        note(
          "Not in this form: ",
          unknown.map((key, i) => [i > 0 && ", ", el("code", null, key)]),
          ". You can see and change this in the JSON tab."
        )
      ),
  ]
}

function jsonTab(context, errors) {
  const read = (text) => {
    draft.text = text
    try {
      const value = JSON.parse(text)
      if (!isObject(value)) throw Error("The text must be one object in curly brackets.")
      draft.config = value
      draft.textError = null
      forgetErrors(null)
    } catch (e) {
      draft.textError = e.message
    }
    context.rerender()
  }
  return div(
    "json",
    note(
      "The whole configuration of the component. Secrets are shown as ",
      el("code", null, SECRET),
      ", leave this text to keep them."
    ),
    el("textarea", {
      id: "json-text",
      class: "code",
      "aria-label": "Configuration as JSON",
      "aria-invalid": draft.textError ? "true" : null,
      "aria-describedby": draft.textError ? "json-error" : null,
      spellcheck: "false",
      autocapitalize: "none",
      rows: Math.min(32, Math.max(14, draft.text.split("\n").length + 1)),
      value: draft.text,
      oninput: (e) => read(e.target.value),
    }),
    draft.textError &&
      div(
        "json-error",
        el(
          "p",
          { class: "setting-error", id: "json-error", role: "alert" },
          icon("alert", 14),
          span("", "This is no valid JSON: " + draft.textError)
        ),
        button("Back to the last valid text", () => read(pretty(draft.config)), null, "small")
      ),
    !draft.textError &&
      [...errors].map(([path, text]) =>
        el("p", { class: "setting-error" }, icon("alert", 14), span("", el("strong", null, path), ": " + text))
      )
  )
}

function form(context) {
  const d = draft,
    definition = definitionOf(d.type),
    errors = new Map([...mistakes(), ...d.errors]),
    dirty = hasChanges()
  const show = (tab) => {
    if (tab === d.tab) return
    // The form can't show a text that is not valid, and it must not get lost.
    if (d.textError) return document.getElementById("json-text").focus()
    addOwnSetting()
    d.tab = tab
    d.text = pretty(d.config)
    context.rerender()
  }
  const component = data.components.find((c) => c.Type === d.type && c.Id === d.id)
  const disabled = d.config.Enabled === false || (d.config.Enabled === undefined && component?.Enabled === false)
  const info = d.busy
    ? d.isNew
      ? "The component is added and started."
      : "The component stops and starts with the new configuration."
    : d.textError
    ? "Correct the JSON text first."
    : errors.size && d.tried && !d.error
    ? "Please check: " + [...errors.keys()].join(", ")
    : disabled
    ? "The component is disabled and will not run."
    : d.isNew
    ? "The component starts at once."
    : dirty
    ? "The component starts again with the changes."
    : "No changes"
  return el(
    "form",
    {
      class: "card editor",
      novalidate: true,
      autocomplete: "off",
      "aria-busy": d.busy ? "true" : null,
      onsubmit: (e) => {
        e.preventDefault()
        apply(context)
      },
    },
    div(
      "section-head",
      el("h2", null, "Configuration"),
      definition
        ? choice(
            "View",
            [
              ["form", "Form"],
              ["json", "JSON"],
            ],
            d.tab,
            show
          )
        : span("muted", "JSON")
    ),
    el("div", { class: "editor-body", key: d.tab, inert: d.busy }, d.tab === "form" ? formTab(definition, context, errors) : jsonTab(context, errors)),
    div(
      "editor-foot",
      el("div", { class: "error-box", role: "alert" }, d.error),
      el("p", { class: "note", role: "status" }, info),
      div(
        "actions",
        link("Cancel", d.isNew ? "#add" : "#components/" + context.path.map(encodeURIComponent).join("/")),
        button(
          d.busy ? (d.isNew ? "Adding…" : "Applying…") : d.isNew ? "Add component" : "Apply changes",
          null,
          null,
          "primary",
          { type: "submit", disabled: d.busy || Boolean(d.textError) || (!d.isNew && !dirty) }
        )
      )
    )
  )
}

// Pages

const refused = (name) => [
  title(name),
  el(
    "section",
    { class: "card" },
    empty(
      "settings",
      "The configuration can't be changed here",
      config.available
        ? "Only users with the role admin can do this."
        : "The gateway allows it with DashboardConfiguration: true on its GraphQL server. See its log if this is set."
    )
  ),
]
const loading = (name, back) => [
  title(name, null, back),
  el(
    "section",
    { class: "card" },
    loadError ? empty("alert", "The configuration could not be loaded", loadError) : div("connecting", "Loading…")
  ),
]

export function edit(context) {
  const [type, id] = context.path
  const component = data.components.find((c) => keyOf(c) === type + "/" + id)
  const name = "Edit " + (component ? nameOf(component) : id || type || "component")
  if (!canConfigure()) return refused(name)
  if (!isEditing(context)) return loading(name)
  return [
    title(name, [typeName({ Type: type, Group: groups.find((g) => type.endsWith(g)) })]),
    draft.restart ? restarting(draft) : form(context),
  ]
}

export function add(context) {
  const [type] = context.path
  if (!canConfigure()) return refused("Add component")
  if (type && isEditing(context)) {
    return [
      title(
        "Add " + typeName({ Type: type, Group: typeOf(type).group }),
        definitionOf(type)?.description,
        link("Other type", "#add", null, "small")
      ),
      form(context),
    ]
  }
  if (!description || (type && typeOf(type))) return loading("Add component")
  return [
    title("Add component", "Select what the gateway should connect to or offer", link("All components", "#components", null, "small")),
    groups.map((group) => {
      const types = description.types.filter((t) => t.group === group)
      return (
        types.length > 0 &&
        section(
          group + "s",
          el(
            "ul",
            { class: "types" },
            types.map((t) =>
              el(
                "li",
                null,
                el(
                  "a",
                  { class: "type", href: "#add/" + encodeURIComponent(t.type) },
                  span("type-icon", icon(symbols[group], 18)),
                  span(
                    "type-text",
                    el("strong", null, typeName({ Type: t.type })),
                    span("muted", definitionOf(t.type)?.description)
                  ),
                  icon("next", 15)
                )
              )
            )
          ),
          note(purposes[group])
        )
      )
    }),
  ]
}
const purposes = {
  Driver: "Get values from devices and brokers",
  Server: "Offer the values to clients",
  Logger: "Write the values to databases and brokers",
}
