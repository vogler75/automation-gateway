// The last known state of the gateway, and what the pages derive from it.
import { query } from "./api.js"

const HOUR = 3600000
const QUERY = `query Dashboard($minutes: Int) {
  Gateway { Version StartTime Time UptimeSeconds Java Os Processors CpuCores HeapUsed HeapMax Threads }
  Components {
    Group Type Id Enabled State Since LastError LastErrorTime Endpoint Sources { Type Id }
    ValuesIn ValuesOut ValuesLost WriteFailures SubscriptionFailures SubscribedTopics
    QueueSize QueueCapacity QueueUnit
  }
  ComponentHistory(Minutes: $minutes) { Type Id Samples { Time InRate OutRate Lost QueueSize } }
  GatewayHistory(Minutes: $minutes) { Time CpuCores HeapUsed InRate OutRate Lost }
}`
const MESSAGES = `query Messages($type: String, $id: ID, $level: String, $last: Int) {
  Messages(Type: $type, Id: $id, Level: $level, Last: $last) { Time Level Type Id Message }
}`

export const data = {
  gateway: null,
  components: [],
  history: [], // samples of the gateway in the last hour
  now: 0, // time of the gateway at the last answer
  received: 0, // the same moment with the clock of the browser
}
let samples = new Map()

export const keyOf = (c) => c.Type + "/" + c.Id
export const pathOf = (c) => encodeURIComponent(c.Type) + "/" + encodeURIComponent(c.Id)
export const samplesOf = (c) => samples.get(keyOf(c)) || []

/** Replaces the newest samples with the fresh ones and removes those that are older than an hour. */
function merge(old, fresh, now) {
  const added = (fresh || []).map((s) => ({ ...s, t: Date.parse(s.Time) })),
    first = added[0]?.t ?? Infinity
  return [...old.filter((s) => s.t < first), ...added].filter((s) => s.t > now - HOUR)
}

/** The first call loads the whole hour, the next ones only what is missing. */
export async function load() {
  const last = data.history.at(-1)?.t
  const minutes = last == null ? 60 : Math.min(60, Math.ceil((Date.now() - data.received) / 60000) + 1)
  const answer = await query(QUERY, { minutes }, minutes > 10 ? 60000 : undefined)
  const restarted = data.gateway && data.gateway.StartTime !== answer.Gateway.StartTime
  const now = Date.parse(answer.Gateway.Time)
  data.gateway = answer.Gateway
  data.now = now
  data.received = Date.now()
  data.components = answer.Components || []
  data.history = merge(restarted ? [] : data.history, answer.GatewayHistory, now)
  const before = restarted ? new Map() : samples
  samples = new Map(
    (answer.ComponentHistory || []).map((c) => [keyOf(c), merge(before.get(keyOf(c)) || [], c.Samples, now)])
  )
  for (const c of data.components) describe(c)
}
export function forget() {
  Object.assign(data, { gateway: null, components: [], history: [], now: 0, received: 0 })
  samples = new Map()
}

/** Adds the current rates, the values that were lost in the last hour and the state to show. */
function describe(c) {
  const list = samplesOf(c),
    last = list.at(-1),
    fresh = last && data.now - last.t < 20000 ? last : null
  c.inRate = fresh?.InRate ?? null
  c.outRate = fresh?.OutRate ?? null
  c.lost = sum(list)
  c.lostAt = list.findLast((s) => s.Lost > 0)?.t
  c.queue = c.QueueCapacity > 0 && c.QueueSize != null ? c.QueueSize / c.QueueCapacity : null
  c.up = c.State === "Connected" || c.State === "Running"
  c.down = c.State === "Failed" || (c.State === "Disconnected" && c.Enabled !== false)
  c.tone = c.down ? "bad" : !c.up ? "idle" : c.lost > 0 || c.queue >= 0.8 ? "warn" : "good"
}
export const sum = (list) => list.reduce((total, s) => total + (s.Lost || 0), 0)

/** Values per second that describe the component best: what a driver receives, what a logger writes. */
export const throughput = (c) => (c.Group === "Driver" ? c.inRate : c.outRate)
export const group = (name) => data.components.filter((c) => c.Group === name)
export const problems = () => data.components.filter((c) => c.tone === "bad" || c.tone === "warn")
export const known = (ref) => data.components.find((c) => keyOf(c) === keyOf(ref))

/** Drivers of a logger or server, or the loggers and servers that use a driver. */
export function related(c) {
  if (c.Group === "Driver")
    return data.components.filter(
      (x) => x.Group !== "Driver" && (x.Sources || []).some((s) => keyOf(s) === keyOf(c))
    )
  return (c.Sources || []).map(known).filter(Boolean)
}
/** Servers without a list of sources serve the topics of all drivers when a client asks for them. */
export const onDemand = (c) => c.Group === "Server" && c.Sources == null

/** The ID is the name of a component, but it can be empty. */
export const nameOf = (c) => c.Id || c.Type

const names = {
  OpcUa: "OPC UA",
  Mqtt: "MQTT",
  Plc4x: "PLC4X",
  BacNet: "BACnet",
  InfluxDB: "InfluxDB",
  QuestDB: "QuestDB",
  IoTDB: "IoTDB",
  Jdbc: "JDBC",
  Neo4j: "Neo4j",
  OpenSearch: "OpenSearch",
}
const kind = (type) => type.replace(/(Driver|Server|Logger)(V\d)?$/, "")
/** "OpcUaDriver" gives "OPC UA driver". */
export const typeName = (c) =>
  (names[kind(c.Type)] || kind(c.Type)) + (c.Group ? " " + c.Group.toLowerCase() : "")
export const stateName = (c) => (c.State === "Stopped" && c.Enabled === false ? "Disabled" : c.State)

export const messages = async (variables) => (await query(MESSAGES, variables)).Messages || []
