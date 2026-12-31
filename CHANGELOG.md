# Release notes

## Unreleased

### Java 21 is required

The gateway now needs Java 21. PLC4X 1.0 requires it, and both applications use the same version. See [issue 25](https://github.com/vogler75/automation-gateway/issues/25) for the background.

- **Without Docker:** Install a Java 21 runtime before upgrading. On an older version the gateway stops at startup with an `UnsupportedClassVersionError`.
- **With Docker:** New images include Java 21. The published images up to 1.38.1 still contain Java 17.
- **Images built from this repository:** The base is now Debian 13 with the Java runtime only. JDK tools such as `jstack` are no longer included, and `JAVA_HOME` is not set.

### PLC4X values arrive again

Since the upgrade to PLC4X 1.0 the gateway delivered no values from S7, and Modbus ignored the `Polling` settings. See [issue 12](https://github.com/vogler75/automation-gateway/issues/12).

- **Polling:** A `Polling.Time` greater than 0 is now always used. S7 requires it. Modbus connections with a short polling time now send more requests than before, because PLC4X used a fixed interval of one second.
- **Unreadable tags:** One tag that can not be read no longer stops the values of other tags. A Modbus unit that does not answer can still delay them, see [PLC4X](doc/plc4x.md).
- **Connection loss:** Values continue after a reconnect. With polling the driver also replaces a connection that no longer answers.
- **Refused subscriptions:** The driver now answers and logs the reason, for example an invalid address.
