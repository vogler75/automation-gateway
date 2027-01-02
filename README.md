# Frankenstein Automation Gateway

Automation Gateway connects OPC UA servers, MQTT brokers and industrial controllers to the applications that use their data. Configure a source once, then share live readings with dashboards, control systems and databases.

[Quickstart](doc/getting-started.md) · [Manual](doc/index.md) · [Configuration reference](doc/configuration.md) · [Build from source](source/README.md)

![OPC UA servers, MQTT brokers and PLCs send updates through Automation Gateway to client applications, message streams and databases.](images/Automation-Gateway.png)

## What you can do

- **Read machine data over MQTT.** Subscribe to an [OPC UA node or PLC register](doc/topics.md) using a virtual topic. Clients that request the same topic share an upstream subscription.
- **Build a dashboard with GraphQL.** [Browse OPC UA nodes](doc/graphql.md), read values and quality codes, subscribe to changes over WebSocket and query stored history.
- **Bring different systems into one view.** Expose selected values through the [integrated OPC UA server](doc/opcua.md) or map them to [BACnet/IP objects](doc/bacnet.md) for building automation.
- **Forward and store changes.** Publish to [MQTT or Kafka](doc/logging.md), or write to [JDBC databases, InfluxDB, IoTDB, Neo4j, OpenSearch and Imply](doc/databases.md).
- **See what the gateway does.** The [dashboard](doc/dashboard.md) shows connections, throughput, lost values and log messages in the browser.
- **Write back to equipment.** When the driver and device support writes, clients can update a setpoint through the gateway. Review [access controls](doc/operations.md) before connecting writable equipment.

## Try it locally

With JDK 21 installed, follow the [quickstart](doc/getting-started.md) to start the authenticated GraphQL API and check its health. You can run this first test without a PLC, broker or database.

## Dashboard

Every GraphQL server offers a web page on `/ui/`, for example `http://127.0.0.1:4000/ui/`. It is on by default and needs a login. The user is `admin` with the password from `ADMIN_PASSWORD`, or `changeme` if that is not set. See [Dashboard](doc/dashboard.md).

![Overview page of the dashboard with connected components, values per second and the data flow.](images/Dashboard.png)

## Available connectors

Across the **Standard** (`app`) and **PLC4X** (`app-plc4x`) distributions, Automation Gateway offers **3 inbound drivers, 4 server interfaces and 8 outbound loggers**. See the [configuration reference](doc/configuration.md) for the exact YAML keys.

### Inbound drivers

| Connector | Data sources | Standard | PLC4X |
| --- | --- | :---: | :---: |
| [OPC UA](doc/opcua.md) | OPC UA servers on PLCs, machines and SCADA systems | ✅ | ✅ |
| [MQTT](doc/mqtt.md) | External MQTT brokers | ✅ | ✅ |
| [Apache PLC4X](doc/plc4x.md) | Siemens S7, Modbus and simulated devices | ❌ | ✅ |

### Outbound interfaces for clients

| Server | What clients can do | Standard | PLC4X |
| --- | --- | :---: | :---: |
| [MQTT](doc/mqtt.md) | Subscribe to virtual topics and publish writes | ✅ | ✅ |
| [OPC UA](doc/opcua.md) | Browse and monitor values from multiple sources | ✅ | ✅ |
| [GraphQL](doc/graphql.md) | Query values and history, run mutations and subscribe to changes | ✅ | ✅ |
| [BACnet/IP](doc/bacnet.md) | Access gateway values as BACnet objects | ✅ | ✅ |

The tables follow the flow of measurements. Clients can also send writes back to supported sources. BACnet/IP is available only as a server.

### Outbound loggers for publishing and storage

Loggers automatically forward or store updates from selected topics, even when no clients are connected.

| Connector | Destination | Standard | PLC4X |
| --- | --- | :---: | :---: |
| [MQTT](doc/logging.md) | External MQTT brokers | ✅ | ✅ |
| [Apache Kafka](doc/logging.md) | Kafka topics (producer only) | ✅ | ✅ |
| [JDBC](doc/databases.md) | SQL databases | ✅ | ✅ |
| [InfluxDB](doc/databases.md) | InfluxDB 1.x and 2.x time-series databases | ✅ | ✅ |
| [Apache IoTDB](doc/databases.md) | Industrial time-series database | ✅ | ✅ |
| [Neo4j](doc/databases.md) | Graph database | ✅ | ✅ |
| [OpenSearch](doc/databases.md) | Search and analytics indices | ✅ | ✅ |
| [Imply](doc/databases.md) | Real-time analytics | ✅ | ✅ |

### Supported JDBC databases

Both distributions bundle the PostgreSQL JDBC driver for **PostgreSQL**, **TimescaleDB**, **QuestDB** and **RisingWave**. For QuestDB and RisingWave, set [`SqlDbType`](doc/databases.md) to match the database.

The Standard distribution also bundles drivers for **MySQL**, **Microsoft SQL Server**, **HSQLDB** and **CrateDB**. The PLC4X distribution bundles only the PostgreSQL JDBC driver.

## How data flows

Suppose a Modbus register holds a tank temperature. Configure a PLC4X driver named `line1` and select the topic `plc/line1/node/holding-register:1:INT`. A BACnet controller can read the temperature as an Analog Value while an InfluxDB logger records changes from the same subscription.

![OPC UA, MQTT and PLC4X drivers publish data points on the Vert.x event bus. Servers expose live values and loggers forward selected updates.](images/Architecture-Overview.png)

The gateway routes live updates by topic. Each data point carries a value, status and timestamps. For historical queries, configure a logger that supports history reads, or read the [history of the OPC UA server](doc/graphql.md#read-the-history-of-the-opc-ua-server) itself.

## Project resources

[Release notes](CHANGELOG.md) · [Architecture and packaging](doc/development.md) · [YAML schema](doc/yaml-json-schema.json) · [Docker Hub](https://hub.docker.com/r/rocworks/automation-gateway) · [Project blog](https://www.rocworks.at/wordpress/?cat=39) · [Video tutorial](https://youtu.be/1xL89R0NBsk?si=6rXNbYKleGygzCui) · [License](LICENSE)
