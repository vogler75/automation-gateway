package at.rocworks.gateway.core.bacnet

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.service.ServiceHandler

import com.serotonin.bacnet4j.LocalDevice
import com.serotonin.bacnet4j.npdu.ip.IpNetworkBuilder
import com.serotonin.bacnet4j.transport.DefaultTransport

import io.vertx.core.Promise
import io.vertx.core.eventbus.Message
import io.vertx.core.eventbus.MessageConsumer
import io.vertx.core.json.JsonObject
import io.vertx.servicediscovery.Status
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import kotlin.concurrent.thread

class BacNetServer(config: JsonObject) : Component(config) {
    private val id: String = config.getString("Id", "")
    private val logger = ComponentLogger.getLogger(this::class.java.simpleName, id)
    private val eventBus = EventBus(logger)

    private val topics: List<Pair<Topic, Int?>>  // Topic + optional explicit ObjectId
    private val services: List<Pair<Topic.SystemType, String>>

    private val deviceId: Int = config.getInteger("DeviceId", 1234)
    private val port: Int = config.getInteger("Port", 47808)
    private val bindAddress: String = config.getString("BindAddress", "0.0.0.0")
    private val broadcastAddress: String = config.getString("BroadcastAddress", "255.255.255.255")
    private val deviceName: String = config.getString("DeviceName", "Automation Gateway BACnet Server")
    private val announceInterval: Int = config.getInteger("AnnounceInterval", 60) // seconds, 0 = disabled

    private var localDevice: LocalDevice? = null
    private var gatewayObjects: BacNetGatewayObjects? = null

    private val messageConsumers = mutableListOf<MessageConsumer<DataPoint>>()

    private val writeValueQueueSize = 100
    private var writeValueQueueFull = false
    private val writeValueQueue = ArrayBlockingQueue<DataPoint>(100)
    private var writeValueThread: Thread? = null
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
        writeValueStop.set(false)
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

        services = topics.map { Pair(it.first.systemType, it.first.systemName) }.distinct()

        logger.level = Level.parse(config.getString("LogLevel", "INFO"))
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
        thread {
            try {
                val network = IpNetworkBuilder()
                    .withPort(port)
                    .withLocalBindAddress(bindAddress)
                    .withBroadcast(broadcastAddress, 24)
                    .build()

                val transport = DefaultTransport(network)
                val device = LocalDevice(deviceId, transport)

                device.writePropertyInternal(
                    com.serotonin.bacnet4j.type.enumerated.PropertyIdentifier.objectName,
                    com.serotonin.bacnet4j.type.primitive.CharacterString(deviceName)
                )

                val gateway = BacNetGatewayObjects(device, this, logger)
                gateway.preRegisterTopics(topics)

                device.initialize()
                localDevice = device
                gatewayObjects = gateway

                writeValueThread = writerThread()

                subscribeTopics()

                device.sendLocalBroadcast(device.getIAm())
                logger.info("BACnet server started on port [$port] with device ID [$deviceId], sent I-Am broadcast")

                if (announceInterval > 0) {
                    vertx.setPeriodic(announceInterval * 1000L) {
                        localDevice?.sendLocalBroadcast(localDevice!!.getIAm())
                        logger.fine { "Sent periodic I-Am broadcast (interval=${announceInterval}s)" }
                    }
                    logger.info("Periodic I-Am broadcast every ${announceInterval}s")
                }
                startPromise.complete()
            } catch (e: Exception) {
                logger.severe("Failed to start BACnet server: ${e.message}")
                startPromise.fail(e)
            }
        }
    }

    override fun stop(stopPromise: Promise<Void>) {
        super.stop()
        unsubscribeTopics()
        writeValueStop.set(true)
        try {
            localDevice?.terminate()
        } catch (e: Exception) {
            logger.warning("Error terminating BACnet device: ${e.message}")
        }
        stopPromise.complete()
    }

    private fun subscribeTopics() {
        logger.info("Subscribing to [${topics.size}] topics on [${services.size}] services: ${services.map { "${it.first.name}/${it.second}" }}")
        val handler = ServiceHandler(vertx, logger)
        fun onComplete(ok: Boolean, consumer: MessageConsumer<DataPoint>) {
            logger.fine("Subscription complete: ok=$ok")
            if (ok) messageConsumers.add(consumer)
        }
        fun onMessage(@Suppress("UNUSED_PARAMETER") topic: Topic, message: Message<DataPoint>) {
            valueConsumerDataPoint(message.body())
        }
        val subscribedServices = mutableSetOf<String>()
        services.forEach { it ->
            handler.observeService(it.first.name, it.second) { service ->
                logger.info("Service [${service.name}] type=[${service.type}] changed status [${service.status}]")
                if (service.status == Status.UP) {
                    val serviceTopics = topics
                        .filter { it.first.systemType.name == service.type && it.first.systemName == service.name }
                        .map { it.first }
                    // Unsubscribe first only on reconnect to avoid duplicate subscriptions
                    if (subscribedServices.contains(service.name)) {
                        eventBus.requestUnsubscribeTopics(vertx, this.id, serviceTopics) { _, _ -> }
                    }
                    subscribedServices.add(service.name)
                    serviceTopics.forEach { topic ->
                        logger.fine("Subscribing to topic [$topic]")
                        eventBus.requestSubscribeTopic(vertx, this.id, topic, ::onComplete, ::onMessage)
                    }
                }
            }
        }
    }

    private fun unsubscribeTopics() {
        messageConsumers.forEach { it.unregister() }
        eventBus.requestUnsubscribeTopics(vertx, this.id, topics.map { it.first }) { _, _ -> }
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
