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
