# PLC4X driver in Automation Gateway

Use `app-plc4x` for Apache PLC4X. This distribution includes Siemens S7, Modbus and simulated protocol drivers. The connection URL selects the protocol. Tag syntax depends on that protocol.

## Poll a Modbus TCP register

Save as `source/app-plc4x/config-local.yaml` and adjust the URL and tag to match a test PLC or simulator.

```yaml
Drivers:
  Plc4x:
    - Id: line1
      Url: "modbus-tcp://localhost:502"
      Polling:
        Time: 1000
        Timeout: 900
        OldNew: true
Servers:
  Mqtt:
    - Id: local
      Host: "127.0.0.1"
      Port: 1884
```

Run from `source` and subscribe in a second terminal.

```sh
./gradlew :app-plc4x:run --args="config-local.yaml"
```

```sh
mosquitto_sub -p 1884 -t 'plc/line1/node:value/holding-register:1:INT' -v
```

Change the simulator register and compare the reported value. The gateway passes the address after `node/` to PLC4X. Verify register numbering, data type and byte order against the device. Enumerate addresses individually. The gateway has no PLC browse-path wildcard.

## Polling, subscriptions and timeouts

`Polling.Time` selects how the driver gets values.

- **Greater than 0:** The gateway reads the subscribed tags at this interval in milliseconds. This works with every protocol and is required for S7.
- **0 or not set:** The gateway uses change-of-state subscriptions of PLC4X. S7 tags do not support them, so the driver refuses the subscription and the log shows the reason. For Modbus, PLC4X reads the registers itself every second and ignores `unit-id` and `byte-order`. Set `Polling.Time` if a tag uses one of them. The driver does not notice a connection that is silent but still open in this mode.

A configured connection alone does not select tags. Add a client, logger, server topic or `SubscribeOnStartup: ["node/holding-register:1:INT"]`.

- `Polling.Timeout` defaults to `Time` minus integer `Time / 20`, in milliseconds. A poll that takes longer is logged. It is not cancelled, and the next poll starts at the first interval after it has finished.
- `Polling.OldNew` defaults to true. Polling compares string representations and suppresses unchanged results. Set false for repeated samples.
- `ReadTimeout` and `WriteTimeout` each default to 250 ms. They apply to single reads and writes, not to polling.
- `RetryWaitTime` defaults to 5000 ms. It is the time between two connection attempts and the minimum time between two attempts to read a tag that failed.

The protocol driver decides how long a poll waits for an answer. Set it in the URL with `request-timeout-ms` for Modbus (default 5000) or `read-timeout-ms` for S7 (default 10000).

A tag that can not be read does not stop the other tags. The driver logs it once and publishes no value until it can be read again. Repeated attempts use only a small part of the time. If a Modbus unit does not answer at all, each attempt still delays the other units by one `request-timeout-ms`. Set a lower value if units are often switched off. Tags of the same unit and register type share requests, so a device that ignores a request instead of refusing it affects all of them.

After a connection loss the driver connects again and values continue without a new subscription. With polling, if three polls in a row get no answer the driver closes the connection and opens a new one.

PLC4X 1.0 has these limits:

- Modbus strings with a length such as `STRING(20)` can not be read. With polling the driver refuses them.
- S7 arrays and strings that do not fit into one PDU, 240 bytes on many controllers, can not be read. The driver logs them as an error. `BYTE` arrays are not affected.
- For other arrays only the first element is published.

Inspect driver logs for read, write and subscription support. Use a simulator for write tests. See [topics](topics.md) for payload selection and [BACnet](bacnet.md) to expose a register as a building automation object.
