package at.rocworks.gateway.logger

import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.logger.LoggerPublisher
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.json.JsonObject

import io.vertx.kafka.client.producer.KafkaProducer
import io.vertx.kafka.client.producer.KafkaProducerRecord
import org.apache.kafka.common.KafkaException
import org.apache.kafka.common.errors.AuthenticationException
import org.apache.kafka.common.errors.AuthorizationException
import org.apache.kafka.common.errors.RetriableException
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level

class KafkaLogger(config: JsonObject) : LoggerPublisher(config) {
    companion object {
        private const val CHECK_TIMEOUT = "10000" // milliseconds
    }

    private val servers = config.getString("Servers", "localhost:9092")
    private val configs = config.getJsonObject("Configs")
    private val topicName = config.getString("TopicName", "Gateway")
    private val keyName = config.getString("KeyName", null)

    @Volatile
    private var producer: KafkaProducer<String, String>? = null

    // The producer connects in the background, and an open one does not show if the brokers are reachable
    override val isConnectedWhenOpen get() = topicName == null
    private var check: Check? = null
    private val pending = AtomicInteger() // values that the producer has, but the brokers have not confirmed

    internal var connectRetryPause = 5000L // ms
    internal var closeTime = 10_000L // ms, without a limit Kafka waits up to two minutes for brokers that are not reachable
    override val connectRetryTime get() = connectRetryPause

    private class Check {
        var client: KafkaProducer<String, String>? = null
    }

    private fun producerConfig(): MutableMap<String, String> {
        val config: MutableMap<String, String> = HashMap()
        config["bootstrap.servers"] = servers

        config["key.serializer"] = "org.apache.kafka.common.serialization.StringSerializer"
        config["value.serializer"] = "org.apache.kafka.common.serialization.StringSerializer"

        configs?.forEach {
            config[it.key] = it.value.toString()
        }
        return config
    }

    private fun createProducer(config: Map<String, String>): KafkaProducer<String, String> = try {
        KafkaProducer.create(vertx, config)
    } catch (e: KafkaException) {
        throw e.cause ?: e // only the cause contains the reason
    }

    override fun open(): Future<Unit> {
        return try {
            producer = createProducer(producerConfig())
            startCheck()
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
        if (isFinalStop) return closeFinally()
        val promise = Promise.promise<Unit>()
        producer?.close()
        producer = null
        synchronized(this) {
            check?.client?.close()
            check = null
        }
        promise.complete()
        return promise.future()
    }

    /**
     * The sent values are not in the queue anymore, so this waits until the brokers have them. The close method of the
     * producer itself does not wait. Without brokers each value blocks the producer for up to a minute, and its close
     * method is behind them.
     */
    private fun closeFinally(): Future<Unit> {
        synchronized(this) {
            check?.client?.unwrap()?.close(Duration.ZERO) // has no values
            check = null
        }
        val client = producer ?: return Future.succeededFuture()
        producer = null // errors of the last values must not start the check again
        val closed = client.asStream().close(closeTime)
        return closed.timeout(closeTime, TimeUnit.MILLISECONDS).recover {
            if (closed.isComplete) return@recover closed
            pending.get().let { if (it > 0) logger.warning("The brokers have not answered in time, [$it] values are lost") }
            vertx.executeBlocking(Callable { client.unwrap().close(Duration.ZERO) }, false).compose { closed } // lets the waiting values fail
        }.mapEmpty()
    }

    /**
     * Asks for the topic until a broker answers. Without this an idle logger would not notice that they are reachable
     * again. It needs its own producer, because the other one would answer from its cache.
     */
    @Synchronized
    private fun startCheck() {
        if (check != null || topicName == null || producer == null) return
        checkTopic(Check().also { check = it })
    }

    private fun checkTopic(current: Check) {
        // To create a producer can take a while, and it fails if the names of the brokers are unknown
        vertx.executeBlocking(Callable { openCheck(current) }, false).compose { it!!.partitionsFor(topicName) }.onComplete { result ->
            synchronized(this) {
                if (check !== current) return@onComplete
                if (result.succeeded()) {
                    check = null
                    current.client?.close()
                    connectionStatus.connected()
                } else {
                    connectionStatus.disconnected(result.cause())
                    vertx.setTimer(connectRetryTime) { checkTopic(current) }
                }
            }
        }
    }

    private fun openCheck(current: Check): KafkaProducer<String, String> {
        current.client?.let { return it }
        val config = producerConfig()
        config["max.block.ms"] = CHECK_TIMEOUT
        config.computeIfPresent("client.id") { _, id -> "$id-check" }
        config.remove("transactional.id")
        val client = createProducer(config)
        synchronized(this) {
            if (check === current) return client.also { current.client = it }
        }
        client.close()
        throw IllegalStateException("Kafka producer is closed")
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
        pending.addAndGet(count)
        client.send(record).onComplete { pending.addAndGet(-count) }.onSuccess { metadata ->
            valuesWritten(count)
            connectionStatus.connected()
            logger.fine {
                "Kafka send completed: topic=${metadata.topic} partition=${metadata.partition} offset=${metadata.offset} values=$count"
            }
        }.onFailure { error ->
            // After the stop it can be all values of a queue
            logger.log(if (producer === client) Level.SEVERE else Level.FINE, "Kafka send failed for topic [${record.topic()}]", error)
            writeFailed()
            valuesLost(count) // the block is not repeated
            if (error is RetriableException || error is AuthenticationException || error is AuthorizationException) {
                connectionStatus.disconnected(error)
                if (producer === client) startCheck()
            } else {
                connectionStatus.error(error)
            }
        }
    }
}
