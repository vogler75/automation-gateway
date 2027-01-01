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
- `ReadTimeout` and `WriteTimeout` each default to 250 ms. They apply to [reads and writes of clients](#single-reads-and-writes), not to polling.
- `RetryWaitTime` defaults to 5000 ms. It is the time between two connection attempts and the minimum time between two attempts to read a tag that failed.

The protocol driver decides how long a poll waits for an answer. Set it in the URL with `request-timeout-ms` for Modbus (default 5000) or `read-timeout-ms` for S7 (default 10000).

A tag that can not be read does not stop the other tags. The driver logs it once and publishes no value until it can be read again. Repeated attempts use only a small part of the time. If a Modbus unit does not answer at all, each attempt still delays the other units by one `request-timeout-ms`. Set a lower value if units are often switched off. Tags of the same unit and register type share requests, so a device that ignores a request instead of refusing it affects all of them.

After a connection loss the driver connects again and values continue without a new subscription. With polling, if three polls in a row get no answer the driver closes the connection and opens a new one.

## Single reads and writes

GraphQL clients can read and write without a subscription, see [GraphQL](graphql.md#browse-and-read-opc-ua-nodes). Set `Type: Plc`.

```graphql
query ReadRegisters {
  NodeValues(Type: Plc, System: "line1", NodeIds: ["holding-register:1:INT", "holding-register:2:INT"]) {
    NodeId Value
  }
}
```

- A value that can not be read is null, and a write that the device rejects returns `false`. The reason is in `errors` and in the log, for example `INVALID_ADDRESS`.
- `NodeValues` reads up to 10 tags with one request, with Modbus only if the registers are not more than 120 apart. If the device refuses it, the driver reads each of the tags on its own, so an unreadable tag does not affect the others. Requests are sent one after the other, each write on its own.
- `ReadTimeout` and `WriteTimeout` apply to each request to the device. A `NodeValues` query or mutation ends after 10 seconds, or after the timeout if it is longer. What is not finished by then is an error.
- If a Modbus unit does not answer, the connection is blocked until `request-timeout-ms` is over. Reads and writes that follow wait for it and fail if it takes longer than their timeout. A `NodeValues` request continues with the other units afterwards. Set a lower `request-timeout-ms` in the URL if units are often switched off.
- A write without an answer in time is reported as failed, but the device may still execute it later. This can also happen if polling or a request sent at the same time waits for a Modbus unit that does not answer. A write that fails with `still waiting for the answer to an earlier request` was not sent and is not executed later.

## Arrays

An address with a range such as `holding-register:1[0..9]:INT` or `%DB1.DBW0[0..9]:INT` delivers all elements as a [JSON array](topics.md#arrays). A range with only one element is a single value. S7 `BYTE` arrays are one Base64 text with the URL alphabet. With `Polling.OldNew` the array is published when one of its elements changes. Arrays can't be written.

`holding-register:1[10]:INT` without a range is not an array, but the single element with the index 10.

## Limits

PLC4X 1.0 has these limits:

- Modbus strings with a length such as `STRING(20)` can not be read. With polling the driver refuses them.
- S7 arrays and strings that do not fit into one PDU, 240 bytes on many controllers, can not be read. The driver logs them as an error. `BYTE` arrays are not affected.

Inspect driver logs for read, write and subscription support. Use a simulator for write tests. See [topics](topics.md) for payload selection and [BACnet](bacnet.md) to expose a register as a building automation object.
