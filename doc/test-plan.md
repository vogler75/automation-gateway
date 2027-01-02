# Tests and test plan

This page describes what the automated tests cover, how to run them, how to write new ones, and what has to be checked by hand before a release.

| Kind of test | Command in `source/` | What it uses | Duration |
| --- | --- | --- | --- |
| [Regular tests](#regular-tests), 497 in version 1.39 | `./gradlew test` or `build` | Simulated devices, servers and brokers in the test process | About 7 minutes for the full build |
| [Native tests](#native-integration-suite), 9 | `./gradlew :test:nativeTest` | The finished native executables with local services | About 1 minute, plus the native builds |
| [Checks by hand](#checks-with-real-servers) | See below | Real databases, brokers and devices | Depends on the destination |

No automated test needs a PLC, Docker, an external service or a password. Gradle only downloads its libraries. Run Gradle from `source/` with JDK 21. On Windows substitute `.\gradlew.bat` for `./gradlew`.

There is no build server yet. Run the regular tests before every push.

## Regular tests

```sh
./gradlew build                                      # all modules with their tests
./gradlew :lib-core:test                             # one module
./gradlew :lib-core:test --tests "*OpcUaEventTest"   # one class
./gradlew :lib-core:test --tests "*MqttLoggerTest" --rerun   # again, even without changes
```

The report is in `source/<module>/build/reports/tests/test/index.html`. Gradle skips tests whose code has not changed, `--rerun` runs them anyway. The task excludes the JUnit tag `native`.

### What they cover

| Area | Test classes | Main questions |
| --- | --- | --- |
| OPC UA driver | `OpcUaDriverTest`, `OpcUaDriverWriteTest`, `OpcUaValueConverterTest` | Do wildcards deliver the right nodes? Do subscriptions come back after a connection loss? Is every value written with the type of its node, or refused with the reason? |
| OPC UA arrays, structures, events | `OpcUaArrayTest`, `OpcUaStructureTest`, `OpcUaEventTest` | Do they reach MQTT, GraphQL and the loggers as JSON, completely and in order? Can alarms be acknowledged? |
| OPC UA history | `OpcUaHistoryTest`, `OpcUaGapFillerTest` | Is a time range read completely? Do loggers get the values of a connection loss once, and other clients not at all? |
| PLC4X driver | `Plc4xDriverTest`, `Plc4xRequestTest` | Do S7 and Modbus values arrive and follow changes? Does one unreadable address or dead device leave the others alone? |
| MQTT driver and server | `MqttDriverTest`, `MqttTlsTest`, `MqttServerQosTest`, `MqttServerSubscribeTest` | Are messages acknowledged and delivered with the requested QoS? Does TLS check the certificate? |
| GraphQL and monitoring | `GraphQLFailureTest`, `GraphQLSubscriptionTest`, `MonitoringTest`, `ConnectionStatusTest` | Does every query get an answer, also when the device is gone? Do `/ready` and `/metrics` follow the connections? Do error texts hide passwords? |
| Dashboard | `DashboardTest`, `DashboardFilesTest`, `DashboardSamplerTest`, `ComponentEndpointTest`, `AuthRefreshTest` | Is the page served with its security headers, and no data without a login? Are rates right, also after a component was replaced? Do endpoints and messages hide passwords? Does a login end after 12 hours? |
| Configuration in the dashboard | `DashboardConfigTest`, `ConfigJsonSchemaTest` | Is it off without the option or a safe password? Can only administrators use it, and no page of another site? Are tokens refused that are from another server, from before a new password, or from a user who was removed or has signed out? Are changes that are not saved known? Does the server of the page answer before it starts again, and is the old configuration used if the new one fails? Does the JSON schema describe all types and the keys of all examples? |
| Subscriptions and last values | `DriverBaseTest`, `TopicSubscriberTest`, `LastValueTest`, `OpcUaLastValueTest`, `TopicTest` | Are failed topics tried again? Does a new client get the current value once, and never an old one after a newer one? |
| Logger queues | `LoggerQueueDiskTest`, `LoggerQueueCodecTest`, `LoggerBaseTest`, `LoggerPublisherTest`, `UniqueEventTimesTest` | Do values survive a restart? What happens when the queue is full or damaged? Are files of version 1.38.1 converted? |
| Loggers | `JdbcLoggerTest`, `InfluxDBLoggerTest`, `IoTDBLoggerTest`, `Neo4jLoggerTest`, `OpenSearchLoggerTest`, `MqttLoggerTest`, `KafkaLoggerTest` | Are values kept while the destination is down? Does one rejected value leave the others alone? |
| BACnet server | `BacNetServerTest`, `BacNetGatewayObjectsTest` | Are refused topics tried again? How are arrays, structures and events shown? |
| Changes while running | `ComponentHandlerTest` | Can components be created, changed, enabled, disabled and deleted, with a clear error if this fails? Is nothing left of a stopped one? Are operations of one component done in their order? |
| Restart of a driver | `DriverRestartTest` | Do MQTT and GraphQL clients, servers and loggers get each value once after a driver was disabled and enabled, updated or created again? Are clients forgotten that left in the meantime? |
| Configuration API and upload page | `ConfigApiTest`, `WebConfigTest`, `ConfigListenersTest`, `ConfigFileTest`, `ConfigSecretsTest` | Is nothing possible without the login of an administrator, or from the page of another site? Are failures not `ok`? Are secrets never shown, kept in updates, and not sent to another address? Are many logins at the same time limited? Is the file replaced completely or not at all, in its format and with its permissions? |
| Start and stop | `GatewayShutdownTest`, `ComponentLoggerTest` | Does SIGTERM stop a real gateway process in order and in time, without losing queued values? |

Imply has no test of its own in this suite, only in the native one. Neo4j and IoTDB are tested without a server, so their [check by hand](#checks-with-real-servers) matters more.

### Simulated devices and servers

Use these in new tests instead of a mock where possible. They speak the real protocol, and the tests can make them fail.

| Helper | What it simulates |
| --- | --- |
| `TestOpcUaServer` (lib-core) | An OPC UA server based on Milo with own variables, limits and failures |
| `TestHistory` (lib-core) | The history of that server in memory, with continuation points |
| `FakeModbus`, `FakeS7` (lib-plc4x) | Devices that can be switched off, on again and muted, with single units or data blocks missing |
| `LoggerTestEndpoints`, `KafkaTestBroker` (test) | Recording destinations for the native tests |

`JdbcLoggerTest` uses the in-memory database HSQLDB. The InfluxDB and OpenSearch tests use small HTTP servers.

### Writing a test

- Put it under `src/test/kotlin` of the module. Name it after the behavior, for example `` `a dead unit doesn't spoil the values of the others` ``.
- For a bug fix, check that the test fails without the fix. Otherwise it proves nothing.
- Let servers choose their port with port 0 and ask for the result. A port that was free a moment ago can be taken.
- Wait for a condition with a time limit, not for a fixed time. A busy computer can be many times slower.
- Run a new test several times with `--rerun`, if it depends on time or connections also while the computer is busy. If it fails now and then, look for the reason before you change the test. It can be a real race in the gateway.
- Use temporary directories, and close servers, clients and Vert.x at the end.
- For a driver, test a connection loss and a restart. For a logger, test an unreachable destination, a rejected value and a full queue.

Limit the memory with `-Xmx` when you start many gateway or test processes yourself. Without a limit, each Java process can take a quarter of the memory of the computer.

## Native integration suite

Build both executables from the revision under test using the [native build instructions](development.md). The tests launch existing binaries in `native/`. Rebuild them after changes, since Gradle does not check their freshness.

Use GraalVM 21. On Linux `app` was built with a compiler heap of 14 GB. `app-plc4x` ran out of memory with 14 GB and was built with 22 GB, for example with `NATIVE_IMAGE_OPTS="-J-Xmx22g" ./build-native.sh -plc4x`. A build with GraalVM 25 ran out of memory with 17 GB.

If GraalVM CE 21.0.2 spends most of its time in garbage collection during the Windows PLC4X build, try the following settings from an x64 Visual Studio Native Tools prompt in `native/`. This example allows a 19 GiB compiler heap, so check available memory first. The `-J` options affect the compiler JVM only.

```bat
set "NATIVE_IMAGE_OPTS=-J-Xmx19g --parallelism=8 -J-XX:-UseParallelGC -J-XX:+UseG1GC"
build-native.bat -plc4x
set "NATIVE_IMAGE_OPTS="
```

Use the default optimization level on Windows. Quick builds (`-Ob`) have crashed during OPC UA startup. Return to `source/` to run the suite.

```sh
./gradlew :test:nativeTest
```

The suite uses temporary working directories and local services. Check the HTML report at `source/test/build/reports/tests/nativeTest/index.html`. The test methods are in `source/test/src/test/kotlin/at/rocworks/gateway/NativeGatewayTest.kt`.

| Test | Expected result |
| --- | --- |
| `startsWithoutKeystore` | Each executable creates a keystore and accepts an MQTT connection. |
| `routesMqttMessages` | Binary payloads survive routing. A JSON temperature reading retains its value and timestamp. |
| `writesKafkaRecords` | A local Kafka consumer reads the expected key, value and timestamp from the gateway topic. |
| `servesMultipleProtocols` | GraphQL rejects unauthenticated access, then reads and subscribes to OPC UA data after login. It also serves the page of the [dashboard](dashboard.md) and its data. The PLC4X build also reads a simulated PLC tag. |
| `forwardsModbusToOpenSearchAndImply` | The PLC4X executable reads a Modbus TCP register and sends the measurement to both local recording endpoints. |

## Focused PLC4X logger test

For this check only the PLC4X native executable is required. Run the following command from `source/`.

```sh
./gradlew :test:nativeTest --tests "*NativeGatewayTest.forwardsModbusToOpenSearchAndImply"
```

```text
Loopback Modbus TCP       app-plc4x              Local HTTP receivers
holding register 1  --->  PLC4X driver  ----+---> OpenSearch bulk API
signed INT = 42                            +---> Imply events API (TLS)
```

1. `LoggerTestEndpoints.kt` opens loopback listeners on ephemeral ports. The test generates a temporary certificate and configures trust for the child process only.
2. The gateway polls `plc/sim/node/holding-register:1:INT` every 500 ms. The Modbus test server answers a read holding registers request (function 03) with the value 42. Repeated readings let both loggers start independently.
3. The OpenSearch receiver captures `/_bulk`. Check the monthly index prefix `test-`, the full gateway topic and the numeric value 42.
4. The Imply receiver accepts connection and ingestion job requests over HTTPS. Check that the event contains system `sim`, address `holding-register:1:INT`, value 42 and a positive timestamp.

The test uses the real gateway drivers and logger clients. The receivers simulate the destination APIs. No physical PLC, external broker, cloud account or production credential is required.

## Checks with real servers

Simulated servers only behave as we expect them to. A real server can answer differently, so check at least the destinations that a change affects. Start it in a container that is bound to `127.0.0.1`, and use a test password. Then check these points:

1. Values arrive completely: compare the number of rows or messages with the number of values sent.
2. Stop the server while values arrive and start it again. Nothing that fits into the queue may be missing.
3. End the gateway with `SIGTERM` and with `kill -9` while values are waiting in a disk queue. They must be written after the next start.
4. Send a value that the destination refuses, for example a text that is too long. The others must arrive.
5. Send arrays, structures and several events with the same time.

### Results for version 1.39

These checks were made by hand during the development. They were not all repeated after the last corrections. All 497 regular and 9 native tests passed with the final code, the native ones three times in a row on Linux.

| Real server | What was checked |
| --- | --- |
| PostgreSQL 17.11 | Rejected rows, outages, disk queue after `kill -9` and `SIGTERM`, arrays, events, gap filling |
| QuestDB | Rejected rows, outage under load, full disk, events |
| MySQL 8.4, MariaDB 11.8, CrateDB, SQL Server 2022 | Writing and rejected rows |
| InfluxDB 1.8.10 and 2.7.12 | Outages without lost values, arrays, gap filling (2.7) |
| IoTDB | Connection state, arrays, events and gap filling. Values older than the TTL only with a simulated server |
| Neo4j 5 | Value types, connection state |
| OpenSearch 2 | Arrays, connection state. Requests that are too large only with a simulated server |
| Kafka 3.9.1 | Connection state, values on their way at the end of the process |
| Mosquitto 2 | 50,000 values with each of QoS 0, 1 and 2, TLS, `mosquitto` clients with the MQTT server |
| Microsoft OPC PLC simulation | Structures, alarms and events, acknowledge |
| Python `asyncua` server | History, gap filling after two connection losses |
| Container with a Java 21 runtime | `docker stop` ends the gateway in order. The image itself was not built for this check |

Not tested: a real PLC, OPC UA servers of PLC manufacturers, older servers with type dictionaries, a BACnet client, RisingWave, TimescaleDB, InfluxDB Cloud and 3, a real Imply service, a power failure, runs of many hours, and the native executables of this version on Windows.

Seen once and not explained: a native test failed because the gateway closed an MQTT WebSocket connection while it was set up. It did not happen again in the later runs. If you see it, keep the log of the gateway.

## Checks of the dashboard

The regular tests check the server side of the [dashboard](dashboard.md), but not the page itself. After a change of the page, open it in a browser with the console of the developer tools and check these points. The console must stay without errors, except for the answers 401 and 503 that belong to a check.

1. Sign in with a wrong and with the right password, reload the page and sign out.
2. Open all pages with a wide window and with a width of 360 pixels. Nothing may be cut off.
3. Use a gateway with a logger whose destination is not reachable, a server on a used port and a disabled driver. All problems must be in **Needs attention**. Start the destination, then the logger must recover. Enable the disabled driver on its page, which must show the charts at once.
4. Compare the counters with `/metrics`.
5. Stop the gateway while the page is open and start it again with the same `JWT_SECRET`. The page must show that the data is old, and then continue.
6. Open the page of a GraphQL server whose `Schemas` need a driver without a connection. It must show that the gateway is starting.
7. Check `AuthEnabled: false` and `DashboardEnabled: false`.
8. With `DashboardConfiguration: true` open the editor of every component type, also in `app-plc4x`. Add, change, disable, enable and delete a component, and save. Both tabs must show the same settings, and the file must keep settings that the form does not know.
9. Make mistakes: a missing `Id`, an `Id` that exists, a port that is in use, a new `Host` without the password, a wrong JSON text. Also stop the gateway and let the login expire in the editor. The reason must be shown, and the input must stay. Enter texts with the keyboard and not by pasting, also over a stored password and in an empty entry of a list: the input must keep the focus.
10. Change the log level and the port of the server that provides the page, with and without `JWT_SECRET`. Then use a port that another program has: the old configuration must be used again, and the editor must show why, also with `LogLevel: OFF`.
11. Sign in as a user without the role `admin`. There must be no buttons for changes.

## Additional release checks

- Run `./gradlew build :app-plc4x:installDist` and check that both application distributions are under the respective `build/distributions` directories.
- Follow the [quickstart](getting-started.md) to check HTTP health, login and an authenticated GraphQL query.
- Start the gateway with a configuration of the previous version. It must behave as before, except for the changes in the [release notes](../CHANGELOG.md).
- Test with a real PLC if the PLC4X or OPC UA driver has changed.
- For MQTT input, configure [custom JSON](mqtt.md) with value path `reading` and timestamp path `time`. Subscribe both loggers to `mqtt/plant/path/room/one`. Publish `{"reading":21.5,"time":1767225600000}` to `room/one` after subscription. Check that OpenSearch receives `valueAsNumber` and `sourceTime`, and Imply receives `value` and `time` with the same pair of numbers.
- For a staging deployment, configure isolated [OpenSearch and Imply destinations](databases.md). Query the monthly index and the Imply table for the source address and timestamp. A captured request alone cannot establish that the service accepted, stored and indexed the data.
- Record the Git revision, distribution, runtime, commands, results and any skipped checks. If delivery fails, inspect component startup, subscription status, TLS errors and logger queue warnings before retrying.
