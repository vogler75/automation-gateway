# Automation Gateway database loggers

Use the [application matrix](configuration.md) to select a distribution. Every example assumes a driver named `line1` and uses its OPC UA server time as a test point. Replace addresses and supply local credentials before deploying. Enable only the destinations you intend to use. See [logger queues](logging.md) for buffering.

## Arrays

All database loggers write an array as JSON text, for example `[1,2,3]`, to the column or field for texts. The one for numbers stays empty. Neo4j stores the arrays of MQTT drivers as lists if their elements allow it. The history in GraphQL returns the same text. To log single elements, select their nodes if the OPC UA server offers them. [Structures](opcua.md#structures) are written in the same way, as the text of a JSON object.

A large array needs much space with every change, so use a longer sampling interval or a separate logger for it. CrateDB rejects texts of more than 32,766 bytes, which are then skipped and logged.

## Events

Loggers write an [event](opcua.md#events-and-alarms) like a structure, as JSON text in the column or field for texts. Use the event topic in `Logging`, for example `opc/line1/event/i=2253`.

Several events of a node can have the same time, but JDBC tables, InfluxDB and IoTDB keep only one value for each node and time. So the logger moves the source time of the further events to the next free microsecond, and with InfluxDB, IoTDB and CrateDB to the next free millisecond. The order is kept, and `Time` in the JSON text stays exact. An event that the server [repeats](opcua.md#active-alarms) keeps its time, so it is stored only once.

- **High rates:** With more events of a node than free times, for example more than 1,000 per second with InfluxDB, the stored times run ahead of the real ones. Use `Time` in the JSON text then.
- **Limits:** A logger remembers the last 10,000 events. If the server repeats an older event, or after a restart of the gateway, an event can meet another one with the same time. JDBC databases then mostly ignore the new one, InfluxDB, IoTDB and QuestDB replace the old one.
- **Your own JDBC tables:** The column for the source time needs a resolution of microseconds, for example `timestamp(6)` with MySQL. Otherwise events with nearly the same time can still collide. The tables that the logger creates have it.
- **Neo4j** keeps only the last value of a node, so only the last event. Use another logger for a history of events.
- **OpenSearch, Kafka and MQTT** keep all events, and also the repeated ones.
- **Imply** keeps them if the data source has no rollup.

## Values from the history

After a connection loss an OPC UA driver can [fill the gap](opcua.md#fill-gaps-in-the-loggers) from the history of its server. The loggers then get values that are older than the ones they have written already, and sometimes a value that they have written before.

- **JDBC tables, InfluxDB and IoTDB** keep one value for each node and source time, so the same value twice makes no difference. HSQLDB logs it as a skipped value. A table of your own without such a key gets a second row.
- **QuestDB, InfluxDB and IoTDB** have to sort older values into existing data, which needs more resources than new ones.
- **InfluxDB and IoTDB** refuse values that are older than the retention period or the TTL, the loggers skip them.
- **OpenSearch and Imply** store the same value twice. OpenSearch uses the index of the current month, also for values of the month before.
- **Neo4j** gets no values from the history.

Set `FillGaps: false` on a logger that should not get them.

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

### Rejected values and connection problems

- **Rejected values:** When the database rejects values because of their content, for example a text that is too long, the logger skips only these values and writes the rest of the block. The log shows the topic, the source time and the reason of the first 10 values within a minute, and after that the number of the others.
- **Same key:** The table keeps one value for each system, node and source time. With PostgreSQL, MySQL and CrateDB further values are ignored without a message. HSQLDB rejects them, and the logger skips them and logs the first one within a minute and the number of the others. QuestDB keeps the last value.
- **Connection problems:** The logger connects again and repeats the values that are not written yet. A server that has become read-only counts as a connection problem.
- **Other problems:** After a deadlock, a timeout or a full disk the logger repeats the values until it works. New values wait in the [queue](logging.md#logger-queues-and-backpressure).
- **Unclear errors:** Some errors don't tell whether the value or the database is the reason, for example a missing permission or a connection that the server closes because a text is too long. The logger tries such a value again after it has written others. If the value still fails while others are written, two times or three times for a closed connection, it is skipped and logged. As long as nothing can be written, for example because the table is missing, no value is skipped.

MySQL shortens texts that are too long instead of rejecting them. `NaN` and infinite numbers are written as text to the string column. For PostgreSQL zero characters in texts are replaced, because the database refuses them.

### Column sizes

New tables have space for a status of 255 characters. System and node ID can have 1000 characters. MySQL allows only 250 and 500 characters with its default character set, because the size of a key is limited. PostgreSQL and SQL Server also limit the size of a key, so very long names can be rejected although they fit into the columns.

Tables of version 1.38 or older have only 30 characters for the status, and with HSQLDB also for system and node ID. The logger does not change existing tables. It keeps working with them, but skips values that don't fit. Names such as `Uncertain_NoCommunicationLastUsableValue` need 40 characters. Change the table once, with the name from `SqlTableName`:

```sql
-- PostgreSQL and TimescaleDB
ALTER TABLE measurements ALTER COLUMN status TYPE character varying(255);

-- MySQL
ALTER TABLE measurements MODIFY status varchar(255);

-- Microsoft SQL Server
ALTER TABLE measurements ALTER COLUMN status varchar(255) NULL;

-- HSQLDB
ALTER TABLE measurements ALTER COLUMN sys SET DATA TYPE varchar(1000);
ALTER TABLE measurements ALTER COLUMN nodeid SET DATA TYPE varchar(1000);
ALTER TABLE measurements ALTER COLUMN status SET DATA TYPE varchar(255);
```

QuestDB, CrateDB and RisingWave have no such limits and need no change.

New MySQL tables have a `longtext` column for the string value. In older tables it is `text`, which shortens texts after 64 KB, for example large [arrays](#arrays). Change it once if you need longer ones:

```sql
ALTER TABLE measurements MODIFY stringvalue longtext;
```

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

Version 1 is the default. Use `Database` (default `test`), `Username` and `Password` for v1. For v2 set `Org` and `Bucket`, and either `Token` or `Username` and `Password`. Leave `Username` empty to use the token, because username authentication takes precedence. Use `Measurement` to override the v2 measurement name.

Both versions default to a measurement named for the driver system. Check tags `tag`, `address` and `status`. Numeric values go to `value` and other values to `text`. Check both fields when investigating missing samples. Both logger classes implement history queries. Verify reads against your chosen measurement and tag mapping.

`NaN` and infinite numbers are written as text to the field `text`, because InfluxDB does not accept them as numbers.

### InfluxDB outages and rejected values

- **Outage:** When InfluxDB is not reachable, does not answer in time or reports an error of its own, the logger keeps the values and repeats them until it works. The pause between two attempts grows up to 10 seconds. If the server demands a longer one with `Retry-After`, the logger waits up to 60 seconds. New values wait in the [queue](logging.md#logger-queues-and-backpressure). InfluxDB can also be started after the gateway.
- **Wrong settings:** A wrong token, a missing bucket or a missing organization also keep the values. The log shows each kind of error at most once a minute. For v1 the logger creates a missing database again.
- **Rejected values:** When InfluxDB rejects values, for example because the field has another type or the time is outside the retention period, the logger skips only these values and writes the others. The log shows the topic, the source time and the reason of the first 10 values within a minute, and after that the number of the others.
- **Too large requests:** A block that the server refuses because of its size is sent in smaller parts. If this happens often, reduce `BlockSize`.
- **Unclear errors:** A value can also be the reason for a closed connection, an internal error or a refusal by a proxy. The logger skips such a value after it has failed at least 20 more times while others were written, which takes 20 seconds or longer. As long as nothing can be written, no value is skipped. The high number is there because a server or load balancer can also fail now and then without a relation to the value.

The logger can send a value more than once. This makes no difference in InfluxDB, because the same point is only stored once.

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

IoTDB keeps the data type of the first value for each series. A later value with another type, for example an [array](#arrays) after a number, can not be written. The logger skips only such values and logs the first 10 within a minute, and after that the number of the others. Delete the series to start with the new type.

If the database has a TTL, IoTDB also refuses values that are older, for example from the [history](#values-from-the-history) or from a queue that had to wait for a long time. They are skipped and logged in the same way.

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

Values with large [arrays](#arrays) can make a request larger than OpenSearch or a proxy allows. If it answers with the status 413, the logger sends the block in smaller parts, and skips and logs a value that is too large on its own. Reduce `BlockSize` if this happens often, or if the connection is closed without an answer.

### Imply event ingestion

Supply the API hostname without the scheme. The logger builds HTTPS URLs under the project and uses the connections, jobs and events APIs. Verify the connection name, target data source and API key permissions before enabling it. Check ingestion on the destination using the source timestamp. Reduce `BlockSize` when you log large arrays, because the logger repeats a block that the API refuses.
