# Automation Gateway build and integration test plan

Use this plan when changing component registration, PLC4X, outbound loggers or native builds. Run Gradle from `source/` with JDK 21. On Windows substitute `.\gradlew.bat` for `./gradlew`.

## JVM build and startup

```sh
./gradlew test build :app-plc4x:installDist
```

Check for a successful build and both application distributions under the respective `build/distributions` directories. Follow the [quickstart](getting-started.md) to check HTTP health, login and an authenticated GraphQL query. The regular Gradle test task excludes the JUnit tag `native`.

## Native integration suite

Build both executables from the revision under test using the [native build instructions](development.md). The tests launch existing binaries in `native/`. Rebuild them after changes, since Gradle does not check their freshness.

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
| `servesMultipleProtocols` | GraphQL rejects unauthenticated access, then reads and subscribes to OPC UA data after login. The PLC4X build also reads a simulated PLC tag. |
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

## Additional release checks

- For MQTT input, configure [custom JSON](mqtt.md) with value path `reading` and timestamp path `time`. Subscribe both loggers to `mqtt/plant/path/room/one`. Publish `{"reading":21.5,"time":1767225600000}` to `room/one` after subscription. Check that OpenSearch receives `valueAsNumber` and `sourceTime`, and Imply receives `value` and `time` with the same pair of numbers.
- For a staging deployment, configure isolated [OpenSearch and Imply destinations](databases.md). Query the monthly index and the Imply table for the source address and timestamp. A captured request alone cannot establish that the service accepted, stored and indexed the data.
- Record the Git revision, distribution, runtime, commands, results and any skipped checks. If delivery fails, inspect component startup, subscription status, TLS errors and logger queue warnings before retrying.
