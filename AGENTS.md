# Repository Guidelines

## Project Structure & Module Organization

This repository contains an Automation Gateway built mainly in Kotlin with Gradle. The Gradle project lives under `source/`; run Gradle commands from that directory. Key modules are `app` for the main gateway, `app-plc4x` for the PLC4X-enabled variant, `lib-core` for shared drivers, servers, data routing, and common loggers, and `lib-*` modules for optional integrations such as InfluxDB, IoTDB, Neo4j, OpenSearch, BACnet, and PLC4X. Source files follow standard layouts such as `source/lib-core/src/main/kotlin` and `source/lib-core/src/main/java`. Example YAML configurations are in `source/app/configs/` and `source/app-plc4x/`. Docker packaging is in `docker/`; Graal/native packaging assets are in `native/`; shared schema/docs are in `doc/`.

## Build, Test, and Development Commands

Run these from `source/`:

```bash
./gradlew build                         # Compile and run tests
./gradlew assemble                      # Build artifacts without tests
./gradlew compileKotlin                 # Fast Kotlin compilation check
./gradlew test                          # Run JUnit tests
./gradlew :app:run --args="config.yaml" # Run main gateway with a config
./gradlew :app-plc4x:run --args="config-example.yaml"
```

The Gradle wrapper manages the required Gradle version. The build uses a JVM toolchain configured for Java 21.

## Coding Style & Naming Conventions

Use Kotlin for new gateway code unless extending an existing Java class. Keep package paths aligned with `at.rocworks.gateway...` where used. Follow the existing style: 4-space indentation, descriptive PascalCase class names, camelCase methods and properties, and concise component names matching protocol or backend roles, for example `OpcUaDriver`, `MqttServer`, or `InfluxDBLogger`. Keep YAML examples named `config-*.yaml`.

## Testing Guidelines

Tests use JUnit Jupiter via Gradle. Place tests in the module they belong to under `src/test/kotlin`; the `source/test` module contains the tests of the native executables and a demo application. `doc/test-plan.md` describes what the tests cover, the simulated devices, and how to write new ones. Prefer focused tests for parsing, topic mapping, component lifecycle behavior, and logger/driver edge cases. Run `./gradlew test` before submitting changes.

## Commit & Pull Request Guidelines

Git history uses short, imperative commit subjects, for example `Prevent duplicate topic subscriptions on reconnect` and `Reduce logging noise and suppress Netty warning`. Keep commits scoped to one behavioral change. Pull requests should include a brief problem statement, implementation summary, test results, and any relevant configuration changes. Include screenshots or logs only when they clarify runtime behavior.

## Security & Configuration Tips

Do not commit real credentials, broker passwords, database secrets, or production certificates. Use example YAML files for defaults and document required environment variables such as `GATEWAY_CONFIG`. Validate config changes against `doc/yaml-json-schema.json` when possible.
