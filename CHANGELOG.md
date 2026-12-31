# Release notes

## Unreleased

### Java 21 is required

The gateway now needs Java 21. PLC4X 1.0 requires it, and both applications use the same version. See [issue 25](https://github.com/vogler75/automation-gateway/issues/25) for the background.

- **Without Docker:** Install a Java 21 runtime before upgrading. On an older version the gateway stops at startup with an `UnsupportedClassVersionError`.
- **With Docker:** New images include Java 21. The published images up to 1.38.1 still contain Java 17.
- **Images built from this repository:** The base is now Debian 13 with the Java runtime only. JDK tools such as `jstack` are no longer included, and `JAVA_HOME` is not set.
