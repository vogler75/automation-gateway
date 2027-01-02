package at.rocworks.gateway.core.bacnet

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.SubscribeRetry
import at.rocworks.gateway.core.service.TopicSubscriber

import com.serotonin.bacnet4j.LocalDevice
import com.serotonin.bacnet4j.npdu.ip.IpNetworkBuilder
import com.serotonin.bacnet4j.transport.DefaultTransport

import io.vertx.core.Promise
import io.vertx.core.json.JsonObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class BacNetServer(config: JsonObject) : Component(config) {
    private val id: String = config.getString("Id", "")
    private val logger = ComponentLogger.getLogger(this::class.java.simpleName, id)
    private val eventBus = EventBus(logger)

    private val topics: List<Pair<Topic, Int?>>  // Topic + optional explicit ObjectId

    private val deviceId: Int = config.getInteger("DeviceId", 1234)
    private val port: Int = config.getInteger("Port", 47808)
    private val bindAddress: String = config.getString("BindAddress", "0.0.0.0")
    private val broadcastAddress: String = config.getString("BroadcastAddress", "255.255.255.255")
    private val deviceName: String = config.getString("DeviceName", "Automation Gateway BACnet Server")
    private val announceInterval: Int = config.getInteger("AnnounceInterval", 60) // seconds, 0 = disabled

    private var localDevice: LocalDevice? = null
    private var gatewayObjects: BacNetGatewayObjects? = null

    @Volatile private var topicSubscriber: TopicSubscriber? = null
    internal var subscribeRetry = SubscribeRetry()

    private val writeValueQueueSize = 100
    private var writeValueQueueFull = false
    private val writeValueQueue = ArrayBlockingQueue<DataPoint>(100)
    private var writeValueThread: Thread? = null
    private var announceTimer: Long? = null
    private val writeValueStop = AtomicBoolean(false)

    fun writeValue(data: DataPoint) {
        try {
            writeValueQueue.add(data)
            if (writeValueQueueFull) {
                writeValueQueueFull = false
                logger.warning("Write queue not full anymore. [${writeValueQueue.size}]")
            }
        } catch (e: IllegalStateException) {
            if (!writeValueQueueFull) {
                writeValueQueueFull = true
                logger.warning("Write queue is full! [$writeValueQueueSize]")
            }
        }
    }

    private fun writerThread() = thread(start = true) {
        logger.info("Writer thread with queue size [${writeValueQueue.remainingCapacity()}]")
        while (!writeValueStop.get()) {
            writeValueQueue.poll(10, TimeUnit.MILLISECONDS)?.let { data ->
                eventBus.requestPublishDataPoint(vertx, data)
            }
        }
    }

    init {
        topics = config
            .getJsonArray("Topics")
            ?.asSequence()
            ?.filterIsInstance<JsonObject>()
            ?.mapNotNull { entry ->
                val topicStr = entry.getString("Topic") ?: return@mapNotNull null
                val topic = Topic.parseTopic(topicStr)
                if (topic.dataFormat != Topic.Format.Json) return@mapNotNull null
                val objectId = entry.getInteger("ObjectId")
                Pair(topic, objectId)
            }
            ?.toList()
            ?: listOf()

        logger.info("BACnet device [$deviceId] on port [$port]")
    }

    override fun getComponentGroup(): ComponentGroup {
        return ComponentGroup.Server
    }

    override fun getComponentId(): String {
        return id
    }

    override fun getComponentConfig(): JsonObject {
        return config
    }

    override fun start(startPromise: Promise<Void>) {
        super.start()
        writeValueStop.set(false)
        thread {
            try {
                val network = IpNetworkBuilder()
                    .withPort(port)
                    .withLocalBindAddress(bindAddress)
                    .withBroadcast(broadcastAddress, 24)
                    .build()

                val transport = DefaultTransport(network)
                val device = LocalDevice(deviceId, transport)
                localDevice = device

                device.writePropertyInternal(
                    com.serotonin.bacnet4j.type.enumerated.PropertyIdentifier.objectName,
                    com.serotonin.bacnet4j.type.primitive.CharacterString(deviceName)
                )

                val gateway = BacNetGatewayObjects(device, this, logger)
                gateway.preRegisterTopics(topics)

                device.initialize()
                gatewayObjects = gateway

                writeValueThread = writerThread()

                logger.info("Subscribing to [${topics.size}] topics")
                topicSubscriber = TopicSubscriber(vertx, logger, id, topics.map { it.first }, subscribeRetry, lastValues = true, onMessage = ::valueConsumerDataPoint).also { it.start() }

                device.sendLocalBroadcast(device.getIAm())
                logger.info("BACnet server started on port [$port] with device ID [$deviceId], sent I-Am broadcast")

                if (announceInterval > 0) {
                    announceTimer = vertx.setPeriodic(announceInterval * 1000L) {
                        device.sendLocalBroadcast(device.getIAm())
                        logger.fine { "Sent periodic I-Am broadcast (interval=${announceInterval}s)" }
                    }
                    logger.info("Periodic I-Am broadcast every ${announceInterval}s")
                }
                startPromise.complete()
            } catch (e: Exception) {
                logger.severe("Failed to start BACnet server: ${e.message}")
                close()
                startPromise.fail(e)
            } catch (e: LinkageError) {
                close()
                startPromise.fail(e)
            }
        }
    }

    /** Waits until the port is closed. */
    private fun close() {
        announceTimer?.let(vertx::cancelTimer) // Vert.x does not know that it belongs to this component
        topicSubscriber?.stop()
        writeValueStop.set(true)
        try {
            localDevice?.terminate()
        } catch (e: Exception) {
            logger.warning("Error terminating BACnet device: ${e.message}")
        }
    }

    override fun stop(stopPromise: Promise<Void>) {
        super.stop()
        thread {
            close()
            stopPromise.complete()
        }
    }

    private fun valueConsumerDataPoint(data: DataPoint) {
        try {
            val value = data.value
            if (value.hasNoValue()) return
            logger.finest { "Got value ${data.topic} $value" }
            gatewayObjects?.setDataPoint(data)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}
