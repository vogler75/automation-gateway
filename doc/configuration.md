# Automation Gateway configuration reference

## Application and component matrix

Use these exact case-sensitive YAML keys. The two distributions have different component factories.

| Group | Both applications | app-plc4x only |
| --- | --- | --- |
| Drivers | `OpcUa`, `Mqtt` | `Plc4x` |
| Servers | `Mqtt`, `OpcUa`, `GraphQL`, `BacNet` | — |
| Loggers | `Mqtt`, `Kafka`, `Jdbc`, `InfluxDB`, `IoTDB`, `Neo4j`, `OpenSearch`, `Imply` | — |

The PLC4X build explicitly bundles the PostgreSQL JDBC driver. Check [database support](databases.md) before moving a JDBC configuration between builds.

## Select the configuration file

The first application argument takes precedence over `GATEWAY_CONFIG`. With neither, the base name is `config`. A name ending in `.json` or `.yaml` selects that exact file. For a base name the gateway tries `.json` first, then `.yaml`. Use lowercase extensions. Paths are relative to the process working directory unless absolute.

For example, setting `GATEWAY_CONFIG=plant` selects `plant.json` even if `plant.yaml` also exists. Pass `plant.yaml` explicitly to override that choice. Restart after editing a file.

| Environment variable | Behavior |
| --- | --- |
| `GATEWAY_CONFIG_RETRY` | Positive integer seconds between missing-file checks. Default 0 stops the gateway. A parse error still requires correction. |
| `GATEWAY_SECURITY_DIRECTORY` | Parent of the `security` directory. Defaults to the working directory. |
| `ADMIN_PASSWORD` | Initial password of the account `admin` for the data API and the [dashboard](dashboard.md). Set before startup, the default is `changeme`. Required for the two configuration listeners and for `DashboardConfiguration`. |
| `JWT_SECRET` | Signing secret for the data API. Overrides `Servers.GraphQL[].JWTSecret`. Also used for the configuration API. |
| `GATEWAY_CONFIG_HTTP` | Port of the [upload page](configuration-api.md#upload-page). Off by default. |
| `GATEWAY_CONFIG_PORT` | Port of the [configuration API](configuration-api.md). Off by default. |
| `GATEWAY_CONFIG_HOST` | Address on which these two listen. The default is `127.0.0.1`. |

The [dashboard](dashboard.md#change-the-configuration) can change components with `DashboardConfiguration: true` on a GraphQL server. See [Change the configuration of a running gateway](configuration-api.md) before enabling either configuration listener. Supply concrete values in YAML. The gateway does not perform general shell variable expansion in component fields.

## Define component instances

Each group maps a type to a **list** of objects. Merge entries under one group key when combining snippets. A mapping in place of a list can be skipped. Use `Enabled: false` to keep an instance undeployed. The default is true.

```yaml
Drivers:
  Mqtt:
    - Id: plant
      Host: broker.example.org
      Port: 1883
      Format: Raw
Servers:
  Mqtt:
    - Id: local
      Host: "127.0.0.1"
      Port: 1884
      LogLevel: INFO
```

Subscribe to `mqtt/plant/path/sensors/temperature` on port 1884 to request `sensors/temperature` from the upstream broker. Use different listener and upstream addresses to avoid loops.

- Set `Id` explicitly. A missing ID becomes a random UUID. Records are keyed by component type and ID. Use distinct IDs, especially across loggers that share storage.
- Each server needs its own `Port`. If two MQTT or GraphQL servers have the same one, only the first is started and the log shows an error.
- For driver IDs use ASCII letters, digits and underscores. Start with a letter for GraphQL field names. Match case in every topic.
- `LogLevel` selects component logging, normally `INFO`. Use `FINE` temporarily with a compatible handler level.
- `ReadinessCheck: false` on a driver or logger excludes it from [`/ready`](operations.md#readiness). The default is true.
- `SubscribeOnStartup` on a driver takes relative strings such as `["path/sensors/temperature"]` for MQTT or `["node/i=2258"]` for OPC UA. The driver supplies the protocol and ID.

### Subscriptions that fail

A subscription can fail, for example because a node does not exist yet or a broker refuses the filter. Each topic has its own result.

- **Loggers, the OPC UA and BACnet servers and `SubscribeOnStartup`:** The topic is tried again after 5 seconds, then after longer times up to 60 seconds, until it works.
- **MQTT and GraphQL clients:** They get the error and can subscribe again. MQTT clients see the failure code in the acknowledgement. A GraphQL subscription ends with an error if none of its nodes works.
- **After a reconnect:** The driver subscribes all topics again that still have clients. It repeats the ones that fail in the same way.
- **OPC UA paths with wildcards:** The subscription works if at least one node works. The log names the nodes that failed, they are not tried again until the next connection. Nodes that are added later are not found either.

The log shows a topic once when it fails and once when it works again. If more than 10 topics fail together, the message contains the first 10 and the number of the others. `LogLevel: FINE` shows all of them.

## Validate configuration in an editor

Associate the repository's `doc/yaml-json-schema.json` with YAML files. For the VS Code YAML extension, open the repository root and add this setting.

```json
{
  "yaml.schemas": {
    "./doc/yaml-json-schema.json": ["**/config*.yaml"]
  }
}
```

The gateway also uses this file for the forms of the dashboard. `x-common` marks the settings that are shown first, and `x-multiline` longer texts.

The schema recommends explicit settings and includes both distributions. It cannot verify endpoint reachability, driver addresses, permissions or which application you started. Check the startup log for each enabled component.
