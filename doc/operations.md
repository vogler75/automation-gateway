# Operating and troubleshooting Automation Gateway

## Before connecting a production source

1. Start with one read-only test point and one consumer. Verify its value, source timestamp and status against the source system.
2. Restrict network access to the required listeners. The data API uses HTTP. Terminate TLS at a trusted proxy when crossing a network boundary. Protect WebSocket upgrades as well.
3. Set `ADMIN_PASSWORD` and `JWT_SECRET` before starting GraphQL. Without `ADMIN_PASSWORD` the password of the user `admin` is `changeme`, also for the [dashboard](dashboard.md), which is on by default. Keep configuration files, logs, certificate material and queue files private. The MQTT server logs the user name of a refused login. Versions up to 1.39 also log the password.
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

The [dashboard](dashboard.md) on `/ui/` of the GraphQL server shows the state, the throughput and the messages of all components in the browser. `DashboardEnabled: false` removes it.

Messages of components with more than 4,000 characters are shortened in the middle. The gateway looks for `logging.properties` in the working directory before the bundled Java logging configuration. Check individual component startup messages and connection errors. Increase `LogLevel` only for the component under investigation. Redact logs before sharing.

A configured [GraphQL data listener](graphql.md) also offers `GET /healthz`, `GET /ready` and `GET /metrics`. They need no login, so restrict the network access if the IDs of the components are confidential.

A connection does not prove that values arrive. Also monitor a changing reference point and the newest record in the destination. Compare expected update frequency with observed source times. Test reconnects and queue behavior in staging.

### Connection state

Each driver and logger is `Connected`, `Disconnected` or `Stopped`. The query [`Connections`](graphql.md#show-the-connection-state) shows it together with the last error. A component that could not be started is `Disconnected`. A driver that is disabled before its first connection stops only after it could connect once, until then it stays `Disconnected`. It does not count for `/ready`.

- **Drivers and the MQTT logger:** The state follows the connection. A broken network without a closed connection is noticed after the timeouts of the protocol.
- **JDBC, IoTDB and Neo4j loggers:** The state changes with the result of a write. Without values the connection is checked every 10 seconds.
- **InfluxDB, Kafka, OpenSearch and Imply loggers:** The result of the last write counts. An idle logger keeps its state, so it does not notice an outage before the next value.

### Readiness

`GET /ready` returns 200 and `READY` when all enabled drivers and loggers are connected. Otherwise it returns 503 and names the ones that are not connected:

```json
{"status":"NOT_READY","timestamp":"2026-01-31T12:00:00Z","components":[{"type":"JdbcLogger","id":"history","state":"Disconnected"}]}
```

Set `ReadinessCheck: false` on each component that should not count:

```yaml
Loggers:
  Jdbc:
    - Id: history
      ReadinessCheck: false
```

`GET /healthz` does not depend on the connections. It returns `UP` as long as the HTTP service works, also while the GraphQL server still waits for the drivers of its [`Schemas`](graphql.md#generate-a-typed-opc-ua-schema).

For Kubernetes use `/healthz` to restart the gateway and `/ready` to see whether it works completely:

```yaml
livenessProbe:
  httpGet:
    path: /healthz
    port: 4000
  initialDelaySeconds: 30
readinessProbe:
  httpGet:
    path: /ready
    port: 4000
  periodSeconds: 10
```

Do not use `/ready` as a liveness probe, a restart does not repair an unreachable database. A Kubernetes service does not forward connections to a pod that is not ready. If clients use the MQTT, OPC UA or GraphQL server of the gateway through such a service, exclude the components they can work without.

### Metrics for Prometheus

`GET /metrics` returns the metrics in the text format of Prometheus. `MetricsEnabled: false` on the GraphQL server removes this route.

```yaml
scrape_configs:
  - job_name: automation-gateway
    scrape_interval: 15s
    static_configs:
      - targets: ["gateway.example.org:4000"]
```

The metrics of the components have the labels `type`, for example `OpcUaDriver`, and `id`. Topics, values and error texts are not included. Counters start at 0 when the gateway starts.

| Metric | Components | Meaning |
| --- | --- | --- |
| `gateway_component_connected` | all | 1 if connected, otherwise 0. Disabled components are missing. |
| `gateway_component_values_in_total` | all | Values that a driver received from its device, or a logger from the drivers. |
| `gateway_component_values_out_total` | all | Values that were written to the device or destination. |
| `gateway_component_values_lost_total` | loggers | Values that are never written: the queue was full, the destination rejected them or they can not be stored. A second value with the same key does not count, and neither do values without content, for example of a node with a bad status. They are only included in `values_in_total`. |
| `gateway_component_write_failures_total` | all | Values that a driver could not write, or failed attempts of a logger to write a block. Most loggers repeat the block. |
| `gateway_component_subscription_failures_total` | all | Failed attempts to subscribe to a topic. Attempts are repeated, so it can increase for the same topic. |
| `gateway_component_subscribed_topics` | drivers | Topics that are subscribed now. A topic with wildcards counts once. |
| `gateway_component_queue_values`, `gateway_component_queue_capacity_values` | loggers | Used and maximum number of values with `QueueType: MEMORY`. The block that is being written is not included. |
| `gateway_component_queue_bytes`, `gateway_component_queue_capacity_bytes` | loggers | The same in bytes with `QueueType: DISK`. |

The usual metrics of the Java runtime are included as well: `jvm_memory_*`, `jvm_buffer_pool_used_bytes`, `jvm_gc_collection_seconds`, `jvm_threads_*`, `jvm_classes_currently_loaded`, `process_cpu_seconds_total`, `process_start_time_seconds`, `process_open_fds` and `process_max_fds`. Some are missing on Windows and in the native executable.

Useful expressions for alerts:

```text
gateway_component_connected == 0
increase(gateway_component_values_lost_total[15m]) > 0
gateway_component_queue_values / gateway_component_queue_capacity_values > 0.8
```

## Stop the gateway

The gateway stops in order when its process gets `SIGTERM` or `SIGINT`, for example from `docker stop`, a service manager or Ctrl+C:

1. The drivers disconnect from their devices, so no new values arrive.
2. The loggers write what is left and close their queues and connections.
3. The servers close.

The log shows `Stopping the gateway...` at the beginning and `Gateway stopped after [...] ms` at the end. This normally takes less than a second and at most about 8 seconds, because a step that takes too long is skipped with a warning. So the gateway also ends when a device or database does not answer.

- **`QueueType: DISK`:** The logger does not wait for its destination. Values that are not written yet stay in the file, and the logger continues with them after the next start.
- **`QueueType: MEMORY`:** The logger has up to 3 seconds to write its queue, plus the time for the last block. The rest is lost, and the log shows how many values.
- **Kafka:** The logger waits until the brokers have confirmed the values that were sent. If they are not reachable, these values are lost, also with `QueueType: DISK`.

The exit code is 143 after `SIGTERM` and 130 after `SIGINT`. Docker waits 10 seconds before it kills a container, Kubernetes 30 seconds. Do not set `--stop-timeout`, `stop_grace_period` or `terminationGracePeriodSeconds` to less than 10 seconds. With `SIGKILL` nothing is stopped in order, and the values in memory are lost.

## Diagnose common failures

| Symptom | Checks |
| --- | --- |
| Gateway stops immediately | Look for the effective config path. Check the working directory, lowercase extension, JSON precedence and YAML indentation. |
| Unknown component or no startup message | Verify [application support](configuration.md), exact capitalization, list syntax and `Enabled`. Give every instance a distinct ID. |
| HTTP 401 or missing GraphQL UI | Sign in again and pass the Bearer token to `/graphql`. The [dashboard](dashboard.md) on `/ui/` has no editor for queries, use an external client. Check the configured port and any schema browse delay. |
| OPC UA connection fails | Check the discovered address, endpoint policy, certificate trust, persistent security directory and account permissions. |
| Connected but no updates | Search the log for `Can't subscribe`, it shows the reason, see [failed subscriptions](configuration.md#subscriptions-that-fail). Subscribe to one concrete address. Match the driver ID, verify the upstream value changes and check the topic selector. For PLC polling set a positive interval. |
| MQTT receives unexpected JSON | Inspect the [envelope](topics.md). Check driver decoding, subscription suffix and publisher format separately. |
| BACnet device missing | Verify UDP port, network adapter, broadcast address, device instance and firewall. Send Who-Is on the correct subnet. |
| Logger write queue is full | Inspect destination availability and write errors. Compare incoming and outgoing rates. Check [queue units](logging.md) before resizing. A full buffer can lose samples. |
| `/ready` returns 503 | The response names the components without a connection. Open the [dashboard](dashboard.md) or query [`Connections`](graphql.md#show-the-connection-state) for the error. |
| Empty history | Check the logger ID, actual stored node identifier, time range and destination data. Verify that the logger implements history queries. |

## Migrate older configurations

- Move instances under `Drivers`, `Servers` or `Loggers` using the [current names](configuration.md). Check the file against the editor schema.
- Replace legacy GraphiQL assumptions with the authenticated data API. Provision secrets and update clients before switching traffic.
- Use `Loggers.Jdbc` with `SqlDbType: QuestDB` for QuestDB. For Imply use `DataSource`.
- Replace PLC path filters with explicit `plc/<id>/node/<address>` entries. Start OPC UA browse paths at a root such as `Objects`.
- Compare a sample of values, timestamps, quality and downstream names before retiring the previous installation. Keep its configuration and matching executable together for rollback.
