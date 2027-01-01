# OPC UA connections in Automation Gateway

## Connect an OPC UA client driver

Use `Drivers.OpcUa` to connect to an upstream OPC UA server. The following example subscribes to the server's current time on startup.

```yaml
Drivers:
  OpcUa:
    - Id: line1
      EndpointUrl: "opc.tcp://ua.example.org:4840/server"
      SecurityPolicy: Basic256Sha256
      SubscribeOnStartup: ["node/i=2258"]
      SubscriptionSamplingInterval: 1000.0
      MonitoringParameters:
        SamplingInterval: 500.0
        BufferSize: 10
        DiscardOldest: true
        DataChangeTrigger: StatusValue
```

Choose a policy offered by the endpoint. `SecurityPolicy` takes precedence over `SecurityPolicyUri`. Omit `UsernameProvider` for anonymous access or provide an object with `Username` and `Password`. Protect the file and give the account only required permissions. The gateway creates key material under `security`. Configure trust on the upstream server and preserve that directory across restarts.

Set `UpdateEndpointUrl: true` if discovery returns an unreachable advertised address and the configured URL identifies the correct reachable host. It is a Boolean. Include an explicit port in the configured URL when using this option. Check DNS, port mapping and certificate names as well.

## OPC UA sampling, queues and timeouts

| Driver setting | Default | Purpose |
| --- | --- | --- |
| `ConnectTimeout`, `RequestTimeout` | 5000 ms each | Connection and service request limits |
| `KeepAliveFailuresAllowed` | 0 | Failure allowance for keep-alive checks |
| `SubscriptionSamplingInterval` | 0.0 ms | Requested subscription interval |
| `MonitoringParameters.SamplingInterval` | 0.0 ms | Requested per-item sampling interval |
| `MonitoringParameters.BufferSize`, `DiscardOldest` | 100, false | Monitored-item queue and overflow preference |
| `MonitoringParameters.DataChangeTrigger` | `StatusValueTimestamp` | Also accepts `Status` or `StatusValue` |
| `AddressCache.MaximumSize`, `ExpireAfterSeconds` | 1000, 60 | Resolved path cache limits |
| `BrowseProperties` | false | Wildcards in paths also deliver properties, see [below](#wildcards-in-paths) |
| `WriteParameters.QueueSize`, `BlockSize`, `WithTime` | 1000, 100, false | Pending writes, batch size and timestamp handling |

The server can revise requested intervals. If a constant value is reported frequently, check whether source timestamps change and consider `StatusValue`. Use decimal numbers for interval fields. Set `WriteSchemaToFile` only when you need browse output for diagnosis.

## Browse or subscribe by NodeId

Use `opc/line1/node/i=2258` to bypass path resolution. For paths, `Objects`, `Types` and `Views` map to `i=85`, `i=86` and `i=87`. Match browse names exactly. For example, `opc/line1/path/Objects/Line1/+/Speed` matches Speed below each machine. Use [GraphQL browsing](graphql.md) to check names and NodeIds.

### Wildcards in paths

Only variables are delivered. A path that ends at an object has no value. In this example `Temperature` is a variable with the property `EURange`, and `Motor` is an object with the variable `Speed`. Both are below `Objects/Tank`.

| Path | Delivered |
| --- | --- |
| `Objects/Tank/+` | `Temperature` |
| `Objects/Tank/#` | `Temperature`, `Motor/Speed` |
| `Objects/Tank/+/Speed` | `Motor/Speed` |
| `Objects/Tank/+/EURange` | `Temperature/EURange` |
| `Objects/Tank/Temperature` | `Temperature` |
| `Objects/Tank/Motor` | Nothing |

- **`+`** matches exactly one level, also in the middle of a path.
- **`#`** delivers all variables below, including variables that have children and the children themselves. For an array or a structure whose elements are nodes of their own, these are the whole value and each element. Use `#` only at the end, everything after it is ignored.
- **Properties**, such as `EURange` or `EngineeringUnits`, are left out by `+` and `#`. A property that is addressed by its name always works. Set `BrowseProperties: true` on the driver if wildcards should deliver properties too.
- **Several paths to a node:** A node is delivered under each of its names. Loops in the references are not followed. The number of additional names in one browse is limited to 100,000, or to 10 times the number of different nodes if that is more. Further names are left out, and the driver logs a warning with their number. Every node keeps at least one name.

## Writing values

The driver reads the data type of the node and converts every value to it. This applies to MQTT, GraphQL, the OPC UA server and BACnet. A value that doesn't fit is not written. The log then shows the node, the value, the type and the reason, and GraphQL returns them too.

| Type of the node | Accepted values |
| --- | --- |
| `Boolean` | `true`, `false` and numbers, where 0 is `false` |
| Integers, signed and unsigned | Whole numbers in the range of the type. `3.0` is accepted, `3.7` is an error. |
| `Float`, `Double` | Numbers, `NaN`, `Infinity` |
| `String`, `LocalizedText` | Any text, also an empty one. Numbers and Booleans in JSON are written as text. |
| `DateTime` | ISO 8601 with time zone, for example `2026-01-31T12:00:00Z` or `2026-01-31T14:00:00+02:00`, or the milliseconds since 1970 |
| `ByteString` | Base64. It is also read in this form. |
| `Guid`, `NodeId`, `ExpandedNodeId`, `XmlElement` | The usual text, for example `ns=2;s=Tank` |
| `QualifiedName` | The name, or the namespace index and the name, for example `2:Tank` |
| `StatusCode` | The name, for example `Bad_Timeout`, or the number |
| Enumerations | The number |

- **Subtypes** such as `Duration` or `UtcTime` are written like the type that they are derived from.
- **Abstract types:** For `Number`, `Integer`, `UInteger` and `BaseDataType` the driver uses the type of the current value. If there is none, or if a number doesn't fit, it chooses a type that suits the new value. This also applies to a single value after an array with different types of elements. A text for a `BaseDataType` node must always fit the type of the current value, and is not written if that value can't be read.
- **Arrays:** See [below](#arrays).
- **Structures** can't be written yet. The value is refused with this reason.
- **Empty values:** An empty MQTT message with `:value` writes an empty text to a `String` node. For numbers and most other types it is an error.
- **Status in JSON:** `statusCode` is optional. A missing status and everything that starts with `Good` is written as `Good`. Other names such as `Bad_NotConnected` are written as they are, and an unknown name as `Bad`. Some servers refuse values with a status that is not good.
- **Many writes at once:** Up to `WriteParameters.QueueSize` requests wait for the server, further ones fail with an entry in the log. A batch with GraphQL `NodeValues` counts as one request. Increase the value if clients publish more messages in a burst.
- **Time:** The driver sends no timestamp. With `WriteParameters.WithTime: true` it sends the current time of the gateway, which some servers refuse. The `sourceTime` in JSON is not used.

## Arrays

An array is delivered as a JSON array, for example `[1.5,2.5]`, and a matrix as nested arrays with one array for each row, for example `[[1,2],[3,4]]`. This applies to subscriptions and reads. [Topics](topics.md#arrays) shows it for the payload formats.

- **Elements** are numbers, Booleans or texts. `DateTime` is ISO 8601, `Guid` and node IDs are their usual text, `ByteString` is Base64, and elements without a value are `null`. JSON has no `NaN` and `Infinity`, they are texts such as `"NaN"`.
- **Empty arrays** are `[]`. Servers usually send an empty matrix as an empty array too. A node whose value is null has no value.

Nodes with an array take a JSON array in the same form, except for three types. `QualifiedName`, `XmlElement` and `StatusCode` are delivered as an internal text such as `QualifiedName[namespaceIndex=2, name=Tank]`, also as single values. Don't write this text back: the first two types accept it as a new name or fragment, and `StatusCode` refuses it. Use the form from [Writing values](#writing-values) for them.

Every element is converted like a [single value](#writing-values). If one of them doesn't fit, nothing is written, and the error names its position, for example `element [0][1] is [300], not in the range from 0 to 255`.

- **Dimensions:** The number of dimensions must be the one of the node, and all rows of a matrix need the same length. The server checks the number of elements.
- **Empty arrays:** `[]` writes an empty array. In an array of `ByteString` the element `""` is an empty value.
- **Too large numbers** such as `1e400` are an error. For an infinite number write the text `"Infinity"`.
- **`null` elements** are accepted for `String`, `LocalizedText`, `ByteString`, `XmlElement` and arrays of `BaseDataType`. For other types they are an error.
- **Single values:** A node with an array refuses a single value, and a node with a single value refuses an array. Nodes with the value rank `Any` or `ScalarOrOneDimension` take both. For such a node a text that is a valid JSON array is written as an array.
- **Parts of an array** can't be read or written, only the whole value.
- **Size:** The MQTT server accepts messages up to `MaxMessageSizeKb`, by default 8 KiB. Increase it to write larger arrays.

## Structures

A structure is delivered as a JSON object with the names of its fields, for example `{"Low":0.5,"High":10.0}`. This applies to subscriptions and reads, and there is nothing to configure. The driver reads the fields of each data type from the server. [Topics](topics.md#structures) shows it for the payload formats.

- **Fields** have the same form as single values and [arrays](#arrays). They can be structures or arrays of structures. An array of structures is a JSON array of objects.
- **Standard types** such as `Range`, `EUInformation`, `Argument` or `ServerStatusDataType` have the names from the OPC UA specification. `i=2256` returns the status of the server.
- **Enumerations** are their number.
- **Optional fields** without a value are left out. Other fields without a value are `null`.
- **Unions** are an object with only the selected field, or `{}` if none is selected.
- **Option sets** that are structures have the fields `Value` and `ValidBits`, both in Base64.
- **Older servers** without the attribute `DataTypeDefinition` (before OPC UA 1.04) are supported if they offer a type dictionary in the OPC Binary format.

A structure that can't be decoded is delivered as an object with the ID of its encoding and its content in Base64, so nothing is lost:

```json
{"EncodingId":"ns=3;s=TE_\"Motor\"","Body":"AQID"}
```

This happens if the server doesn't describe the type, if the value is shorter or longer than the description, or from about 100 nested levels on. The log shows one warning for each type. The driver tries to read the type or the type dictionary again after a minute, and then at longer intervals up to about an hour. If only a field inside is affected, the others are still decoded.

- **First value:** The driver reads a type when its first value arrives, not when it connects. Until then the values of this node wait and keep their order. Structures of other types that were not read yet can wait too. All other values are not delayed.
- **Changed types:** After each new session, for example after a download to the PLC with a restart of its server, the types are read again. If a server changes a type without closing the session, the driver notices it only if the length of the values doesn't fit anymore. Otherwise the fields can have wrong values, so restart the gateway.
- **Connection loss:** If the connection is lost while a type is read, and the server opens a new session, the waiting values are delivered with `EncodingId` and `Body`. The type can be another one in the new session. Missed values for the [loggers](#fill-gaps-in-the-loggers) are read from the history again instead.

## Events and alarms

Subscribe to `opc/line1/event/i=2253` to get the events of the server. By the OPC UA specification this node reports all events of the server. A node of a machine or an area reports only its own ones and those below it. MQTT, [GraphQL](graphql.md#events-and-alarms), loggers and `SubscribeOnStartup` use the same topic.

| Topic | Node |
| --- | --- |
| `opc/line1/event/i=2253` | The server |
| `opc/line1/event/ns=2;s=Tank` | A node ID |
| `opc/line1/event/Objects/Tank` | A path that starts with `Root`, `Objects`, `Types` or `Views` |

The node must be an object that supports events, its attribute `EventNotifier` shows this. Otherwise the subscription fails with `The node does not support events`. Wildcards are not supported. The shorthand `2/Tank` for a node ID doesn't work here.

Every event is a JSON object with the names from the OPC UA specification:

```json
{
  "EventId": "Xn2CI3j8mGhAOd7FRAn4xA==",
  "EventType": "i=9764",
  "SourceNode": "ns=7;s=Tank",
  "SourceName": "Tank",
  "Time": "2026-01-31T12:00:00.123Z",
  "ReceiveTime": "2026-01-31T12:00:00.128Z",
  "Message": "The level is high",
  "Severity": 700,
  "ConditionId": "ns=7;s=Tank.High",
  "ConditionName": "High",
  "Retain": true,
  "EnabledState": {"Id":true,"Text":"Enabled"},
  "ActiveState": {"Id":true,"Text":"Active"},
  "AckedState": {"Id":false,"Text":"Unacknowledged"},
  "ConfirmedState": {"Id":false,"Text":"Unconfirmed"},
  "Quality": "Good"
}
```

- **Missing fields:** Fields that the server doesn't send are left out. Simple events have no fields from `ConditionId` on. `BranchId` appears only for older states of an alarm that still need an acknowledgement, and `Comment` only if there is one.
- **States:** Use `Id` in programs. `Text` depends on the server and its language.
- **IDs:** `EventId` is Base64. `EventType` is the node ID of the type. The gateway doesn't add its name.
- **Times:** `Time` is also the source time of the value, and `ReceiveTime` the server time.
- **Not supported:** Additional fields of your own event types, and filters, for example by severity. Filter in the client.

### Active alarms

After each new subscription, also after a connection loss with a new session, the driver asks the server to send the current state of its alarms again (`ConditionRefresh`). So a client learns about alarms that came before it or during an outage. It does the same when the server demands it or when messages of the server are lost, at most once a minute for each topic. Further clients of the same topic don't start a refresh. They can do it with the mutation [`RefreshConditions`](graphql.md#events-and-alarms).

- **Repeated events:** They look like ordinary events and go to all clients of the topic. They have the same `EventId` as the original if the server follows the specification. `Retain` is `true` as long as an alarm needs attention.
- **Which alarms:** The server sends those with `Retain` `true`. Alarms that have ended during an outage are not reported, so replace your list after a reconnect.
- **Servers without alarms** refuse the refresh. The log shows this as information, and events work nevertheless.

### Many events at once

The driver asks for a queue of 10,000 events on the server for each node, or of `MonitoringParameters.BufferSize` if this is larger. The server can reduce it. If the queue overflows, the log shows a warning and the clients get the event of the type `i=3035` from the server. The order of the events is kept.

With an event topic the driver asks the server to send at most 200 values and events in one message, because a message can't be larger than 2 MB. If the events are still too large, on average more than 10 KB each, a server can lose whole messages. The log then shows `Notifications of the server are lost`, and the driver asks for the active alarms again. Other events of these messages are gone.

The queues of the [loggers](logging.md#logger-queues-and-backpressure) and of the MQTT server have their own limits.

## History

The driver can read the history of an OPC UA server. The node needs the access level `HistoryRead`, also for the user of the driver. Only raw values are supported, no aggregates and no history of events.

To read the values of a time range use the GraphQL query [`NodeHistory`](graphql.md#read-the-history-of-the-opc-ua-server).

### Fill gaps in the loggers

After a connection loss the driver can read the missed values from the history of the server and give them to the [loggers](logging.md). This is off by default, because it causes load on the server and additional rows in the databases.

```yaml
Drivers:
  OpcUa:
    - Id: line1
      EndpointUrl: "opc.tcp://ua.example.org:4840/server"
      HistoryParameters:
        FillGaps: true
        MaxGapHours: 24
```

| Option of `HistoryParameters` | Default | Meaning |
| --- | --- | --- |
| `FillGaps` | false | Fill the gaps of the loggers after a connection loss |
| `MaxGapHours` | 24 | Only the newest hours of a longer gap are filled. A gap starts with the last value before the connection loss, which can be old if the node changes rarely |
| `ParallelNodes` | 5 | Number of nodes whose history is read at the same time |
| `PageSize` | 1000 | Number of values in one answer of the server, also for `NodeHistory` |

The option belongs to the driver, because only the driver notices the connection loss, and its server has the load. Single loggers can be excluded with [`FillGaps: false`](logging.md#missed-values-from-the-history).

- **Receivers:** Only loggers get the missed values. Clients of MQTT, GraphQL, OPC UA and BACnet don't.
- **Range:** The driver reads the values between the last one before the connection loss and the first one after it. The times are the source times of the server. Values without a source time, as a bad status often has none, neither start nor end a gap. Nodes without source times are not filled.
- **Order:** New values don't wait for the old ones, so a logger gets older values after newer ones. Filling starts about two seconds after the first new value.
- **Duplicates:** Values that the subscription has delivered are left out if they have the same source time and value in the history. A server that stores times or values with another precision can cause additional values at the end of the gap. The history can also have more values than the subscription would deliver, for example with a slow sampling interval. See [Databases](databases.md#values-from-the-history) for what happens with the same value twice.
- **Short connection loss:** If the server has kept the subscription, it delivers the values of its queue itself. The driver still reads the history of each node as soon as its next value arrives, because not all servers tell when the queue was too small. Values that the queue has delivered are not written again. A larger `BufferSize` in `MonitoringParameters` avoids most of the filling.
- **New connection loss:** The rest is filled after the next connection, together with the new gap.
- **Full queues:** Missed values use only one half of the [queue](logging.md#logger-queues-and-backpressure) of a logger. Otherwise the driver waits. The slowest logger of a topic determines the speed for all loggers of this topic, and a logger whose database is not reachable can stop the filling until it works again.
- **Errors:** A temporary error is tried three times. The log has one line for each filling with the number of topics and values, the period and the failures.
- **Restart:** The gap during a restart of the gateway or the driver is not filled, and the rest of a filling is lost then. [Events](#events-and-alarms) are not filled either.

If requests time out because the history is slow, reduce `PageSize` or increase `RequestTimeout`.

## Expose data through the integrated OPC UA server

`Servers.OpcUa` listens for downstream clients. Combine this fragment with the driver above. Connect to `opc.tcp://localhost:4841/server` and browse after the first update.

```yaml
Servers:
  OpcUa:
    - Id: mirror
      BindAddresses: ["127.0.0.1"]
      EndpointAddresses: ["localhost"]
      Port: 4841
      Path: server
      Topics:
        - Topic: "opc/line1/node/i=2258"
```

The defaults are port 4840, path `server`, all IPv4 interfaces and automatically discovered endpoint hostnames. Bind addresses select local interfaces. Endpoint addresses tell clients where to connect. Add [MQTT or PLC4X topics](topics.md) to the same list to aggregate sources.

Arrays and matrices are real OPC UA arrays. Their type comes from the JSON elements, so it can differ from the one of the source: signed numbers, `Float` and `Double` keep their type, `Byte` and `UInt16` become `Int32`, `UInt32` and `UInt64` become `Int64`, and dates, GUIDs and binary elements are `String`. An array with different types of elements has the type `BaseDataType`, and one with JSON objects becomes a text. A [structure](#structures) is a `String` with the JSON text too. Clients can write arrays back, the driver converts them to the type of the source. The exceptions are `QualifiedName`, `XmlElement` and `StatusCode`, see [Arrays](#arrays).

[Events](#events-and-alarms) are not forwarded as OPC UA events. For an event topic the server has a variable with the JSON text of the last event, which clients can't write. Use MQTT, GraphQL or a logger if every event counts.

The server advertises anonymous access and includes fixed username checks and a `None` security policy. Treat it as a trusted-network service. Writes to mirrored variables can propagate upstream. Use a read-only upstream account when clients only need to observe.
