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

## MQTT writes to a driver

Publishing to a driver topic requests a write. Use a single writable test address. With JSON send the inner value object, for example `{"value":42.5}`. With `:value` the driver receives a raw buffer. OPC UA drivers convert both to the [type of the node](opcua.md#writing-values). Confirm the result by reading the source independently. MQTT delivery alone cannot confirm a device write. With QoS 1 or 2 the acknowledgement means that the gateway has accepted the message, also when the driver can not write the value.

A message that the gateway can not read, for example invalid JSON, is acknowledged too. It is not written, and the log shows the reason.

The external [MQTT driver](mqtt.md) and [publisher loggers](logging.md) have their own `Format` settings. A logger subscription must use the JSON topic format even when the outgoing message is raw.

## Other topics

A topic that doesn't match one of the driver patterns is passed on to all clients of the integrated MQTT servers that have subscribed to exactly this name, for example `plant/message`. Wildcards don't work for these topics, and messages are not retained. Topics that start with `$SYS/` are refused.

These topics are separate from the internal requests of the gateway. A topic such as `Opc/line1/Write` is an ordinary name without a special meaning.

Loggers publish their [metrics](logging.md#metrics-of-a-logger) on such a topic.
