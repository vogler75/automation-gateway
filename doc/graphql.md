# Automation Gateway GraphQL API

Configure `Servers.GraphQL` to expose the data API. The default listener is `0.0.0.0:4000`. Set `Host: "127.0.0.1"` to restrict access to the local machine. The HTTP and WebSocket endpoint is `/graphql`. Use a separate GraphQL client, the data server does not mount a GraphiQL web page. The [dashboard](dashboard.md) on `/ui/` shows the state of the gateway.

## Sign in and test a query

Set `ADMIN_PASSWORD` and `JWT_SECRET` before startup as described in the [quickstart](getting-started.md). Without `ADMIN_PASSWORD` the password of `admin` is `changeme`. Use a random signing secret of at least 32 bytes. Without an explicit secret the server generates one at startup. `AuthEnabled` defaults to true. Disabling it removes the GraphQL authentication check while the authentication routes remain mounted.

In Bash with curl and jq, run this in a shell with the same `ADMIN_PASSWORD` as the gateway. Use loopback for this local HTTP example.

```bash
base=http://127.0.0.1:4000
token=$(jq -n '{username:"admin", password:env.ADMIN_PASSWORD}' |
  curl -fsS -H 'Content-Type: application/json' --data-binary @- "$base/auth/login" |
  jq -er .access_token)
curl -fsS -H "Authorization: Bearer $token" -H 'Content-Type: application/json' \
  -d '{"query":"{ __typename }"}' "$base/graphql"
```

The response should be `{"data":{"__typename":"Query"}}`. Send other operations in the JSON `query` field or paste the GraphQL into a client with the same Authorization header. Check `errors` even when HTTP returns 200.

| Route | Behavior |
| --- | --- |
| `POST /auth/login` | Accepts `username` and `password`. Returns `access_token`, `token_type`, `expires_in`, `username` and `roles`. Default lifetime is 900 seconds. |
| `POST /auth/refresh` | Needs a valid Bearer token. Returns the same as the login with a new token and the current roles of the user. Returns 401 when the login is older than 12 hours or the user was removed. |
| `GET /auth/me` | Returns the authenticated user's details. |
| `POST /auth/logout` | The token is not valid anymore. After a restart with the same `JWT_SECRET` it is valid again until its 15 minutes are over. |
| `POST /auth/users` | Admin creates a user with `username`, `password`, an array of `roles` and optional `email`. |
| `DELETE /auth/users/{username}` | Admin removes an account. The user can't change users or the configuration anymore. Other queries accept his token until it ends. |
| `GET /ui/` | Public files of the [dashboard](dashboard.md), its data needs the login. `/` leads there. `DashboardEnabled: false` removes both. |
| `POST /ui/config`, `GET /ui/config/schema.json` | Only with `DashboardConfiguration: true`. Administrators can [change the configuration](dashboard.md#change-the-configuration). |
| `GET /healthz` | Public. Shows that the HTTP service works. |
| `GET /ready` | Public. Returns 503 while a driver or logger is not connected, see [monitoring](operations.md#monitor-an-installation). |
| `GET /metrics` | Public. Metrics for Prometheus. `MetricsEnabled: false` removes this route. |

Users are in memory. Restarting recreates the initial admin account. User administration checks the admin role. Do not rely on a viewer label to restrict GraphQL writes or SQL. See [access precautions](operations.md).

## Browse and read OPC UA nodes

With an [OPC UA driver](opcua.md) named `line1`, browse the Objects folder and read server time.

```graphql
query InspectLine {
  BrowseNode(Type: Opc, System: "line1", NodeId: "i=85") {
    BrowseName DisplayName NodeId NodeClass
  }
  NodeValue(Type: Opc, System: "line1", NodeId: "i=2258") {
    Value DataType StatusCode SourceTime ServerTime
  }
}
```

`System` is the driver ID. `Type` defaults to `Opc`. The enum also includes `Plc` and `Mqtt`. Operations depend on driver support, PLC4X drivers can read and write but not browse. Use MQTT path subscriptions for broker topics.

- `ServerInfo(System: "line1") { Namespace BuildInfo ServerStatus }` returns OPC UA server information.
- `BrowseNode` lists children. `FindNodes` searches the hierarchy. `Filter` matches the entire browse name as a regular expression, for example `".*Speed.*"`. A node can return `Nodes`, `BrowsePath(Full: true)`, `Value` or `History`.
- A value that can not be read is null, and `errors` in the response contains the reason. Values that could be read are returned. This also applies to `NodeValues`, where the `path` of an entry in `errors` ends with the position of the node. A bad OPC UA status is not an error, inspect `StatusCode`.
- `NodeValues(Type: Opc, System: "line1", NodeIds: ["i=2258", "i=2259"]) { NodeId Value StatusCode }` reads several addresses. The GraphQL `Value` scalar field is a string. Inspect `DataType` before conversion. An array is returned as its JSON text, for example `"[1,2,3]"`, and a [structure](opcua.md#structures) as the text of a JSON object.

## Subscribe and write

Open a WebSocket on `/graphql` using `graphql-transport-ws`. With authentication enabled the HTTP upgrade request must carry the Bearer header. Use a client capable of setting handshake headers.

```graphql
subscription WatchTime {
  NodeValue(Type: Opc, System: "line1", NodeId: "i=2258") {
    NodeId Value SourceTime StatusCode
  }
}
```

`NodeValues` subscriptions accept `NodeIds` and emit individual values. The first message of each node is its current value, also when other clients use the node already. See [the first value of a subscription](topics.md#the-first-value-of-a-subscription). `LastValueEnabled: false` on the server turns this off, then only changes follow for such a node.

For a write, use an authorized simulator with a writable variable. The mutation returns a Boolean. When it is `false`, `errors` in the response contains the reason if the driver knows it. Read back the node to verify the result.

```graphql
mutation SetSimulator {
  NodeValue(Type: Opc, System: "sim", NodeId: "ns=2;s=Setpoint", Value: "21.5")
}
```

For batch writes use `NodeValues` with parallel `NodeIds` and `Values` arrays. Inspect each Boolean result, they have the order of the nodes. The `path` of an entry in `errors` ends with the position of the node, for example `["NodeValues", 1]` for the second one. OPC UA drivers convert the text to the [type of the node](opcua.md#writing-values). For a node with an [array](opcua.md#arrays) the text is a JSON array, for example `Value: "[1,2,3]"`.

## Events and alarms

`NodeEvents` delivers the [events](opcua.md#events-and-alarms) of OPC UA nodes. `Value` is the text of a JSON object with the fields of the event.

```graphql
subscription WatchAlarms {
  NodeEvents(System: "line1", NodeIds: ["i=2253"]) {
    NodeId Value SourceTime
  }
}
```

Acknowledge or confirm an alarm with the fields `ConditionId` and `EventId` of its event. `Comment` is optional.

```graphql
mutation AcknowledgeAlarm {
  AcknowledgeCondition(System: "line1", ConditionId: "ns=7;s=Tank.High", EventId: "Xn2CI3j8mGhAOd7FRAn4xA==", Comment: "Checked")
}
```

- `ConfirmCondition` has the same arguments. Use the `EventId` of the newest event of the alarm, because an acknowledgement creates a new one.
- `RefreshConditions(System: "line1")` asks the server to send the [active alarms](opcua.md#active-alarms) again. They go to all clients of the event topics of this driver. It fails if there is no such subscription.

The mutations return `true` when the server has accepted the call. Otherwise they return `false`, and `errors` contains the reason, for example `Bad_EventIdUnknown` or `Bad_ConditionBranchAlreadyAcked`. They need the same sign-in as writes. Every user who can write can also acknowledge. The server sees the user of the driver, not the one of GraphQL, so put a name into the comment if you need it.

## Query logged history

Configure a [history-capable logger](databases.md) with ID `history` and log this node first. `Log` defaults to `default` if omitted.

```graphql
query RecentValues {
  QueryHistory(Log: "history", System: "line1", NodeId: "i=2258", LastSeconds: 300) {
    SourceTime ServerTime Value StatusCode
  }
}
```

For a fixed range supply `From` and `To` with ISO date-times including a UTC offset. Omit `LastSeconds` when supplying a fixed start. `ExecuteLogSQL(Log: ..., SQL: ...)` forwards SQL to a supporting logger. Restrict database permissions and API access accordingly.

## Read the history of the OPC UA server

`NodeHistory` reads raw values from the [history](opcua.md#history) of the OPC UA server itself, no logger is needed.

```graphql
query History {
  NodeHistory(System: "line1", NodeId: "ns=2;s=Tank/Level", From: "2026-01-31T12:00:00+01:00", To: "2026-01-31T13:00:00+01:00") {
    SourceTime ServerTime Value DataType StatusCode
  }
}
```

- **Time range:** `From` and `To` need a UTC offset or `Z`, and both ends are included. Without `To` the range ends now. `LastSeconds` replaces `From`.
- **Result:** The values are sorted by the source time. Without values in the time range the list is empty.
- **Limit:** `MaxValues` is 10,000 by default and 100,000 at most. If the range has more values, the result contains the first ones and `errors` tells that it is not complete. The same applies when reading takes longer than 20 seconds or stops with an error. Continue with the `SourceTime` of the last value as `From`.
- **Errors:** If nothing can be read, the result is `null` with the reason in `errors`, for example when the node has no history or the user is not allowed to read it.

## Show the connection state

`Connections` lists the drivers and loggers of the gateway. Both arguments are optional. `Type` is for example `OpcUaDriver` or `JdbcLogger`.

```graphql
query Problems {
  Connections(Type: "OpcUaDriver", Id: "line1") {
    Type Id State Since LastError LastErrorTime
  }
}
```

`State` is `Connected`, `Disconnected` or `Stopped`. `Since` is the time of the last change. `LastError` stays after a reconnect, compare `LastErrorTime` with `Since`. Passwords and tokens from the configuration are replaced with `***` in this text. The [configuration service](operations.md#configuration-administration) has the same information in the field `connection` of a component.

## Read the state of the gateway

The [dashboard](dashboard.md) uses these queries, and you can use them too. They need the same login as all others.

```graphql
query State {
  Gateway { Version UptimeSeconds CpuCores HeapUsed HeapMax Threads }
  Components {
    Group Type Id Enabled State Since LastError Endpoint
    Sources { Type Id }
    ValuesIn ValuesOut ValuesLost QueueSize QueueCapacity QueueUnit
  }
  Messages(Level: "WARNING", Last: 20) { Time Level Type Id Message }
}
```

| Query | Result |
| --- | --- |
| `Gateway` | Version, start time, CPU and memory of the process. `CpuCores` is the number of busy cores in the last 5 seconds. |
| `Components` | All drivers, servers and loggers with the same counters as the [metrics](operations.md#metrics-for-prometheus). The state of a server is `Running`, `Failed` or `Stopped`. `Sources` are the drivers in the topics of a logger or server. It is null for drivers, and for servers that offer everything on demand. |
| `ComponentHistory(Minutes, Type, Id)` | Samples of each component: values per second, lost values since the previous sample and the size of the queue |
| `GatewayHistory(Minutes)` | The same for the whole gateway, with CPU and memory |
| `Messages(Type, Id, Level, Last)` | Log messages, the newest first. `Level` is the minimum: `SEVERE`, `WARNING`, `INFO` or `FINE`. `Last` is 200 by default and at most 1000. |

- All arguments are optional. `Minutes` is 15 by default and at most 60. There is one sample every 5 seconds.
- A value that a component does not have or that is not known is null.
- `Messages` has only what the gateway keeps in memory: about the last 1,000 messages of each component since the start. Messages below the `LogLevel` of a component do not exist.
- Passwords and tokens from the configuration are replaced with `***`. `Endpoint` never contains user names, passwords or parameters.
- With `DashboardEnabled: false` the histories are empty and `CpuCores` is null.

## Generate a typed OPC UA schema

```yaml
Servers:
  GraphQL:
    - Id: api
      Port: 4000
      WriteSchemaToFile: true
      Schemas:
        - System: line1
          FieldName: BrowseName
          RootNodes: ["ns=2;s=Tank"]
```

Each `System` must match an OPC UA driver. The gateway browses the configured roots before serving the generated schema. Until all these drivers are connected, `/graphql` answers with the status 503, but the other routes work already. An unknown root node has the same effect permanently, the log shows the reason then. The default root is `i=85` and the default field source is `DisplayName`. Select narrow roots to reduce startup time. Duplicate names can hide nodes. Inspect `graphql.gql` and `graphql-line1.gql` in the working directory for generated names. Query the generated `Systems` field using those names. Generic queries remain available.
