# Building and extending Automation Gateway

## Repository and runtime architecture

~~~text
   OPC UA driver        MQTT driver         PLC4X driver
         |                   |                    |
         v                   v                    v
  +------------------------------------------------------+
  |                  Vert.x event bus                    |
  |           DataPoint = Topic + TopicValue             |
  +------------------------------------------------------+
               |                           |
               v                           v
            Servers                     Loggers
       GraphQL and MQTT             MQTT and Kafka
       OPC UA and BACnet/IP         Database writers
~~~

Drivers publish updates on the event bus. Servers and loggers subscribe independently, so a client can disconnect while a logger keeps recording the same topic.

The Gradle root is `source/`. Both `app` and `app-plc4x` start Vert.x, initialize key storage and logging, then call `Common.initGateway`. The common bootstrap registers event-bus codecs and loads the configuration. `ComponentHandler` derives a component type from each group and key. For example, `Drivers.OpcUa` becomes `OpcUaDriver`.

The shared factory in `Component` and each application's `App.kt` determine what is deployable. A Gradle dependency alone does not make a component available. Check the [application matrix](configuration.md).

| Module | Responsibility |
| --- | --- |
| `lib-core` | Service lifecycle, drivers for OPC UA and MQTT, shared servers, GraphQL authentication, routing, queues and JDBC, Kafka, MQTT and Imply loggers |
| `lib-plc4x`, `lib-bacnet` | PLC4X driver and BACnet/IP server respectively |
| `lib-influxdb`, `lib-iotdb`, `lib-neo4j`, `lib-opensearch` | Destination-specific clients and logger implementations |
| `test` | Runnable demonstrations under `src/main` and native integration tests under `src/test` |
| `buildSrc`, `gradle/libs.versions.toml` | Shared build conventions and dependency versions |

A consumer requests a subscription through the event bus. `DriverBase` and `Registry` track clients and monitored items. They use only the Vert.x context of the driver, so a driver has to call `resubscribe` there after a new connection. `subscribeTopics` returns a result for each topic. Components with configured topics use `TopicSubscriber`, which tries failed topics again. Servers whose clients choose the topics use `SubscriptionKeeper`. Both subscribe again when a driver was started again, because it has a new instance that does not know its clients. The driver publishes a `DataPoint` containing a `Topic` and `TopicValue`. Servers translate the update into client protocol messages. `LoggerBase` queues selected points for a destination writer. Shared subscriptions reduce duplicate upstream work. Use identical topic strings when sharing a subscription.

## Compile, test and package

Use JDK 21. Run the wrapper from `source/`. Substitute `.\gradlew.bat` on Windows.

```sh
./gradlew compileKotlin
./gradlew test
./gradlew assemble
./gradlew build
./gradlew :app:installDist :app-plc4x:installDist
./gradlew :app:distTar :app-plc4x:distTar
```

`assemble` packages without running tests. `build` includes checks. `NO-SOURCE` means a test task found no tests. The native integration suite runs separately with `:test:nativeTest`. See [Tests and test plan](test-plan.md) for what the tests cover, the simulated devices, and how to write new ones. Add JUnit Jupiter tests under the relevant module's `src/test/kotlin` directory.

The installed standard distribution includes `app/build/install/app/bin/app` and its `lib` directory. With the quickstart environment variables set, launch from `source/` using the following command.

```sh
app/build/install/app/bin/app app/configs/config-quickstart.yaml
```

Archives are under each module's `build/distributions`. Keep `bin` and `lib` together after extraction. On Windows use the generated `.bat` launcher. If Windows reports a command line that is too long, a fallback from the extracted application directory is `java -cp "lib/*" App config.yaml`. Wildcard classpath ordering can change which logging provider loads.

## Run a JVM distribution in Docker

The repository's `docker/Dockerfile` uses Debian 13 with the Java 21 runtime. PLC4X 1.0 requires Java 21, so older runtimes do not work. After `assemble`, run `./build.sh` from `docker/` to build the images for both applications. The following Bash example runs the installed distribution from the host without building an image. Run from `source/` after `:app:installDist`, with `ADMIN_PASSWORD` and `JWT_SECRET` exported.

```bash
docker run --rm --name automation-gateway \
  -p 127.0.0.1:4000:4000 \
  -e ADMIN_PASSWORD -e JWT_SECRET \
  -e GATEWAY_SECURITY_DIRECTORY=/state \
  -v "$PWD/app/build/install/app:/app:ro" \
  -v "$PWD/app/configs/config-quickstart.yaml:/config.yaml:ro" \
  -v gateway-state:/state \
  -w /state eclipse-temurin:21-jre /app/bin/app /config.yaml
```

Stop it with Ctrl+C or `docker stop automation-gateway`. Both let the gateway [stop in order](operations.md#stop-the-gateway). If you start the gateway with a shell script of your own, call it with `exec`. Otherwise the shell gets the signals of Docker and does not pass them on.

Verify `/healthz` on the host. A driver configured with `localhost` inside a container contacts that container. Use a reachable service name for external brokers and databases. Publish only required ports and account for BACnet UDP broadcasts separately.

## Siemens Industrial Edge example

The Compose file under `docker/SIEMENS-Industrial-Edge` pins image version 1.34. Review the image version and configuration before using it with this manual. It needs the environment variable `ADMIN_PASSWORD` for the user `admin` of the [upload page](configuration-api.md#upload-page). Image 1.34 does not ask for this login, newer versions than 1.39 do. The service expects `config-simatic-panel.yaml` in the mounted `cfg-data` directory and retries every five seconds. The example maps host ports 30001 and 30002 to MQTT and GraphQL. Port 30000 exposes configuration upload. Disable the upload listener and remove that mapping when provisioning files directly.

## GraalVM native builds

Use GraalVM for JDK 21 with `native-image`. On Linux or WSL install a C/C++ toolchain and zlib development headers. Run from `native/` in the repository root.

```bash
./build-source.sh
./build-native.sh
```

For PLC4X pass `-plc4x` to both scripts. The source script builds the distribution and unpacks it under `native/source/`. On Windows use an x64 Visual Studio Native Tools prompt with C++ build tools and the Windows SDK, then run `build-native.bat` or `build-native.bat -plc4x`.

When changing dependencies, exercise required integrations with the tracing agent using `./build-config.sh "" config-example.yaml` or `./build-config.sh -plc4x config-example-plc4x.yaml`. Review the selected configuration before connecting. Inspect generated reachability metadata and test each required protocol in the native executable. Native builds have separate packaging under `native/`.

## Add a gateway component

1. Implement the driver, server or logger following the corresponding module pattern. Keep blocking I/O off Vert.x event loops.
2. Register the type and group, add the factory mapping and include the implementation and runtime dependencies in each applicable application.
3. Update `doc/yaml-json-schema.json`, which also describes the forms of the dashboard, provide a credential-free example and document supported builds, defaults and operational limitations.
4. Do not open connections or files in the constructor. It is also used to check a configuration, and then nobody stops the component. Stop everything in the `stop` method. It is also used when the process ends, so do not add shutdown hooks. Test startup, invalid configuration, shutdown and reconnect behavior. For drivers test subscription sharing and topic mapping. For loggers test queue overflow and destination failures.
