# Release notes

## 1.40

### Check before upgrading

These changes can need an action from you:

- **Dashboard:** Every GraphQL server now has a [web page](#dashboard-in-the-browser), which is on by default. Set `ADMIN_PASSWORD`, otherwise the password is `changeme`.
- **Configuration API and upload page:** They [need `ADMIN_PASSWORD` and only listen on 127.0.0.1](#configuration-api-and-upload-page-are-protected). Before, they had no working login.
- **Duplicates:** Components of the same type with the same `Id`, and MQTT or GraphQL servers with the same `Port`, [are no longer all started](#components-can-be-changed-while-the-gateway-is-running).
- **Old files:** Check the directory [`file-uploads`](#uploaded-files-are-no-longer-stored), and who can read log files with [passwords of refused MQTT logins](#passwords-of-refused-mqtt-logins-are-no-longer-logged) or of the Neo4j logger.

### Dashboard in the browser

Every GraphQL server now has a web page with the state of the gateway: connections, values per second, lost values, queues, the data flow and the log messages. Open `/ui/` on the port of the GraphQL server, for example `http://127.0.0.1:4000/ui/`. See [Dashboard](doc/dashboard.md).

- **It is on by default.** `DashboardEnabled: false` on the GraphQL server removes it. By default the page can't change anything.
- **Check the password.** The page needs the login of the GraphQL server. If `ADMIN_PASSWORD` is not set, the user `admin` has the password `changeme`. This was the case before, but with the page it is easier to find.
- **Queries:** The data is also available [with GraphQL](doc/graphql.md#read-the-state-of-the-gateway): `Gateway`, `Components`, `ComponentHistory`, `GatewayHistory` and `Messages`.
- **Login:** `POST /auth/refresh` returns a new token for a valid one, up to 12 hours after the login.

### Changes of the configuration in the dashboard

With `DashboardConfiguration: true` on a GraphQL server, administrators can add, change, disable and delete components in the [dashboard](doc/dashboard.md#change-the-configuration), and save the configuration to the file.

- **It is off by default.** It needs `AuthEnabled` and an `ADMIN_PASSWORD` that is not `changeme`. Otherwise it stays off and the log shows the reason.
- **Sign out:** `POST /auth/logout` now makes the token invalid. A removed administrator can't manage users anymore with a token that he still has.
- **Configuration API:** The new query `hasUnsavedChanges` tells if there are changes that are not in the file.
- **JSON schema:** `doc/yaml-json-schema.json` now has descriptions and default values for nearly all settings. Editors show them too.

### Errors at the start of a component are shown

When a component can't be created or started, the reason is now in `LastError` of the query `Connections` and in the dashboard. An OPC UA server whose port is in use logs its address and port, before it stayed silent and never became ready. A GraphQL server without `Schemas` closes its port when it is stopped.

### Uploaded files are no longer stored

The GraphQL server and the configuration service stored every uploaded file in the directory `file-uploads` of the working directory, also when the request had no valid login. They don't need files, so uploads are ignored now. Check this directory after the upgrade. The gateway does not use it, so you can delete it.

### Passwords of refused MQTT logins are no longer logged

The MQTT server wrote the password of a refused login into the log, which can be a real one with a typing error. Now only the user name is logged. Check who can read existing log files. The client now gets an answer and the connection is closed, before it was left waiting.

### One wrong component does not stop the others

A wrong setting of one component, for example a text as `Port`, prevented the start of all components after it. Now the log names the component and the reason, and the others start. A driver or logger that can't be created is `Disconnected`, so `/ready` returns 503.

### Configuration API and upload page are protected

`GATEWAY_CONFIG_PORT` and `GATEWAY_CONFIG_HTTP` had no working login: the API accepted every user and password, and the upload page asked for none. Everyone in the network could change the gateway and read its passwords. If you use one of them, **check these points before the upgrade**, and change the passwords in the configuration if others could reach the port. See [Change the configuration of a running gateway](doc/configuration-api.md).

- **`ADMIN_PASSWORD` is required.** Without it, or with `changeme`, both stay off. The rest of the gateway starts. The user is `admin`.
- **They only listen on 127.0.0.1.** Set `GATEWAY_CONFIG_HOST=0.0.0.0` to reach them from the network, also in a container.
- **Scripts for the upload page** need the login, for example `curl -u admin -F file=@config.yaml ...`.
- **Web pages of other sites** can't use them anymore. WebSocket connections to the API are not possible, it has no subscriptions.
- **`***` instead of secrets:** The API no longer shows passwords and tokens. In an update `***` keeps the stored value. If the address of a driver or logger changes, its secrets must be entered again.
- **`ok` is only true if it is true.** Otherwise `code` and `message` have the reason. The API waits for the start or stop.
- **New:** `updateComponent` replaces the configuration of a component. `createComponent` returns the `id`. All types of components are known.
- **Saving keeps the format.** `writeConfigurationToFile` writes to the file that was loaded, before it always wrote a JSON file, which an explicit YAML name did not use. The previous file is kept as `.bak`. Comments in YAML are only in this one.
- **Uploads are checked** before they replace the file, and the previous one is kept as `.bak`. A configured `.json` file is replaced now, before the upload went to a `.yaml` file that was not used.
- **Siemens Industrial Edge:** The Compose file needs the environment variable `ADMIN_PASSWORD`.

### Components can be changed while the gateway is running

This applies to changes with the configuration API:

- A component that is `Enabled: false` in the file can be enabled. `Enabled` in the configuration follows.
- Every type can be stopped and started again. A driver that was never connected stops trying to connect when it is disabled or deleted. Before, this happened only after it could connect once.
- A component that can't be created is not added. An `Id` that exists already is refused, before it replaced the component and the old one went on without control.
- A component can't be enabled if another server of the gateway uses its port.
- Clients of MQTT, GraphQL, OPC UA and BACnet stay subscribed when a driver is started again, updated or created again with the same `Id`.
- A logger that is stopped tries to write its memory queue for about 3 seconds. The rest is lost and counted, see [Results](doc/configuration-api.md#results).
- **Check your file for duplicates.** If two components of the same type have the same `Id`, only the first one is started and the log has an error. Before, both were started.
- **The same for ports.** If two MQTT or GraphQL servers have the same `Port`, only the first one is started. Before, servers with the same `Host` shared the port, and a client got one of them by chance.
- **JDBC logger:** A PostgreSQL or MySQL server that accepts the connection but does not answer is an error after about 20 seconds. Before, the logger waited forever and could not be stopped.

- **Neo4j logger:** A `Url` that does not start with `neo4j` or `bolt` is still refused at once. Other mistakes in it are shown as the last error of the connection.

The Neo4j logger no longer writes its password into the log. Check who can read existing log files.

## 1.39

### Check before upgrading

These changes can need an action from you:

- **Java:** Without Docker you have to [install Java 21](#java-21-is-required).
- **Disk queues:** An older version [can't read them anymore](#the-disk-queue-of-the-loggers-no-longer-gets-stuck-or-loses-values), this matters for a downgrade.
- **OPC UA topics with `+` and `#`:** They [deliver other topics](#opc-ua-wildcards-deliver-other-topics-than-before).
- **OPC UA writes:** Values that don't fit to the type of the node, for example `off` for a `Boolean`, [are not written anymore](#opc-ua-writes-convert-values-to-the-type-of-the-node).
- **Arrays and `ByteString`:** They [have another form](#arrays-have-the-same-form-everywhere-and-can-be-written), also in the databases.
- **Structures:** They [are JSON objects](#opc-ua-structures-are-json-objects).
- **MQTT topics below `opc/<driver>/event/`:** They [belong to the driver](#events-and-alarms-of-opc-ua-servers) and can't be used for other messages.
- **New subscriptions:** MQTT and GraphQL clients [get the current value first](#new-mqtt-and-graphql-clients-get-the-current-value).
- **`/ready`:** It [returns 503](#ready-now-returns-503-when-a-driver-or-logger-is-not-connected) while a driver or logger is not connected.
- **GraphQL:** Failed [reads](#graphql-reads-and-writes-are-always-answered) and [writes](#opc-ua-writes-convert-values-to-the-type-of-the-node) have the reason in `errors`.

### Java 21 is required

The gateway now needs Java 21. PLC4X 1.0 requires it, and both applications use the same version. See [issue 25](https://github.com/vogler75/automation-gateway/issues/25) for the background.

- **Without Docker:** Install a Java 21 runtime before upgrading. On an older version the gateway stops at startup with an `UnsupportedClassVersionError`.
- **With Docker:** New images include Java 21. The published images up to 1.38.1 still contain Java 17.
- **Images built from this repository:** The base is now Debian 13 with the Java runtime only. JDK tools such as `jstack` are no longer included, and `JAVA_HOME` is not set.

### PLC4X values arrive again

Since the upgrade to PLC4X 1.0 the gateway delivered no values from S7, and Modbus ignored the `Polling` settings. See [issue 12](https://github.com/vogler75/automation-gateway/issues/12).

- **Polling:** A `Polling.Time` greater than 0 is now always used. S7 requires it. Modbus connections with a short polling time now send more requests than before, because PLC4X used a fixed interval of one second.
- **Unreadable tags:** One tag that can not be read no longer stops the values of other tags. A Modbus unit that does not answer can still delay them, see [PLC4X](doc/plc4x.md).
- **Connection loss:** Values continue after a reconnect. With polling the driver also replaces a connection that no longer answers.
- **Refused subscriptions:** The driver now answers and logs the reason, for example an invalid address.

### The disk queue of the loggers no longer gets stuck or loses values

A logger with `QueueType: DISK` could stop writing for good, and values that were not written yet could be overwritten. See [issue 14](https://github.com/vogler75/automation-gateway/issues/14).

- **Upgrade:** Existing queue files are converted at the first start, with the values that are still in them. An older gateway version can not read the new files, so before a downgrade let the queues run empty, stop the gateway and delete the `.buf` files.
- **Full queue:** New values are discarded and nothing is overwritten. The log shows how many values were discarded.
- **Less space:** A typical value needs 100 to 300 bytes instead of about 1200. JSON, raw MQTT payloads and OPC UA arrays can be stored too.
- **JSON values:** The IoTDB logger writes JSON objects and arrays as text. The Neo4j logger does the same with everything that can not be a property, for example JSON objects. Such values no longer block these loggers.
- **Zero characters:** For PostgreSQL the JDBC logger replaces zero characters of binary payloads, which the database refuses.
- **`QueueSize`:** Changing it no longer discards the values in the queue.
- **Same `Id`:** Two loggers can not use the same queue file. The second one logs an error and waits. Give them different IDs or a different `DiskPath`.
- **Start:** All loggers now count as started before they are connected, so they can also be disabled or deleted while their destination is not reachable. The log message `started successfully` no longer means that the connection works.

See [Logging](doc/logging.md) for details.

### The MQTT logger no longer loses values with `Qos` 1 or 2

Most values of a burst were lost with `Qos` 1 or 2, without a warning. See [issue 13](https://github.com/vogler75/automation-gateway/issues/13).

- **Delivery:** Values are removed from the queue when the broker has acknowledged them. After a connection loss the rest is sent again, so duplicates are possible, also with `Qos` 2.
- **`Qos` 0:** Values wait in the queue while the logger is disconnected. Values that are on their way when the connection breaks can still be lost.
- **New options:** `MaxInflightMessages` limits the messages without an acknowledgement, default 20. `AckTimeout` is the time without an acknowledgement until the logger connects again, default 30 seconds. `ReconnectInterval` is the time between two attempts to connect, default 5 seconds as before.
- **Refused messages:** A message with an invalid topic, or one that the broker repeatedly answers by closing the connection, is skipped and logged. It no longer blocks other values for good.
- **`Output v/s`:** Only values that were sent are counted. A bulk message counts with all its values.

See [Logging](doc/logging.md) for details.

### The JDBC logger no longer stops at a value that the database rejects

One rejected value, for example with a status text that was too long, stopped the logger for good. See [issue 15](https://github.com/vogler75/automation-gateway/issues/15).

- **Rejected values:** Only these values are skipped and logged, the others are written. With HSQLDB this includes a second value with the same timestamp.
- **Connection loss:** The logger connects again and repeats the values that are not written yet.
- **Values that break the connection:** A value for which the server closes the connection every time, for example a very long text with QuestDB, is skipped too.
- **CrateDB:** Rejected values are now logged. They were lost without a message before.
- **Existing tables:** New tables have longer columns for the status, and with HSQLDB also for system and node ID. Existing tables are not changed, and values that don't fit are skipped. See [Column sizes](doc/databases.md#column-sizes) for the `ALTER TABLE` statements.
- **MySQL:** The table can now also be created with the default character set `utf8mb4`. The log still shows one warning about the key length when this happens.
- **Zero characters:** For PostgreSQL they are now also replaced in names and in the status.
- **Infinite numbers:** They are written as text to the string column, like `NaN`. PostgreSQL 14 and later stored them in the numeric column before.

See [Databases](doc/databases.md) for details.

### The InfluxDB logger no longer loses values while the database is unreachable

With InfluxDB 2 all values of an outage were lost, no matter which `QueueType` was used. With InfluxDB 1 one rejected value stopped the logger for good. See [issue 16](https://github.com/vogler75/automation-gateway/issues/16).

- **Outage:** Both versions keep the values and repeat them until InfluxDB works again. This includes a wrong token and a missing bucket or organization. InfluxDB can also be started after the gateway.
- **Rejected values:** Only these values are skipped and logged, for example when a field has another type. The others are written.
- **Username with InfluxDB 2:** The logger now uses `Org` and `Bucket` together with `Username` and `Password`. Before, nothing could be written this way. It also signs in again when the session has expired.
- **`NaN` and infinite numbers:** They are written as text to the field `text`. They were dropped without a message before.
- **InfluxDB 1 without permission to create databases:** The logger now only logs a warning and writes to the existing database.

See [Databases](doc/databases.md#influxdb-outages-and-rejected-values) for details.

### MQTT connections with TLS work again

With `Ssl: true` the MQTT driver never connected. The MQTT logger could not connect when the certificate was issued for a different name, for example when `Host` is an IP address. See [issue 17](https://github.com/vogler75/automation-gateway/issues/17).

- **`TrustAll: true`, the default:** Every certificate is accepted and the host name is not checked.
- **`TrustAll: false`:** The certificate must be known to the trust store of the Java runtime and issued for the value of `Host`.
- **Failed TLS connections:** The log now also shows the reason, for example an unknown certificate or a wrong host name.

See [TLS connections to a broker](doc/mqtt.md#tls-connections-to-a-broker) for details and for using your own trust store.

### Failed subscriptions are tried again

A topic that could not be subscribed at the first attempt or after a reconnect never delivered values. Clients that subscribed to it later were told that it worked. See [issue 18](https://github.com/vogler75/automation-gateway/issues/18).

- **Automatic retries:** Loggers, the OPC UA and BACnet servers, `SubscribeOnStartup` and the drivers after a reconnect try again after 5 seconds, later every 60 seconds.
- **MQTT and GraphQL clients:** They now always get the real result. A GraphQL subscription ends with an error if none of its nodes works. Before, it stayed open without values.
- **MQTT driver:** It now waits for the answer of the broker, so a refused filter is an error. A topic that is requested while the broker is not connected is accepted and subscribed after the reconnect.
- **One result for each topic:** An invalid OPC UA node ID no longer fails other topics.
- **OPC UA paths:** An unsubscribed path no longer comes back after a reconnect. A path without nodes is browsed again at the next attempt.
- **Unsubscribing several topics at once:** With the MQTT driver other clients of these topics no longer lose their values.
- **Log:** A topic is logged once when it fails and once when it works again.

See [Subscriptions that fail](doc/configuration.md#subscriptions-that-fail) for details.

### OPC UA wildcards deliver other topics than before

Variables with children were missing from wildcard subscriptions, often the process values themselves, and `+` went down more than one level. See [issue 19](https://github.com/vogler75/automation-gateway/issues/19).

**Check your OPC UA topics with `+` and `#` before upgrading.** Loggers and clients can receive more, fewer or other values than before.

- **Variables with children:** `+` and `#` now deliver them. With `#` their children are delivered as well, for example an array and each of its elements.
- **`+`:** It matches exactly one level. Values from deeper levels are no longer delivered, use `#` or another `/+` for them.
- **Properties:** Wildcards no longer deliver properties such as `EURange`. The new driver option `BrowseProperties: true` brings them back. A property that is addressed by its name still works, for example `Objects/Test/+/EURange`.
- **Names:** A path delivers only nodes that match it completely. `Objects/Test/+/Speed` no longer delivers variables without a `Speed` below them, and a path that ends at an object delivers nothing.
- **Loops:** Loops in the references of a server no longer lead to endless browsing. This also applies to the GraphQL schema.
- **Several names:** A node that is reachable on several paths is still delivered under each of its names. Only with an extreme number of additional names, more than 100,000 and more than 10 for each node, are further names left out, with a warning in the log.

See [Wildcards in paths](doc/opcua.md#wildcards-in-paths) for details.

### OPC UA writes convert values to the type of the node

Several types were written wrongly or rejected, for example `5` to a `Byte` node was stored as 53. JSON writes without a status set the quality to Bad. See [issue 20](https://github.com/vogler75/automation-gateway/issues/20).

- **All types:** `Byte`, `SByte`, the full range of the unsigned types, `DateTime`, `Guid`, `ByteString`, enumerations, subtypes such as `Duration` and others now work. JSON values are converted too, for example to `Float` and `Int16`.
- **Values that don't fit:** They are not written, and the log shows the node, the value, the type and the reason. Before, a null value was sent to the server.
- **`Boolean`:** Only `true`, `false` and numbers are accepted. Before, every other text was written as `true`, also `off`.
- **Empty MQTT messages with `:value`:** They write an empty text to a `String` node and are an error for numbers. Before, they were a null value.
- **Status in JSON:** A missing status is now Good. Names such as `Bad_NotConnected` are written as they are, before they became `Bad`.
- **GraphQL:** A failed write still returns `false`, and the response now also contains the reason in `errors`. Some client libraries report every response with `errors` as a failure. The results of `NodeValues` now have the order of the nodes also when some are invalid.
- **Many writes at once:** Reading the types no longer slows down the clients. A burst of MQTT messages can therefore fill the write queue sooner, and what doesn't fit is not written. Increase `WriteParameters.QueueSize` (default 1000) if the log shows `Queue full`. A `NodeValues` batch counts as one entry of the queue and can have any size.
- **OPC UA server:** A client that wrote a `DateTime` or another type without a JSON form stopped all further writes through the server. These writes now work, except for structures.

See [Writing values](doc/opcua.md#writing-values) for details.

### The MQTT server acknowledges messages and unsubscribe requests

Clients that published with QoS 1 or 2 stopped after a few messages, and clients that subscribed with QoS 2 received nothing. Writes could get lost when a client used a topic with an internal name. See [issue 21](https://github.com/vogler75/automation-gateway/issues/21).

- **Publish:** QoS 1 and 2 are acknowledged when the gateway has accepted the message, also when the driver can not write the value. A repeated QoS 2 message is processed once.
- **Subscribe:** The server now grants the QoS that the client asks for, before it always answered with 0. The first value normally follows after the acknowledgement. Subscribing again changes the QoS.
- **Unsubscribe:** It is always acknowledged.
- **MQTT logger:** It can now write to the MQTT server of a gateway with `Qos` 1 and 2.
- **Slow clients:** With QoS 1 and 2 up to 10 messages wait for an acknowledgement and 10000 more are kept for each client, then new messages are dropped with a warning in the log. The new options `MaxInflightMessages` and `MaxQueuedMessages` change these limits.
- **Internal names:** Topics such as `Opc/line1/Write` no longer reach the internal requests of the gateway. The topics that clients see are unchanged, also `logger/<id>/metrics`.
- **Own extensions:** Code that uses the event bus of the gateway finds topics without a driver now under `Raw/<topic>`.

See [Delivery to and from clients](doc/mqtt.md#delivery-to-and-from-clients) for details.

### `/ready` now returns 503 when a driver or logger is not connected

**Check this before upgrading if Kubernetes, a load balancer or a monitoring tool uses `/ready`.** Before, it always returned 200. Now all enabled drivers and loggers must be connected. See [issue 24](https://github.com/vogler75/automation-gateway/issues/24).

- **Previous behavior:** Set `ReadinessCheck: false` on each driver and logger that should not count, or use `/healthz`. It is unchanged and does not depend on the connections.
- **Response:** The status is `NOT_READY` and the body names the components that are not connected.
- **GraphQL server with `Schemas`:** `/healthz`, `/ready` and `/metrics` work before the drivers of the schemas are connected. Until then `/graphql` answers with 503. Before, the port was closed.
- **Connection state:** The new GraphQL query `Connections` shows for each driver and logger whether it is connected, since when, and the last error. The configuration service has the new field `connection`.
- **Prometheus:** `/metrics` on the GraphQL server offers metrics of the drivers and loggers, for example the connection, received, written and lost values and the size of the queue. It needs no login. `MetricsEnabled: false` on the GraphQL server turns it off.
- **Lost connections:** The JDBC, IoTDB and Neo4j loggers now check the connection every 10 seconds when there are no values.
- **Enable and disable at runtime:** A driver that is disabled before its first connection now stops as soon as it could connect. Before, it kept running. Enabling a component that is already running has no effect anymore.
- **OpenSearch logger:** It checks the server and the login when it connects and tries again until they work.
- **Kafka logger:** It asks for its topic at startup and after a failed delivery, to find out whether the brokers are reachable.
- **`Output v/s`:** The Imply logger now reports it. The Neo4j and OpenSearch loggers only count values that were written.

See [Monitor an installation](doc/operations.md#monitor-an-installation) for details.

### New MQTT and GraphQL clients get the current value

A client that subscribed to a topic that others used already got no value until the next change. See [issue 22](https://github.com/vogler75/automation-gateway/issues/22).

- **MQTT:** The last value follows after the acknowledgement, with the retained flag. Subscribing again to the same topic sends it again. Later values don't have this flag.
- **GraphQL:** The last value is the first message of the subscription.
- **Wildcards:** The last value of every matching topic is sent.
- **OPC UA and BACnet servers:** They now also show the values of topics that others use already. Before, these stayed empty or zero until the next change.
- **Loggers:** They don't get the last value, because they could write it twice.
- **Driver not connected:** New clients get the last value with its original times and the status `Uncertain_LastUsableValue`. When the driver is connected again, they get it once more with its real status.
- **OPC UA node without a value:** When a node turns bad and has no value anymore, new clients get the last value with this bad status.
- **Status in the OPC UA server:** It now shows the real status of a value, for example `Uncertain_LastUsableValue`. Before, everything that is not good was `Bad`.
- **Turn it off:** `LastValueEnabled: false` on the MQTT or GraphQL server, for clients that treat every message as a change.

See [The first value of a subscription](doc/topics.md#the-first-value-of-a-subscription) for details.

### GraphQL reads and writes are always answered

A failed read of a PLC4X address returned an empty value, for example after a Modbus timeout, or the query was never answered. See [issue 4](https://github.com/vogler75/automation-gateway/issues/4).

- **Failed reads:** The value is null and the response now contains the reason in `errors`, for all drivers. Some client libraries report every response with `errors` as a failure. The log shows one warning instead of a stack trace.
- **Batches with PLC4X:** `NodeValues` now also reads and writes several PLC4X addresses. Before, it was refused or not answered. One unreadable address does not affect the others.
- **PLC4X writes:** A write that the device rejects now returns `false` with the reason. Before, it returned `true`.
- **Modbus units that don't answer:** A read or write that follows an unanswered one waits for it. If the error says that it was still waiting, it is no longer sent to the device later. Other writes without an answer in time can still be executed.
- **Dates and durations:** They can now be read as text from PLC4X. OPC UA values of the type `DateTime` and arrays can be read too. Before, such queries were not answered.
- **OPC UA:** An invalid node ID in `NodeValues` no longer fails the other nodes. A read ends one second after `RequestTimeout` if the server is not reachable, also while a client browses. `ServerInfo` is answered too in this case.
- **MQTT writes:** They return `false` with the reason if the driver is not connected or the topic is invalid.
- **`BrowseNode` and `FindNodes`:** They also report the reason in `errors`. Before, they returned an empty list when a node could not be browsed, for example an unknown one. `FindNodes` still returns what it has found if only a part could not be browsed.

See [Single reads and writes](doc/plc4x.md#single-reads-and-writes) for details.

### Arrays have the same form everywhere and can be written

Arrays of OPC UA nodes were an unreadable text in many places, could not be logged by some loggers, and could not be written. See [issue 23](https://github.com/vogler75/automation-gateway/issues/23).

- **Form:** An array is a JSON array, and a matrix has nested arrays. With `:json` it is a real array in the value, with `:value`, in GraphQL and in the databases it is the JSON text, for example `[1,2,3]`.
- **Writes:** MQTT and GraphQL accept a JSON array for nodes with an array. The elements are converted to the type of the node, and an error names the position of the wrong element.
- **OPC UA server:** Its nodes now have real arrays, and clients can write them.
- **`ByteString`:** The value is now Base64, also if it is not an array. Before, it was an internal text such as `ByteString{bytes=[1, 2, -1]}`, which could not be written back.
- **PLC4X:** Addresses with a range, for example `holding-register:1[0..9]:INT`, now deliver all elements. Before, it was only the first one. If you need only this one, use an address without a range.
- **IoTDB:** A series keeps the type of its first value. If it already contains numbers, for example the first elements of a PLC4X array, delete it. Otherwise the arrays are skipped, and the log shows it. Such values no longer stop the logger.
- **OpenSearch:** A request that is too large for the server, for example with large arrays, is sent in smaller parts. Before, it was repeated forever.
- **MySQL:** New tables have space for long texts. In existing tables texts are cut after 64 KB, see [Column sizes](doc/databases.md#column-sizes).

See [Arrays](doc/opcua.md#arrays) for details.

### OPC UA structures are JSON objects

**The form of these values changes.** Before, a structure was an internal text such as `ExtensionObject[body=ByteString[bytes=[1, 2, 3]], ...]`. Check clients and queries that used this text. See [issue 23](https://github.com/vogler75/automation-gateway/issues/23).

- **Form:** A structure is a JSON object with the names of its fields, for example `{"Low":0.5,"High":10.0}`. With `:json` it is a real object in the value, with `:value`, in GraphQL and in the databases it is the JSON text. Nested structures, arrays of structures, optional fields and unions are supported. Enumerations are numbers.
- **Types:** The driver reads them from the server when the first value of a type arrives, also from the type dictionaries of older servers. There is nothing to configure. After a new session they are read again.
- **Unknown types:** They are an object with `EncodingId` and the content in Base64 as `Body`. The log shows one warning for each type.
- **Writes:** Structures still can't be written. The error now says so.

See [Structures](doc/opcua.md#structures) for details.

### Events and alarms of OPC UA servers

The OPC UA driver can now subscribe to events and alarms, and alarms can be acknowledged and confirmed. See [issue 23](https://github.com/vogler75/automation-gateway/issues/23).

- **Topics:** `opc/line1/event/i=2253` delivers the events of the server, and other nodes work in the same way. MQTT, GraphQL, loggers and `SubscribeOnStartup` use the same topic. Every event is a JSON object with the names from the OPC UA specification, for example `Message`, `Severity` and `ActiveState`.
- **Active alarms:** After a new subscription and after a new session the driver asks the server for the current state of its alarms. So events can be repeated, with the same `EventId`.
- **GraphQL:** The subscription `NodeEvents` and the mutations `AcknowledgeCondition`, `ConfirmCondition` and `RefreshConditions` are new. Everyone who can write with GraphQL can also acknowledge alarms.
- **Loggers:** Events of a node with the same time are all stored. For this JDBC, InfluxDB and IoTDB loggers move the source time of the further ones by microseconds or milliseconds. Existing tables need no change. Neo4j keeps only the last event.
- **OPC UA and BACnet servers:** They show the last event as text. They don't forward it as an event.
- **Names of MQTT topics:** A topic such as `opc/line1/event/x` was an ordinary name until now, and clients could exchange messages on it. Now it belongs to the driver. Use another name for your own messages.

Additional fields of your own event types, filters and wildcards are not supported. See [Events and alarms](doc/opcua.md#events-and-alarms) for details.

### The gateway stops in order, also in Docker

`docker stop` had no effect, and Docker killed the container after 10 seconds. See [issue 1](https://github.com/vogler75/automation-gateway/issues/1).

- **Docker:** The gateway now gets the signals, so `docker stop` normally needs less than a second. Ctrl+C also works for a container without a terminal.
- **Order:** The drivers stop first, then the loggers and then the servers. This also applies without Docker. It takes at most about 8 seconds, even if a device or database does not answer.
- **Values in memory:** Loggers with `QueueType: MEMORY` now have up to 3 seconds to write their queue, and the log shows how many values are lost. The Kafka logger waits until the brokers have confirmed the last values.
- **Log:** The messages of the shutdown are no longer cut off.
- **Exit code:** It is 143 after `docker stop`, before it was 137.

See [Operations](doc/operations.md#stop-the-gateway) for details.

### OPC UA history

The gateway can read the history of an OPC UA server. See [issue 23](https://github.com/vogler75/automation-gateway/issues/23) and [History](doc/opcua.md#history).

- **GraphQL:** The new query `NodeHistory` reads the values of a node for a time range from the OPC UA server itself. `QueryHistory` still reads from a logger.
- **Gaps in the loggers:** With `FillGaps: true` in `HistoryParameters` the driver reads the values that were missed during a connection loss and gives them to the loggers, but not to other clients. It is off by default.
- **Loggers:** With `FillGaps` a logger decides whether it takes such values. MQTT and Kafka loggers don't by default, because the values come after newer ones. IoTDB refuses values that are older than its TTL, and the logger now skips them.
- **Values after a connection loss:** When the server had ended the subscription in the meantime but kept the session, no more values arrived. The driver now subscribes again.
