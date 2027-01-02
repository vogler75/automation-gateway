# Change the configuration of a running gateway

Two optional listeners can change the configuration. Both are off by default.

| Variable | Listener |
| --- | --- |
| `GATEWAY_CONFIG_PORT` | Configuration API: GraphQL on `/graphql` and `/admin/api`, changes components while the gateway is running |
| `GATEWAY_CONFIG_HTTP` | [Upload page](#upload-page) on `/`, replaces the configuration file |

The [dashboard](dashboard.md#change-the-configuration) can change components too, with `DashboardConfiguration: true` on a GraphQL server. It uses the same operations, but the login of the page, and it needs none of these variables. The [data API](graphql.md) is separate.

## Access

- **`ADMIN_PASSWORD` is required.** Without it, or with the public default `changeme`, both listeners stay off and the log shows the reason. The rest of the gateway starts.
- **The user is `admin`.** After 5 wrong logins an address has to wait 60 seconds, also with the right password. Behind a proxy or the address translation of Docker all clients have the same address, so one client can block the login for all. Limit there who can reach the port.
- **They only listen on 127.0.0.1.** `GATEWAY_CONFIG_HOST=0.0.0.0` opens them for the network. They use HTTP without encryption, so use a proxy with TLS, a tunnel or a protected network then. A proxy must keep the `Host` header.
- **Web pages of other sites can't send requests.** Clients without a browser and desktop clients like Altair work.
- **`JWT_SECRET`** signs the tokens of the API. It needs at least 32 characters. Without it each start has a new random key, and you have to sign in again. A new `ADMIN_PASSWORD` also makes all old tokens invalid.
- If a port is already used, the log shows an error and the gateway goes on without this listener.

Who can use one of them controls the gateway and its connections.

## Configuration API

Sign in and send the token with each request, as `Authorization: <token>` or `Authorization: Bearer <token>`. It is valid for 30 minutes. Tokens of the data API do not work here.

```bash
export GATEWAY_CONFIG_PORT=9999   # and ADMIN_PASSWORD, before the gateway is started

api() {
  jq -n --arg query "$1" --argjson variables "${2:-null}" '{$query, $variables}' |
    curl -s http://127.0.0.1:9999/graphql -H 'Content-Type: application/json' -H "Authorization: ${token:-}" -d @-
}
token=$(api 'mutation($p: String!) { createAccessToken(username: "admin", password: $p) { message } }' \
  "$(jq -n '{p: env.ADMIN_PASSWORD}')" | jq -r .data.createAccessToken.message)

api '{ getComponents { type id status config connection { state lastError } } }'
config='{"Id": "local", "Host": "127.0.0.1", "Port": 1884}'
api 'mutation($c: String!) { createComponent(type: MqttServer, config: $c) { ok code message id } }' "$(jq -n --arg c "$config" '{$c}')"
api 'mutation { writeConfigurationToFile { ok message } }'
```

| Operation | Effect |
| --- | --- |
| `createAccessToken`, `deleteAccessToken` | Sign in and out. The token is in `message`. A deleted token is not valid anymore. After a restart with the same `JWT_SECRET` and `ADMIN_PASSWORD` it is valid again until its 30 minutes are over. |
| `getComponents`, `getMessages` | Shows the components with their configuration, state and log messages |
| `hasUnsavedChanges` | `true` if the configuration has changed since it was loaded or [saved](#save) for the last time. Generated IDs do not count. |
| `pageServer` | Only in the dashboard: the `Id` of the GraphQL server that provides the page |
| `pageServerUpdate` | Only in the dashboard: the result of the last update of this server with `restart: true`. `number` is higher after each one, `error` is null if the new configuration is used. |
| `createComponent` | Adds a component and starts it, unless `Enabled` is false. `id` is its ID, also if it was generated. |
| `updateComponent` | Replaces the whole configuration and starts the component again. The ID can't be changed. |
| `enableComponent`, `disableComponent` | Starts or stops a component and sets `Enabled` |
| `deleteComponent` | Stops and removes a component |
| `writeConfigurationToFile` | Saves the current configuration |

`config` is a JSON text with the same keys as in the [configuration file](configuration.md).

### Results

`ok` is only true if the operation was successful. Otherwise `code` is not 0 and `message` has the reason. Without a valid token the answer has the GraphQL error `Unauthorized!`.

| Code | Meaning |
| --- | --- |
| 1 | There is no such component |
| 2 | The ID exists already |
| 3 | The application does not support the type |
| 4 | The configuration is wrong, or its port belongs to another server of the gateway |
| 5, 6 | The start or the stop has failed or takes too long |
| 7 | The gateway is stopping |
| 8, 9 | Wrong login, or too many of them |
| 10 | The file can't be written |
| 11 | Unexpected error, see the log |
| 12 | Only in the dashboard: the server of the page can't be disabled or deleted |
| -1 | `deleteAccessToken`: the token was not valid |

- `restart` is only true in the dashboard, when its own server starts again after the answer. Then `pageServerUpdate` has the result.
- A server must be able to listen on its port. A driver or logger that can't connect yet is no error, see `connection`.
- If a new component fails, it is not added. If an update fails, the old configuration is used again.
- Clients of MQTT, GraphQL, OPC UA and BACnet stay subscribed when a driver is started again, also after an update or when it is created again with the same ID. They get the values that the device sends then, as after a connection loss. Requests for topics that fail are repeated.
- **Waiting values of a logger:** When a logger is disabled, updated or deleted, it has about 3 seconds to write its [queue](logging.md#logger-queues-and-backpressure). With `QueueType: MEMORY` the rest is lost, and the log shows how many values. Kafka loggers have up to 10 more seconds for values that the brokers have not confirmed. With `QueueType: DISK` they stay in the file for the next start with the same `Id` and `DiskPath`. For a change of a logger whose destination is not reachable, use `DISK`.
- An operation can take some time, usually at most 30 seconds. An update that fails can take longer.

### Passwords and tokens

Passwords, tokens and keys are never shown, they are replaced by `***`. This includes those in URLs.

If a value is still `***` in `updateComponent`, the stored one is kept. So you can change the answer of `getComponents` and send it back. In a new component `***` is an error.

**Enter the secrets again if you change the address of a driver or logger**, otherwise the update is refused. This protects them from being sent to a wrong server. The address includes `Host`, `Port`, `Url`, `EndpointUrl` and `Servers`, and also settings that protect the connection, such as `Ssl`, `TrustAll` and `SecurityPolicy`. Adding or removing one of these keys is a change as well. To change a URL with a password, enter the whole URL with its password.

### Save

Changes are lost at the next start until you save them with `writeConfigurationToFile`. A change that is still running is not included, the previous configuration is saved then.

- The file that was loaded is replaced. YAML stays YAML and JSON stays JSON. The permissions are kept. The owner and the group are only kept if the gateway is allowed to set them, otherwise the log has a warning. If the group can't be kept, the new file has no permissions for a group.
- The previous file is kept as `<file>.bak`. The next save replaces it.
- **Comments in a YAML file get lost.** They are only in the previous file.
- Sections and entries that the gateway does not know are kept. Generated IDs are written.
- Changes that someone made in the file after the start of the gateway are only in the previous file.
- The gateway needs write access to the directory. A container must mount the directory and not only the file.

## Upload page

Open `/` and sign in with the user `admin`, or use curl:

```bash
curl -u admin -F file=@config.yaml http://127.0.0.1:8080/upload
```

- The file is checked first: it must be valid YAML or JSON with at least one of the sections `Drivers`, `Servers` and `Loggers`, and at most 2 MB. The components are not checked.
- It replaces the file that the gateway loads, and the previous one is kept as `<file>.bak`. If there is none, a new one is created, with `.yaml` unless the configured name ends with `.json`. JSON and YAML are converted if the name needs it.
- Restart the gateway to use the new file.
- With `GATEWAY_CONFIG_RETRY` the gateway waits for a missing file, so you can upload the first one.
