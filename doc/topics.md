# Automation Gateway topics and payloads

A gateway topic identifies the driver and the address to monitor. Use the same subscription string in an MQTT client, a server's `Topics` or a logger's `Logging` list. The address belongs to the upstream system.

## Topic patterns

| Subscription example | Meaning |
| --- | --- |
| `opc/line1/node/ns=2;s=Tank.Level` | String NodeId in namespace 2 |
| `opc/line1/node/i=2258` | Numeric OPC UA NodeId |
| `opc/line1/node/2/Tank.Level` | Shorthand for the first example. Use the full NodeId for multi-digit namespaces. |
| `opc/line1/path/Objects/Tank/+` | Browse below Tank by name |
| `opc/line1/path/ns=2;s=Tank/#` | Recursively browse from a specified NodeId |
| `opc/line1/event/i=2253` | [Events and alarms](#events) of an OPC UA node, here of the server |
| `opc/line1/event/Objects/Tank` | The same with the path of the node, without wildcards |
| `plc/line1/node/holding-register:1:INT` | Single PLC4X address |
| `mqtt/plant/path/area/+/temperature` | Subscribe to an external MQTT filter through driver `plant` |

Protocol and selector keywords parse case-insensitively. Keep the driver ID and upstream name exact. Use letters, digits and underscores for IDs. PLC4X accepts `node` only. MQTT accepts `path` only. An OPC UA path needs a starting node and at least one following segment. The gateway path splitter treats `\/` as a literal slash in a name.

Use `+` for a single level and a terminal `#` for descendants. See [OPC UA wildcards](opcua.md#wildcards-in-paths) for the nodes that they deliver. Start with one leaf. A broad OPC UA filter can trigger many browse requests and monitored items. Quote topics in YAML and shell commands.

## MQTT subscription format and response

The selector defaults to JSON. `node:json` and `path:json` request the same format explicitly. `:pretty` also maps to JSON. Use `node:value` or `path:value` for a string representation without metadata.

The MQTT server sends driver updates on a **resolved** topic. For example, `opc/line1/node:value/2/Tank.Level` can produce `Opc/line1/Node/ns=2;s=Tank.Level`. The protocol and selector use enum capitalization and the format suffix disappears. A path uses the resolved browse path. Inspect the received topic before applying downstream case-sensitive filters.

JSON subscriptions return a data point with lowercase `topic` and `value` objects. This abbreviated example shows where to find the measurement.

```json
{
  "topic": {"systemName":"line1","topicNode":"ns=2;s=Tank.Level"},
  "value": {"value":42.5,"statusCode":"Good","sourceTime":"2026-01-01T12:00:00Z"}
}
```

Topic metadata also includes `topicName`, `systemType`, `topicType`, `topicPath`, `dataFormat` and `browsePath`. The value envelope includes `dataType`, `serverTime`, `sourceTimeMs` and `serverTimeMs`. Distinguish the source timestamp from the server timestamp when comparing delivery times.

## Arrays

Arrays of [OPC UA](opcua.md#arrays) and [PLC4X](plc4x.md) are JSON arrays, also nested ones for matrices.

| Output | Form |
| --- | --- |
| `:json` and the default | A real array in the value object, `{"value":[1,2,3],...}` |
| `:value` | Only the JSON text, `[1,2,3]` |
| [GraphQL](graphql.md) | The JSON text in the string field `Value` |
| [Publisher loggers](logging.md#mqtt-and-kafka-payload-formats) | An array in `Json` and `JsonSimple`, the JSON text in `Raw` and in `SparkplugB` |
| [Database loggers](databases.md#arrays) | The JSON text in the column or field for texts |

## Structures

[Structures](opcua.md#structures) of OPC UA are JSON objects with the names of their fields. They have the same form as arrays in all outputs: a real object with `:json`, for example `{"value":{"Low":0.5,"High":10.0},...}`, and the JSON text with `:value`, in GraphQL and in the databases. They can't be written yet.

## Events

`opc/<driver>/event/<node>` delivers the [events and alarms](opcua.md#events-and-alarms) of an OPC UA node. The address is a node ID, or a path that starts with `Root`, `Objects`, `Types` or `Views`. The value is one JSON object for each event, and it has the same form as a [structure](#structures) in all outputs. `event:json` and `event:value` work as for nodes.

An event is not a state, so some things are different:

- Every event is delivered, in the order of the server, also if it has the same content as the one before.
- New clients don't get the last event. Instead the driver asks the server for the current state of its alarms, see [Active alarms](opcua.md#active-alarms).
- Events can't be written. Alarms are acknowledged with [GraphQL](graphql.md#events-and-alarms).

## The first value of a subscription

The first client of a topic gets its value from the device, as soon as the driver delivers one. Further clients get the last value that the driver has received:

- **MQTT:** After the acknowledgement, with the retained flag set. Later values come without this flag. A client that subscribes again to the same topic gets the last value again. With MQTT 5 the client can turn this off with the option "Retain Handling".
- **GraphQL:** As the first message of the subscription.
- **Wildcards:** The last value of every topic that the driver has received a value for.
- **OPC UA and BACnet servers of the gateway:** They get the last value too, so their nodes and objects are not empty.
- **Loggers:** They don't get it, because they could write the same value twice.

[Events](#events) have no last value.

If a live value arrives while the client is subscribing, the client gets only the live value.

The driver keeps one value for each resolved topic, and forgets it when the last client has unsubscribed. So an MQTT filter such as `#` needs memory for every topic that the broker sends. The same address with another selector, for example `path:value` instead of `path`, is another topic with its own clients.

While the driver is not connected, new clients get the last value with its original times and the status `Uncertain_LastUsableValue`. Values that were not good before keep their status. Formats without a status, such as `:value`, don't show the difference. When the driver is connected again, the clients that got an uncertain value get it once more with its real status, unless a newer value came first. MQTT clients get it without the retained flag, and not with `:value`.

- **OPC UA:** If the server has kept the subscription, the last values stay valid. Otherwise the driver forgets them and gets all values again from the server.
- **MQTT:** The driver keeps the last values, and doesn't notice what changed in the meantime unless the broker sends it.
- **PLC4X:** The driver keeps the last values until it reads other ones.

An OPC UA server can report a bad status without a value, for example when its device has failed. The driver does not pass this on to clients that have subscribed already, but new clients get the last value with this status. PLC4X drivers only write to the log that an address can't be read anymore, new clients get the last value with its old status.

`LastValueEnabled: false` on the MQTT or GraphQL server turns this off for its clients, for example when they treat every message as a change.

## MQTT writes to a driver

Publishing to a driver topic requests a write. Use a single writable test address. With JSON send the inner value object, for example `{"value":42.5}`. With `:value` the driver receives a raw buffer. OPC UA drivers convert both to the [type of the node](opcua.md#writing-values). Nodes with an [array](opcua.md#arrays) take a JSON array, `{"value":[1,2,3]}` or with `:value` only `[1,2,3]`. Confirm the result by reading the source independently. MQTT delivery alone cannot confirm a device write. With QoS 1 or 2 the acknowledgement means that the gateway has accepted the message, also when the driver can not write the value.

A message that the gateway can not read, for example invalid JSON, is acknowledged too. It is not written, and the log shows the reason.

The external [MQTT driver](mqtt.md) and [publisher loggers](logging.md) have their own `Format` settings. A logger subscription must use the JSON topic format even when the outgoing message is raw.

## Other topics

A topic that doesn't match one of the driver patterns is passed on to all clients of the integrated MQTT servers that have subscribed to exactly this name, for example `plant/message`. Wildcards don't work for these topics, and messages are not retained. Topics that start with `$SYS/` are refused.

These topics are separate from the internal requests of the gateway. A topic such as `Opc/line1/Write` is an ordinary name without a special meaning.

Loggers publish their [metrics](logging.md#metrics-of-a-logger) on such a topic.
