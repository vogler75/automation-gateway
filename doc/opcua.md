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
| `ByteString` | Base64 |
| `Guid`, `NodeId`, `ExpandedNodeId`, `XmlElement` | The usual text, for example `ns=2;s=Tank` |
| `QualifiedName` | The name, or the namespace index and the name, for example `2:Tank` |
| `StatusCode` | The name, for example `Bad_Timeout`, or the number |
| Enumerations | The number |

- **Subtypes** such as `Duration` or `UtcTime` are written like the type that they are derived from.
- **Abstract types:** For `Number`, `Integer`, `UInteger` and `BaseDataType` the driver uses the type of the current value. If there is none, or if a number doesn't fit, it chooses a type that suits the new value. A text for a `BaseDataType` node must always fit the type of the current value, and is not written if that value can't be read.
- **Arrays and structures** can't be written yet.
- **Empty values:** An empty MQTT message with `:value` writes an empty text to a `String` node. For numbers and most other types it is an error.
- **Status in JSON:** `statusCode` is optional. A missing status and everything that starts with `Good` is written as `Good`. Other names such as `Bad_NotConnected` are written as they are, and an unknown name as `Bad`. Some servers refuse values with a status that is not good.
- **Many writes at once:** Up to `WriteParameters.QueueSize` requests wait for the server, further ones fail with an entry in the log. A batch with GraphQL `NodeValues` counts as one request. Increase the value if clients publish more messages in a burst.
- **Time:** The driver sends no timestamp. With `WriteParameters.WithTime: true` it sends the current time of the gateway, which some servers refuse. The `sourceTime` in JSON is not used.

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

The server advertises anonymous access and includes fixed username checks and a `None` security policy. Treat it as a trusted-network service. Writes to mirrored variables can propagate upstream. Use a read-only upstream account when clients only need to observe.
