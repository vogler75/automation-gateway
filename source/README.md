# Build Automation Gateway

Use JDK 21 and run the wrapper from this directory. On Windows use `.\gradlew.bat`.

```sh
./gradlew test
./gradlew build
```

Follow the [quickstart](../doc/getting-started.md) for a local run with authentication. See [development and packaging](../doc/development.md) for module boundaries, distributions, Docker and native builds. Use the [manual](../doc/index.md) for configuration.

## Publish the manual

Index only `doc/*.md` in the Automation Gateway collection. Start navigation at `index.md` and preserve relative links. Split at headings, keep tables and fenced blocks intact, and include the page title, section, path and Git revision with each chunk. Replace previous snapshots and any indexed root README to avoid conflicting results.
