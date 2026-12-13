# Automation Gateway - Build & Run

## Prerequisites

- JDK 8 or higher (managed via Gradle toolchains)

## Build

```bash
./gradlew build
```

Other build commands:

```bash
./gradlew assemble        # Build without running tests
./gradlew clean build     # Clean and rebuild
./gradlew compileKotlin   # Check for compilation errors only
```

## Run

The application requires a YAML configuration file:

```bash
# Main application
./gradlew :app:run --args="config.yaml"

# PLC4X variant
./gradlew :app-plc4x:run --args="config-example.yaml"
```

Example configurations are available in `app/configs/` for various setups (OPC UA, MQTT, InfluxDB, Kafka, Neo4j, etc.). See `app/config-example.yaml` for a full reference.

## Project Structure

| Module | Description |
|--------|-------------|
| `app` | Main application entry point |
| `app-plc4x` | PLC4X-specific application variant |
| `lib-core` | Core functionality, drivers (OPC UA, MQTT), servers (OPC UA, MQTT, GraphQL), and base loggers |
| `lib-plc4x` | PLC4X driver implementation |
| `lib-bacnet` | BACnet server implementation |
| `lib-influxdb` | InfluxDB logger |
| `lib-iotdb` | IoTDB logger |
| `lib-neo4j` | Neo4j logger |
| `lib-opensearch` | OpenSearch logger |
| `lib-cassandra` | Cassandra logger |
| `test` | Test application |

## Testing

```bash
./gradlew test                                        # Run all tests
./gradlew test --tests "TestClassName"                # Run a specific test class
./gradlew test --tests "TestClassName.testMethodName" # Run a specific test method
```
