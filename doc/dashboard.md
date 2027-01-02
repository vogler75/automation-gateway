# Dashboard of the Automation Gateway

The dashboard is a web page that shows the state of the gateway: which components are connected, how many values flow, what was lost, and what the log says. It can't write values. By default it can't change the configuration either, see [Change the configuration](#change-the-configuration).

![Overview page with the number of connected components, the values per second, a disconnected InfluxDB logger, the data flow and a throughput chart.](../images/Dashboard.png)

## Open the page

Every [GraphQL server](graphql.md) offers the page on its port, and it is on by default. With this configuration open `http://127.0.0.1:4000/ui/`. The address without `/ui/` leads there too.

```yaml
Servers:
  GraphQL:
    - Id: api
      Host: "127.0.0.1"
      Port: 4000
```

Sign in with the user `admin` and the password from the environment variable `ADMIN_PASSWORD`. **If `ADMIN_PASSWORD` is not set, the password is `changeme`.** Set it before you start a gateway that others can reach. Other users of the [GraphQL server](graphql.md#sign-in-and-test-a-query) can sign in as well. Every user sees the same data.

| Option of the GraphQL server | Default | Meaning |
| --- | --- | --- |
| `DashboardEnabled` | `true` | `false` removes the page and its history. The [GraphQL queries](graphql.md#read-the-state-of-the-gateway) remain. |
| `DashboardConfiguration` | `false` | `true` lets administrators [change the configuration](#change-the-configuration). |
| `AuthEnabled` | `true` | With `false` the page needs no login, and everybody who reaches the port can see it. |
| `Host` | `0.0.0.0` | `127.0.0.1` allows only access from the same computer. |

## Pages

| Page | Content |
| --- | --- |
| **Overview** | Connected components, values per second, lost values, the fullest queue, a list of everything that needs attention, and the throughput of up to one hour |
| **Data flow** | Drivers on the left, loggers and servers on the right. Thicker lines and faster dots mean more values. Select a component to see what it is connected with. |
| **Components** | All drivers, servers and loggers. Select one for its endpoint, last error, counters, queue, charts and last messages. |
| **Logs** | Messages of all components, with filters for the component, the level and a text |
| **System** | Version, uptime, CPU, memory and threads of the gateway, and links to [`/healthz`, `/ready` and `/metrics`](operations.md#monitor-an-installation) |

The page loads new data every 5 seconds while it is visible. **Live** in the top bar stops and continues this. When the gateway does not answer, the page keeps the last data, says how old it is, and continues by itself when the gateway is back.

## What the states mean

The state at the top left is a summary:

- **Healthy:** Nothing needs attention.
- **Degraded:** At least one component that should run is disconnected or failed, has lost values in the last hour, or has a queue that is at least 80 % full.
- **Starting:** The GraphQL server waits for the drivers of its [`Schemas`](graphql.md#generate-a-typed-opc-ua-schema). If this does not end, look into the log file. An unknown root node has the same effect.
- **Disconnected:** The page gets no data from the gateway.

Drivers and loggers are `Connected` or `Disconnected`, see [connection state](operations.md#connection-state). Servers are `Running` or `Failed`, for example because their port is in use. A component that is turned off in the configuration is `Disabled` and does not count.

- **Values in** is the sum of all drivers, **Values out** the sum of all loggers. They are usually different, because a value can go to several loggers or to none.
- **Servers** have no numbers, the gateway does not count what they send to clients.
- **Lost values** are [never written](operations.md#metrics-for-prometheus). They stay in the list for an hour, also when the cause is gone.

The history is kept in memory, with one sample every 5 seconds for 60 minutes. It starts again with the gateway. Use [Prometheus](operations.md#metrics-for-prometheus) for longer times and for alerts.

## Change the configuration

With `DashboardConfiguration: true` users with the role `admin` can change the components while the gateway is running. It is off by default, because who can use it controls the gateway and its connections.

```yaml
Servers:
  GraphQL:
    - Id: api
      Host: "127.0.0.1"
      Port: 4000
      DashboardConfiguration: true
```

`ADMIN_PASSWORD` must be set and must not be `changeme`, and `AuthEnabled` and `DashboardEnabled` must not be `false`. Otherwise it stays off, and the log has an error with the reason.

Then the page has these functions in addition:

![Editor for an MQTT logger. Each setting has a short description and an input, for example a switch for Ssl, a stored password and the topics that are logged.](../images/DashboardEditor.png)

- **Components** has the button **Add component**, and the details of a component have **Edit**, **Disable** or **Enable**, and **Delete**. A change is used at once. The component starts again for it.
- **Form:** The required and common settings come first, the others are under **More settings**. An empty field or `Default` means that the setting is not in the configuration, and the gateway uses its default value.
- **JSON:** This tab has the whole configuration of the component as text, also settings that are not in the form.
- **Passwords** and other secrets are never shown. Leave the field empty to keep the stored one. If you change the address of a driver or logger, enter them again.
- **Errors** are shown at the setting, and your input stays in the editor. This is also the case after a connection loss or a new login in the same browser tab.
- **Save to file:** A note at the top tells if there are changes that are not in the configuration file. Save them, otherwise they are lost at the next start of the gateway. Comments in a YAML file get lost, they are only in the previous file.

Also note:

- **The same rules** as for the [configuration API](configuration-api.md) apply, for example for passwords (`***`), for the address of a driver or logger, and for [saving](configuration-api.md#save). Both can be used at the same time.
- **The server of the page** can't be disabled or deleted in the page. When it is changed, it starts again, and the page has no connection for a moment. If its new configuration can't be used, for example because another program uses the port, the old one is used again and the editor shows the reason.
- **Sign in again:** Without a fixed `JWT_SECRET` or `JWTSecret` you have to sign in again after a change of this server. Users that were created with `/auth/users` are gone then.
- **The login is only for this server:** With `DashboardConfiguration: true` a token is not valid on other GraphQL servers, also with the same `JWT_SECRET`, and their tokens are not valid here. A new `ADMIN_PASSWORD` makes all old tokens invalid, and you have to sign in again when `DashboardConfiguration` is turned on or off. Without an `Id` this is also the case after each start of the gateway.
- **Protect the login:** The number of wrong logins is not limited here. Use a long password, and an encrypted connection if the page is not only used on the same computer.

The requests go to `POST /ui/config`, with the [operations of the configuration API](configuration-api.md#configuration-api) except for its login. `GET /ui/config/schema.json` has the description of all settings for the forms. Both need the token of an administrator and refuse requests from pages of other sites.

## Login and security

- **Session:** The login belongs to the browser tab and ends when you close it. The page renews its token by itself. After 12 hours you have to sign in again.
- **Sign out:** The token is not valid anymore.
- **Restart:** Without a fixed `JWT_SECRET` the gateway creates a new one at each start, and you have to sign in again.
- **Without a login** only the files of the page can be read, and whether a login is needed. They contain no data of your gateway.
- **Passwords:** Passwords and tokens of the configuration are replaced with `***` in errors and messages. Messages can still contain addresses, topics and other internal names.
- **Encryption:** The GraphQL server uses HTTP, so the password is readable on the network. Use a proxy with TLS if the page is not only used on the same computer.
- **External content:** The page loads nothing from the Internet and also works in a closed network.

### Behind a proxy

All addresses of the page are relative, so the proxy can also add a path. Forward everything below the path, not only `/ui/`, because the page also uses `/graphql` and `/auth/`. An example for nginx:

```nginx
location /gateway/ {
    proxy_pass http://127.0.0.1:4000/;
    proxy_set_header Host $http_host;
}
```

The gateway needs the original `Host` header to recognize requests of other sites. Without it changes of the configuration are refused with the status 403.

Then open `https://your-server/gateway/ui/`.
