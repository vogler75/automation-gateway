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

## PLC subscriptions and timeouts

If the connection advertises subscription support the driver requests change-of-state subscriptions. For connections without that capability set `Polling.Time` to a positive interval. Its default of 0 schedules no polling. A configured connection alone does not select tags. Add a client, logger, server topic or `SubscribeOnStartup: ["node/holding-register:1:INT"]`.

- `Polling.Timeout` defaults to `Time` minus integer `Time / 20`, in milliseconds.
- `Polling.OldNew` defaults to true. Polling compares string representations and suppresses unchanged results. Set false for repeated samples.
- `ReadTimeout` and `WriteTimeout` each default to 250 ms. `RetryWaitTime` defaults to 5000 ms.

Inspect driver logs for read, write and subscription support. Use a simulator for write tests. See [topics](topics.md) for payload selection and [BACnet](bacnet.md) to expose a register as a building automation object.
