# Frankenstein Automation Gateway

Automation Gateway connects OPC UA servers, MQTT brokers and industrial controllers to the applications that use their data. Configure a source once, then share live readings with dashboards, control systems and databases.

[Quickstart](doc/getting-started.md) · [Manual](doc/index.md) · [Configuration reference](doc/configuration.md) · [Build from source](source/README.md)

![OPC UA servers, MQTT brokers and PLCs send updates through Automation Gateway to client applications, message streams and databases.](images/Automation-Gateway.png)

## What you can do

- **Read machine data over MQTT.** Subscribe to an [OPC UA node or PLC register](doc/topics.md) using a virtual topic. Clients that request the same topic share an upstream subscription.
- **Build a dashboard with GraphQL.** [Browse OPC UA nodes](doc/graphql.md), read values and quality codes, subscribe to changes over WebSocket and query stored history.
- **Bring different systems into one view.** Expose selected values through the [integrated OPC UA server](doc/opcua.md) or map them to [BACnet/IP objects](doc/bacnet.md) for building automation.
- **Forward and store changes.** Publish to [MQTT or Kafka](doc/logging.md), or write to [JDBC databases, InfluxDB, IoTDB, Neo4j, OpenSearch and Imply](doc/databases.md).
- **Write back to equipment.** When the driver and device support writes, clients can update a setpoint through the gateway. Review [access controls](doc/operations.md) before connecting writable equipment.

## Try it locally

With JDK 21 installed, follow the [quickstart](doc/getting-started.md) to start the authenticated GraphQL API and check its health. You can run this first test without a PLC, broker or database.

Choose the distribution that matches your sources and destinations.

| Distribution | Use it for |
| --- | --- |
| `app` | OPC UA and MQTT sources, with the full selection of database loggers including OpenSearch and Imply |
| `app-plc4x` | OPC UA and MQTT plus [PLC4X](doc/plc4x.md) connections to Siemens S7 and Modbus devices |

Both distributions serve GraphQL, MQTT, OPC UA and BACnet/IP clients. See the [component matrix](doc/configuration.md) for the exact logger and driver combinations.

## How data flows

Suppose a Modbus register holds a tank temperature. Configure a PLC4X driver named `line1` and select the topic `plc/line1/node/holding-register:1:INT`. A BACnet controller can read the temperature as an Analog Value while an InfluxDB logger records changes from the same subscription.

![OPC UA, MQTT and PLC4X drivers publish data points on the Vert.x event bus. Servers expose live values and loggers forward selected updates.](images/Architecture-Overview.png)

The gateway routes live updates by topic. Each data point carries a value, status and timestamps. For historical queries, configure a logger that supports history reads.

## Project resources

[Architecture and packaging](doc/development.md) · [YAML schema](doc/yaml-json-schema.json) · [Docker Hub](https://hub.docker.com/r/rocworks/automation-gateway) · [Project blog](https://www.rocworks.at/wordpress/?cat=39) · [Video tutorial](https://youtu.be/1xL89R0NBsk?si=6rXNbYKleGygzCui) · [License](LICENSE)
