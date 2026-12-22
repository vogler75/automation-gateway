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

To verify delivery, set the Kafka logger's `LogLevel` to `FINE` and check for `Kafka send completed` with the expected topic, partition and offset. A nonnegative offset confirms the broker assigned the record an offset. With `acks=0` the producer cannot confirm delivery. The earlier `Got value` message only shows that the logger received input. Producer creation alone does not confirm broker connectivity.

## MQTT and Kafka payload formats

`Logging[].Topic` selects the input. Omit the format suffix or use `:json`. LoggerBase filters out `:value` inputs. The logger's `Format` selects the output.

| Format | Single message | `BulkMessages: true` |
| --- | --- | --- |
| `Json` (default) | Object with uppercase `Topic` metadata and `Value` envelope | Array of objects |
| `JsonSimple` | Flat object including `systemName`, `nodeId`, `topicName`, `browsePath`, times, `value`, `valueAsString`, `valueAsDouble` and `statusCode` | Array of flat objects |
| `Raw` | Value only | Unsupported |
| `SparkplugB` | Binary metric payload | Multiple metrics in a payload |

`BulkMessages` defaults to false. A block of queued samples can become one bulk payload. Check the broker message size limit before increasing batch sizes.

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

`QueueType` defaults to `MEMORY`, `QueueSize` to 10000 and `BlockSize` to 2000. Memory capacity counts **data points**. Disk capacity counts **bytes**. Disk mode maps `<DiskPath>/<Id>.buf` and defaults to the current directory. Use distinct IDs, persistent storage and a stable size. A size change can reinitialize the buffer.

`BlockSize` limits points per write block. Estimate memory capacity from peak updates per second times the expected outage duration. For disk mode also measure serialized point sizes and allow overhead. Full queues can lose updates. Monitor queue warnings and verify recovery at the destination before relying on buffering.
