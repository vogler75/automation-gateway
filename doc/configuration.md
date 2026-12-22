# Automation Gateway configuration reference

## Application and component matrix

Use these exact case-sensitive YAML keys. The two distributions have different component factories.

| Group | Both applications | Standard app only | app-plc4x only |
| --- | --- | --- | --- |
| Drivers | `OpcUa`, `Mqtt` | — | `Plc4x` |
| Servers | `Mqtt`, `OpcUa`, `GraphQL`, `BacNet` | — | — |
| Loggers | `Mqtt`, `Kafka`, `Jdbc`, `InfluxDB`, `IoTDB`, `Neo4j` | `OpenSearch`, `Imply` | — |

The PLC4X build explicitly bundles the PostgreSQL JDBC driver. Check [database support](databases.md) before moving a JDBC configuration between builds.

## Select the configuration file

The first application argument takes precedence over `GATEWAY_CONFIG`. With neither, the base name is `config`. A name ending in `.json` or `.yaml` selects that exact file. For a base name the gateway tries `.json` first, then `.yaml`. Use lowercase extensions. Paths are relative to the process working directory unless absolute.

For example, setting `GATEWAY_CONFIG=plant` selects `plant.json` even if `plant.yaml` also exists. Pass `plant.yaml` explicitly to override that choice. Restart after editing a file.

| Environment variable | Behavior |
| --- | --- |
| `GATEWAY_CONFIG_RETRY` | Positive integer seconds between missing-file checks. Default 0 stops the gateway. A parse error still requires correction. |
| `GATEWAY_SECURITY_DIRECTORY` | Parent of the `security` directory. Defaults to the working directory. |
| `ADMIN_PASSWORD` | Initial password for the data API account `admin`. Set before startup. |
| `JWT_SECRET` | Signing secret for the data API. Overrides `Servers.GraphQL[].JWTSecret`. |
| `GATEWAY_CONFIG_HTTP` | Positive port enables the file upload service. Off by default. |
| `GATEWAY_CONFIG_PORT` | A parseable integer enables a separate configuration GraphQL listener. Leave unset to disable. |

See [operational precautions](operations.md) before enabling either configuration listener. Supply concrete values in YAML. The gateway does not perform general shell variable expansion in component fields.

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
- For driver IDs use ASCII letters, digits and underscores. Start with a letter for GraphQL field names. Match case in every topic.
- `LogLevel` selects component logging, normally `INFO`. Use `FINE` temporarily with a compatible handler level.
- `SubscribeOnStartup` on a driver takes relative strings such as `["path/sensors/temperature"]` for MQTT or `["node/i=2258"]` for OPC UA. The driver supplies the protocol and ID.

## Validate configuration in an editor

Associate the repository's `doc/yaml-json-schema.json` with YAML files. For the VS Code YAML extension, open the repository root and add this setting.

```json
{
  "yaml.schemas": {
    "./doc/yaml-json-schema.json": ["**/config*.yaml"]
  }
}
```

The schema recommends explicit settings and includes both distributions. It cannot verify endpoint reachability, driver addresses, permissions or which application you started. Check the startup log for each enabled component.
