package at.rocworks.gateway.logger

import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.logger.LoggerPublisher
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonObject

import io.vertx.kafka.client.producer.KafkaProducer
import io.vertx.kafka.client.producer.KafkaProducerRecord
import java.util.logging.Level

class KafkaLogger(config: JsonObject) : LoggerPublisher(config) {
    private val servers = config.getString("Servers", "localhost:9092")
    private val configs = config.getJsonObject("Configs")
    private val topicName = config.getString("TopicName", "Gateway")
    private val keyName = config.getString("KeyName", null)

    @Volatile
    private var producer: KafkaProducer<String, String>? = null

    override fun open(): Future<Unit> {
        return try {
            val config: MutableMap<String, String> = HashMap()
            config["bootstrap.servers"] = servers

            config["key.serializer"] = "org.apache.kafka.common.serialization.StringSerializer"
            config["value.serializer"] = "org.apache.kafka.common.serialization.StringSerializer"

            configs?.forEach {
                config[it.key] = it.value.toString()
            }

            producer = KafkaProducer.create(vertx, config)
            logger.info("Kafka producer created for topic [$topicName]")
            Future.succeededFuture(Unit)
        } catch (e: LinkageError) {
            // Kafka loads default classes by name during static initialization.
            logger.log(Level.SEVERE, "Kafka producer initialization failed", e)
            Future.failedFuture(e)
        } catch (e: Exception) {
            logger.log(Level.SEVERE, "Kafka producer creation failed", e)
            Future.failedFuture(e)
        }
    }

    override fun close(): Future<Unit> {
        val promise = Promise.promise<Unit>()
        producer?.close()
        producer = null
        promise.complete()
        return promise.future()
    }

    override fun isEnabled(): Boolean {
        return producer != null
    }

    override fun publish(topic: Topic, payload: Buffer) {
        val destination = topicName?:topic.systemName
        val key = keyName?:topic.getBrowsePathOrNode().toString()
        val record = KafkaProducerRecord.create<String, String>(destination, key, payload.toString())
        send(record, 1)
    }

    override fun publish(topics: List<Topic>, payload: Buffer) {
        val record = KafkaProducerRecord.create<String, String>(topicName, payload.toString())
        send(record, topics.size)
    }

    private fun send(record: KafkaProducerRecord<String, String>, count: Int) {
        val client = checkNotNull(producer) { "Kafka producer is closed" }
        client.send(record).onSuccess { metadata ->
            valueCounterOutput += count
            logger.fine {
                "Kafka send completed: topic=${metadata.topic} partition=${metadata.partition} offset=${metadata.offset} values=$count"
            }
        }.onFailure { error ->
            logger.log(Level.SEVERE, "Kafka send failed for topic [${record.topic()}]", error)
        }
    }
}
