# MQTT in Automation Gateway

Use `Drivers.Mqtt` to consume an external broker, `Servers.Mqtt` to accept client subscriptions and `Loggers.Mqtt` to continuously publish selected updates. The three roles can run independently.

## Read an external MQTT sensor through the gateway

Start a test broker on localhost port 1883 and save this configuration as `source/app/config-local.yaml`. Run `./gradlew :app:run --args="config-local.yaml"` from `source`.

```yaml
Drivers:
  Mqtt:
    - Id: plant
      Host: "127.0.0.1"
      Port: 1883
      Format: Json
      CustomJson:
        Value: reading.temperature
        TimestampMs: time
Servers:
  Mqtt:
    - Id: local
      Host: "127.0.0.1"
      Port: 1884
```

With Mosquitto clients, start the subscriber first. Wait for the upstream subscription before publishing from a second shell.

```sh
mosquitto_sub -h 127.0.0.1 -p 1884 -t 'mqtt/plant/path:value/room/one' -v
mosquitto_pub -h 127.0.0.1 -p 1883 -t 'room/one' -m '{"reading":{"temperature":21.5},"time":1767225600000}'
```

Look for `21.5` on `Mqtt/plant/Path/room/one`. Remove `:value` to inspect the [full data point](topics.md). The first client requests a driver subscription. Additional consumers of the same subscription share it. The listener does not provide a retained history. Publish a new measurement when testing.

## MQTT driver payload formats

- `Raw` wraps the payload buffer. Use for plain messages or when a downstream consumer handles decoding.
- `Json` is the default. Send a gateway value object such as `{"value":21.5}` or an array of value objects. A publisher logger's nested `Topic` and `Value` envelope has a different shape.
- `Json` with `CustomJson` selects a nested field using dot notation and array indices such as `readings[0].value`. `Value` defaults to the path `Value`. Select `TimestampMs` for epoch milliseconds or `TimestampIso` for an ISO timestamp. Milliseconds take precedence. Without a configured time path the driver uses the current time.
- `SparkplugB` decodes the binary payload into one data point per metric. Subscribe to the actual broker filter, for example `mqtt/plant/path/spBv1.0/Group/DDATA/Edge/#`. The resolved browse path appends the metric name. Check metric names and timestamps before mapping to storage.

## MQTT connection settings

For the driver and [MQTT logger](logging.md), `Host` defaults to `localhost`, `Port` to 1883 and `ClientId` to a generated UUID. Set a unique stable ID for persistent sessions. `CleanSession` defaults to true, `Qos` to 0 and `Retained` to false. Supply `Username` and `Password` if required. Both retry using `ReconnectInterval` in milliseconds, default 5000. With `CleanSession: false` and `Qos` 2 the first connection of the logger after a start still uses a clean session.

Check `MaxMessageSizeKb` on each connection. The default is 8 KiB. Large arrays and Sparkplug payloads may exceed it.

### TLS connections to a broker

The driver and the MQTT logger use TLS with `Ssl: true`. `Ssl` defaults to false and `TrustAll` to true. Set `Port` to the TLS port of the broker, usually 8883.

| `TrustAll` | Certificate | Host name |
| --- | --- | --- |
| `true` (default) | Every certificate is accepted, also a self-signed or expired one | Not checked |
| `false` | Must be known to the trust store of the Java runtime | The certificate must be issued for the value of `Host`. An IP address must be in the certificate as a subject alternative name of type IP, the common name is not enough |

With `TrustAll: true` the connection is encrypted, but the gateway does not notice when another server pretends to be the broker. Use `TrustAll: false` when the network is not trusted.

The trust store of the Java runtime contains the public certificate authorities. For a private authority or a self-signed certificate create your own trust store and pass it to the gateway. `keytool` is part of Java.

```sh
keytool -importcert -noprompt -alias broker -file ca.crt -keystore truststore.p12 -storetype PKCS12 -storepass changeit
export JAVA_OPTS="-Djavax.net.ssl.trustStore=/path/to/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit"
```

`JAVA_OPTS` is used by the start scripts of the gateway, also in the Docker image. This trust store replaces the one of the Java runtime for all connections of the gateway that use it, so public authorities are no longer accepted unless you import them too.

When the TLS connection fails, the log shows `SSLHandshakeException: Failed to create SSL connection` followed by the reason, and the gateway tries again after `ReconnectInterval`. Common reasons:

| Text in the log | Meaning |
| --- | --- |
| `PKIX path building failed` | The certificate is not known to the trust store, or the file of the trust store was not found |
| `No subject alternative names`, `No subject alternative DNS name matching` or `No name matching` | The certificate was not issued for the value of `Host` |
| `ClosedChannelException` | The broker closed the connection, for example because `Port` is not a TLS port |

## Integrated MQTT server

`Servers.Mqtt` defaults to `0.0.0.0` on port 1883. Set `Host` explicitly for local testing. Use a separate listener with `Websocket: true` and a different port for WebSocket clients. Each nonempty `Username` or `Password` is checked independently. Configure both if using this check.

The server routes virtual topics and can forward writes. Restrict its network access. Review [operational precautions](operations.md) before sharing it with clients. Avoid looping output topics back into a subscribed broker filter.
