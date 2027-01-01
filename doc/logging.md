# Automation Gateway loggers and message publishing

A logger subscribes to driver topics for as long as it is running. It works without a downstream client. Use `Loggers` with a list under each destination type and a `Logging` list inside each instance. For database destinations see [storage configuration](databases.md).

## Publish OPC UA updates to MQTT

Combine this fragment with an [OPC UA driver](opcua.md) named `line1`. Subscribe to `factory/time` on the destination broker and verify that the source timestamp advances.

```yaml
Loggers:
  Mqtt:
    - Id: outbound
      Host: broker.example.org
      Port: 1883
      Topic: factory
      Format: JsonSimple
      BulkMessages: false
      Logging:
        - Topic: "opc/line1/node/i=2258"
          Target: factory/time
        - Topic: "opc/line1/path/Objects/Tank/#"
          Target: "factory/tank/#"
```

The top-level `Topic` is the output base. Without `Target`, single messages normally use `<base>/<system>/<resolved path or node>`. An empty base omits the prefix. A fixed `Target` overrides the destination. For a trailing wildcard on a path filter, a matching trailing wildcard on `Target` appends the remaining resolved path. For example, a Tank child named Level publishes to `factory/tank/Level`.

Set broker options as described in [MQTT connections](mqtt.md). Bulk messages go to the base `Topic`. Set it to a concrete, nonempty destination when batching.

### Delivery to the broker

`Qos` decides when a value counts as sent and is removed from the queue.

| `Qos` | Sent when | After a connection loss |
| --- | --- | --- |
| 0 (default) | The message is written to an open connection | Messages that were on their way are lost |
| 1 | The broker has acknowledged it | Messages without an acknowledgement are sent again |
| 2 | The broker has completed the handshake | Messages without a completed handshake are sent again |

With `Qos` 1 or 2 every value is delivered at least once. Duplicates are possible after a connection loss, a timeout or a restart, also with `Qos` 2. While the logger is disconnected, new values wait in the [queue](#logger-queues-and-backpressure) with every `Qos`.

| Option | Default | Meaning |
| --- | --- | --- |
| `MaxInflightMessages` | 20 | Messages that can wait for an acknowledgement at the same time, with `Qos` 1 or 2 |
| `AckTimeout` | 30000 | Milliseconds without any acknowledgement until the logger connects again. Also the limit for the connection itself |
| `ReconnectInterval` | 5000 | Milliseconds between two attempts to connect. After a connection that worked, the logger first tries again without this wait |

A higher `MaxInflightMessages` gives more throughput on connections with a long delay: the limit is about `MaxInflightMessages` divided by the round trip time in seconds. Mosquitto logs a warning for each message above its own `max_inflight_messages`, which is 20 by default, when `Qos` is 2.

Set `AckTimeout` higher than the time that the largest message needs on your network. After each timeout the logger waits twice as long for the messages of the same block, up to 16 times `AckTimeout`. Each of these attempts can create a duplicate.

Messages that can never be sent are skipped, and the log shows the reason and the number of values:

- Topics that are empty or contain `#` or `+`.
- With `Qos` 1 or 2, a message that the broker refuses by closing the connection. The usual reason is the size limit of the broker. The logger skips it after five attempts if the broker accepts other messages in the meantime, and after two attempts if a message with the same topic, or one of the same size or smaller, was skipped before. To find out, it can send one later message first. If there is no other message to send, the attempts must also last at least as long as `AckTimeout`, and new values wait in the queue until then.

A skipped bulk message contains all values of the block. With `Qos` 0 the logger does not notice which message was refused, and other values that are on their way at that moment are lost.

### Metrics of a logger

Every logger publishes its throughput once per second on the topic `logger/<id>/metrics` of the [integrated MQTT server](mqtt.md#integrated-mqtt-server), for example `{"Input v/s":120,"Output v/s":120,"Queue Size":0}`. The [metrics for Prometheus](operations.md#metrics-for-prometheus) also contain the lost values, the failed writes and the connection.

## Publish to Apache Kafka

```yaml
Loggers:
  Kafka:
    - Id: events
      Servers: "kafka1:9092,kafka2:9092"
      TopicName: measurements
      Format: Json
      Configs:
        batch.size: 16384
      Logging:
        - Topic: "opc/line1/node/i=2258"
```

`Servers` defaults to `localhost:9092` and `TopicName` to `Gateway`. `Configs` supplies Kafka producer properties. Single records use the resolved browse path or node as key unless overridden by `KeyName`. Bulk records omit that key. The producer converts buffers to strings. Use JSON for interoperability. Binary Sparkplug payloads can be corrupted by string conversion.

To verify delivery, set the Kafka logger's `LogLevel` to `FINE` and check for `Kafka send completed` with the expected topic, partition and offset. A nonnegative offset confirms the broker assigned the record an offset. With `acks=0` the producer cannot confirm delivery. The earlier `Got value` message only shows that the logger received input. Producer creation alone does not confirm broker connectivity. The logger asks for the topic at startup and after a failed delivery until a broker answers, and shows the result as its [connection state](operations.md#connection-state). With `Topic` authorization the user needs the permission to describe the topic.

## MQTT and Kafka payload formats

`Logging[].Topic` selects the input. Omit the format suffix or use `:json`. LoggerBase filters out `:value` inputs. The logger's `Format` selects the output.

| Format | Single message | `BulkMessages: true` |
| --- | --- | --- |
| `Json` (default) | Object with uppercase `Topic` metadata and `Value` envelope | Array of objects |
| `JsonSimple` | Flat object including `systemName`, `nodeId`, `topicName`, `browsePath`, times, `value`, `valueAsString`, `valueAsDouble` and `statusCode` | Array of flat objects |
| `Raw` | Value only | Unsupported |
| `SparkplugB` | Binary metric payload | Multiple metrics in a payload |

Arrays are JSON arrays in `Json` and `JsonSimple`, `valueAsDouble` is then null. `Raw` sends the JSON text, and `SparkplugB` a metric of the type String with this text. The same applies to [structures](opcua.md#structures), which are JSON objects.

[Events](opcua.md#events-and-alarms) are JSON objects too, one for each event. See [Databases](databases.md#events) for the other loggers.

`BulkMessages` defaults to false. A block of queued samples can become one bulk payload. Check the broker message size limit before increasing batch sizes.

## Missed values from the history

An OPC UA driver can [fill the gap](opcua.md#fill-gaps-in-the-loggers) after a connection loss with the values from the history of its server. With `FillGaps` a logger decides whether it takes them. This has only an effect if the option is on in the driver.

| Logger | `FillGaps` |
| --- | --- |
| [Databases](databases.md#values-from-the-history), OpenSearch and Imply | true by default |
| MQTT and Kafka | false by default, because receivers often take the last message as the current value |
| Neo4j | Not available, it has only the current value of a node |

With `FillGaps: true` an MQTT or Kafka logger sends older values after newer ones. Receivers must use the source time then, so don't use the format `Raw`. With `Retained: true` or a compacted Kafka topic an old value can stay as the last one until the next change.

## Logger queues and backpressure

Place `WriteParameters` inside a logger. This example uses a 64 MiB disk buffer. Create the directory and give the gateway write access first.

```yaml
Loggers:
  Mqtt:
    - Id: buffered
      Host: broker.example.org
      WriteParameters:
        QueueType: DISK
        DiskPath: ./queues
        QueueSize: 67108864
        BlockSize: 500
      Logging:
        - Topic: "opc/line1/node/i=2258"
```

`QueueType` defaults to `MEMORY`, `QueueSize` to 10000 and `BlockSize` to 2000. Memory capacity counts **data points**. Disk capacity counts **bytes**. `DiskPath` defaults to the current directory. Use distinct IDs and persistent storage.

### Disk queue

The queue is the file `<DiskPath>/<Id>.buf` with a size of `QueueSize` bytes. Next to it is `<Id>.buf.lock`, an empty file that prevents two loggers from using the same queue. A logger that finds its queue in use, or can not open it for another reason, logs the error and tries again every second. It does not accept values until then.

- **Restart:** Values stay in the file until they are written to the destination. After a crash the last block can be written twice. Values added shortly before a power failure can be missing.
- **Full queue:** New values are discarded, values that are already in the queue are never overwritten. The log shows when the queue is full, and how many values were discarded when there is space again.
- **Other size:** Values are kept when `QueueSize` changes. If they don't fit into the new size, the logger keeps the current size and tries it again at the next start.
- **Damaged file:** Damaged values are skipped with a warning. If nothing is readable, the file is renamed to `<Id>.buf.unreadable-1` and the logger starts with an empty queue.
- **Older versions:** A file of version 1.38 or older is converted at the first start. An older version can not read the new file, not even an empty one. Before a downgrade let the queue run empty, stop the gateway and delete `<Id>.buf`.

A typical value needs 100 to 300 bytes, depending on the length of the topic. The metric `Queue Size` shows the used bytes.

`BlockSize` limits points per write block. Estimate memory capacity from peak updates per second times the expected outage duration. For disk mode multiply that by the size of a value, and allow some reserve. Full queues can lose updates. Monitor queue warnings and verify recovery at the destination before relying on buffering.
