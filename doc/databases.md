# Automation Gateway database loggers

Use the [application matrix](configuration.md) to select a distribution. Every example assumes a driver named `line1` and uses its OPC UA server time as a test point. Replace addresses and supply local credentials before deploying. Enable only the destinations you intend to use. See [logger queues](logging.md) for buffering.

## JDBC and SQL databases

```yaml
Loggers:
  Jdbc:
    - Id: history
      Url: "jdbc:postgresql://db.example.org:5432/plant"
      Username: gateway
      Password: "replace-locally"
      SqlTableName: measurements
      SqlCreateTable: true
      Logging:
        - Topic: "opc/line1/node/i=2258"
```

The standard application includes drivers for PostgreSQL, MySQL, Microsoft SQL Server, HSQLDB and CrateDB. The PLC4X application explicitly includes PostgreSQL. Use the PostgreSQL driver for TimescaleDB. Manage hypertables and retention separately.

The logger selects statements from JDBC product metadata. For PostgreSQL-compatible servers with different dialects set `SqlDbType` explicitly.

| Destination | URL example | SqlDbType |
| --- | --- | --- |
| PostgreSQL or TimescaleDB | `jdbc:postgresql://db:5432/plant` | Omit |
| QuestDB | `jdbc:postgresql://db:8812/qdb` | `QuestDB` |
| RisingWave | `jdbc:postgresql://db:4566/dev` | `RisingWave` |

`SqlTableName` defaults to `frankenstein`. `SqlCreateTable` defaults to true. Pre-create the table and disable creation if the account lacks DDL permissions. Check for new rows by system, node and source time.

### Custom JDBC statements and history

`SqlCreateStatements` is an array of SQL strings. `SqlInsertStatement` uses eight positional parameters in order. Bind system, node ID or resolved path, browse path or node, source timestamp, server timestamp, numeric value, string value and status. One of the two value columns is null.

`SqlQueryStatement` receives system, node ID, start timestamp and end timestamp. Return source time, server time, numeric value, string value and status in that order. Check [QueryHistory](graphql.md) with the logger ID. The JDBC SQL executor also accepts client-supplied SQL. Limit the account to necessary tables and operations.

## InfluxDB 1.x and 2.x

```yaml
Loggers:
  InfluxDB:
    - Id: influx
      Version: 2
      Url: "http://localhost:8086"
      Org: example
      Bucket: plant
      Token: "replace-locally"
      Logging:
        - Topic: "opc/line1/node/i=2258"
```

Version 1 is the default. Use `Database` (default `test`), `Username` and `Password` for v1. For v2 token authentication leave `Username` empty because username authentication takes precedence. Set `Org`, `Bucket` and `Token`. Use `Measurement` to override the v2 measurement name.

Both versions default to a measurement named for the driver system. Check tags `tag`, `address` and `status`. Numeric values go to `value` and other values to `text`. Check both fields when investigating missing samples. Both logger classes implement history queries. Verify reads against your chosen measurement and tag mapping.

## Apache IoTDB and Neo4j

```yaml
Loggers:
  IoTDB:
    - Id: timeseries
      Host: localhost
      Port: 6667
      Database: root.gateway
      Username: gateway
      Password: "replace-locally"
      Logging:
        - Topic: "opc/line1/node/i=2258"
  Neo4j:
    - Id: graph
      Url: "bolt://localhost:7687"
      Username: neo4j
      Password: "replace-locally"
      Schemas:
        - System: line1
          RootNodes: ["i=2253"]
      Logging:
        - Topic: "opc/line1/node/i=2258"
```

IoTDB uses a hierarchical database prefix, default `root.gateway`. Inspect the system subtree for value, server time and status. The history reader uses system and normalized node identifiers. Verify the device path when using browse subscriptions.

Neo4j maps OPC UA nodes and MQTT paths into a graph. `Schemas` requests an OPC UA structure from selected roots. `Logging` selects changing values independently. Check `OpcUaNode` and `HAS` relationships or `MqttNode` and `MqttValue` nodes. Use a time-series logger alongside Neo4j for historical queries.

## OpenSearch and Imply

Both `app` and `app-plc4x` support OpenSearch and Imply. Set the destination details and change `Enabled` to `true` for each logger you want to run. To log a [PLC4X register](plc4x.md) in `app-plc4x`, replace the example OPC UA topic with a topic such as `plc/line1/node/holding-register:1:INT`.

```yaml
Loggers:
  OpenSearch:
    - Id: search
      Enabled: false
      Host: "http://localhost"
      Port: 9200
      Index: plant
      Logging:
        - Topic: "opc/line1/node/i=2258"
  Imply:
    - Id: analytics
      Enabled: false
      Host: "organization.region.provider.api.imply.io"
      ProjectId: example
      ConnectionName: gateway
      DataSource: measurements
      ApiKey: "replace-locally"
      Logging:
        - Topic: "opc/line1/node/i=2258"
```

### OpenSearch monthly indices

Use a host including the scheme and supply `Port` separately. Configure `Username` and `Password` as required. The logger uses bulk indexing and appends the current year and month to `Index`. Look for `plant-YYYY-MM`. Account for rollover when configuring permissions and searches.

### Imply event ingestion

Supply the API hostname without the scheme. The logger builds HTTPS URLs under the project and uses the connections, jobs and events APIs. Verify the connection name, target data source and API key permissions before enabling it. Check ingestion on the destination using the source timestamp.
