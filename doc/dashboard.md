# Dashboard of the Automation Gateway

The dashboard is a web page that shows the state of the gateway: which components are connected, how many values flow, what was lost, and what the log says. It only shows data. It can't change the configuration or write values.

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

## Login and security

- **Session:** The login belongs to the browser tab and ends when you close it. The page renews its token by itself. After 12 hours you have to sign in again.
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
}
```

Then open `https://your-server/gateway/ui/`.
