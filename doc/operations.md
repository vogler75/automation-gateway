# Operating and troubleshooting Automation Gateway

## Before connecting a production source

1. Start with one read-only test point and one consumer. Verify its value, source timestamp and status against the source system.
2. Restrict network access to the required listeners. The data API uses HTTP. Terminate TLS at a trusted proxy when crossing a network boundary. Protect WebSocket upgrades as well.
3. Set `ADMIN_PASSWORD` and `JWT_SECRET` before starting GraphQL. The fallback administrator password is fixed. Keep configuration files, logs, certificate material and queue files private. The MQTT server can log supplied credentials on failed authentication.
4. Review every possible write path. MQTT publishes, GraphQL mutations and node fields, OPC UA writes and BACnet Present Value writes can reach upstream drivers. Use upstream access controls. The integrated OPC UA server allows anonymous sessions. GraphQL can also submit SQL to a JDBC logger.
5. Persist the `security` directory and any logger disk buffers. Back up configuration and key material before upgrades. Check free disk space and permissions under the actual gateway account.

## Default listener ports

A listener runs only when configured and enabled. Ports in examples may differ.

| Component | Transport | Default |
| --- | --- | --- |
| `Servers.Mqtt` | TCP or WebSocket | 1883 |
| `Servers.OpcUa` | OPC UA TCP | 4840 |
| `Servers.GraphQL` | HTTP and WebSocket | 4000 |
| `Servers.BacNet` | BACnet/IP UDP | 47808 |

Check the active file and startup messages. A driver connects outward. Changing its port changes the destination it contacts.

## Configuration administration

Leave both optional management listeners disabled on untrusted networks. They are separate from the [data API](graphql.md) and its JWT authentication.

- `GATEWAY_CONFIG_HTTP` enables an upload page at `/` and accepts `POST /upload`. Uploads can replace the selected configuration file. A base name receives a YAML extension. This can bootstrap a missing file when `GATEWAY_CONFIG_RETRY` is positive. Restart to apply a replacement to an already running gateway.
- `GATEWAY_CONFIG_PORT` enables configuration GraphQL on `/admin/api` and `/graphql` on its own port. The service can list components and messages and create, delete, enable or disable components. Its token creation does not verify credentials. Treat network access as administrative access.
- Configuration saves use a JSON filename. Use an explicit filename with extension for management. After a save check which file will load on restart. A base name selects JSON before YAML, while an explicit YAML path keeps selecting YAML.

## Monitor an installation

The gateway looks for `logging.properties` in the working directory before the bundled Java logging configuration. Check individual component startup messages and connection errors. Increase `LogLevel` only for the component under investigation. Redact logs before sharing.

`GET /healthz` and `GET /ready` are available on a configured GraphQL data listener. Both return static service states with timestamps. To detect a stale connection monitor a changing reference point and the newest record in the destination. Compare expected update frequency with observed source times. Test reconnects and queue behavior in staging.

## Diagnose common failures

| Symptom | Checks |
| --- | --- |
| Gateway stops immediately | Look for the effective config path. Check the working directory, lowercase extension, JSON precedence and YAML indentation. |
| Unknown component or no startup message | Verify [application support](configuration.md), exact capitalization, list syntax and `Enabled`. Give every instance a distinct ID. |
| HTTP 401 or missing GraphQL UI | Sign in again and pass the Bearer token to `/graphql`. Use an external client. Check the configured port and any schema browse delay. |
| OPC UA connection fails | Check the discovered address, endpoint policy, certificate trust, persistent security directory and account permissions. |
| Connected but no updates | Search the log for `Can't subscribe`, it shows the reason, see [failed subscriptions](configuration.md#subscriptions-that-fail). Subscribe to one concrete address. Match the driver ID, verify the upstream value changes and check the topic selector. For PLC polling set a positive interval. |
| MQTT receives unexpected JSON | Inspect the [envelope](topics.md). Check driver decoding, subscription suffix and publisher format separately. |
| BACnet device missing | Verify UDP port, network adapter, broadcast address, device instance and firewall. Send Who-Is on the correct subnet. |
| Logger write queue is full | Inspect destination availability and write errors. Compare incoming and outgoing rates. Check [queue units](logging.md) before resizing. A full buffer can lose samples. |
| Empty history | Check the logger ID, actual stored node identifier, time range and destination data. Verify that the logger implements history queries. |

## Migrate older configurations

- Move instances under `Drivers`, `Servers` or `Loggers` using the [current names](configuration.md). Check the file against the editor schema.
- Replace legacy GraphiQL assumptions with the authenticated data API. Provision secrets and update clients before switching traffic.
- Use `Loggers.Jdbc` with `SqlDbType: QuestDB` for QuestDB. For Imply use `DataSource`.
- Replace PLC path filters with explicit `plc/<id>/node/<address>` entries. Start OPC UA browse paths at a root such as `Objects`.
- Compare a sample of values, timestamps, quality and downstream names before retiring the previous installation. Keep its configuration and matching executable together for rollback.
