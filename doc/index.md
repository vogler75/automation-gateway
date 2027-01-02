# Automation Gateway manual

Automation Gateway (Frankenstein) connects industrial data sources to clients and storage. A **driver** connects to a source. A **server** accepts client connections. A **logger** subscribes to selected values and writes them to a destination.

## Automation Gateway connections

~~~text
Data sources               Automation Gateway       Destinations

OPC UA servers ----+       +----------------+       +--> Client applications
MQTT brokers ------+------>| Topic routing  |-------+--> MQTT and Kafka
PLCs via PLC4X ----+       +----------------+       +--> Databases
~~~

The arrows follow live measurements. Clients can also send writes back to supported sources. PLC connections require the PLC4X distribution.

## Plan a gateway installation

- [Build, start and verify a local gateway](getting-started.md)
- [Choose an application and configure YAML, JSON and environment variables](configuration.md)
- [Understand subscriptions, topic syntax and message payloads](topics.md)

## Connect data sources and clients

- [OPC UA client, monitoring and integrated OPC UA server](opcua.md)
- [MQTT broker connections, virtual topics and Sparkplug B](mqtt.md)
- [PLC4X addresses, polling and Modbus](plc4x.md)
- [GraphQL authentication, queries, subscriptions and OPC UA schemas](graphql.md)
- [BACnet/IP objects, discovery and write-back](bacnet.md)

## Forward and store data

- [Logger subscriptions, queues, MQTT publishing and Kafka](logging.md)
- [JDBC, InfluxDB, IoTDB, Neo4j, OpenSearch and Imply](databases.md)

## Maintain the gateway

- [Dashboard: state, throughput, errors and log messages in the browser](dashboard.md)
- [Change the configuration of a running gateway, upload a file](configuration-api.md)
- [Deployment precautions, diagnostics and migration](operations.md)
- [Architecture, development, Docker and native builds](development.md)
- [Tests: what they cover, how to run and write them, and checks before a release](test-plan.md)

## Example data flow

For a Modbus temperature sensor, run `app-plc4x` and configure `Drivers.Plc4x` with `Id: line1`. A BACnet server and an InfluxDB logger can both subscribe to `plc/line1/node/holding-register:1:INT`. The driver polls the PLC, the server updates an object, and the logger writes samples. A historian is optional. For historical queries, configure a logger that implements history reads.
