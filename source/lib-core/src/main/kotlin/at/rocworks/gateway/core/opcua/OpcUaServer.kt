package at.rocworks.gateway.core.opcua

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.EventBus
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.ComponentLogger
import at.rocworks.gateway.core.opcua.server.OpcUaServerInstance
import at.rocworks.gateway.core.service.SubscribeRetry
import at.rocworks.gateway.core.service.TopicSubscriber

import io.vertx.core.Promise
import io.vertx.core.json.JsonObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class OpcUaServer(config: JsonObject): Component(config) {
    private val id: String = config.getString("Id", "")
    private val logger = ComponentLogger.getLogger(this::class.java.simpleName, id)
    private val eventBus = EventBus(logger)

    private val topics : List<Topic>

    val bindPort: Int = config.getInteger("Port", 4840)
    val bindPath: String = config.getString("Path", "server")

    val manufacturerName = "Rocworks"
    val productName = "Automation Gateway OPC UA Server"
    val productUri = "https://github.com/vogler75/automation-gateway"
    val softwareVersion = "1"
    val buildNumber = "1"
    val buildDate= ""

    val bindAddresses:  List<String>
    var endpointAddresses: List<String> = listOf()
    val securityPolicies = listOf("None","Basic128Rsa15","Basic256","Basic256Sha256","Aes128_Sha256_RsaOaep","Aes256_Sha256_RsaPss")

    private var serverInstance : OpcUaServerInstance? = null

    @Volatile private var topicSubscriber: TopicSubscriber? = null
    internal var subscribeRetry = SubscribeRetry()

    private val writeValueQueueSize = 100
    private var writeValueQueueFull = false
    private val writeValueQueue = ArrayBlockingQueue<DataPoint>(100)
    private var writeValueThread : Thread? = null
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
                logger.warning("Write queue is full! [${writeValueQueueSize}]")
            }
        }
    }

    private fun writerThread() = thread(start = true) {
        logger.info("Writer thread with queue size [${writeValueQueue.remainingCapacity()}]")
        while (!writeValueStop.get()) {
            writeValueQueue.poll(10, TimeUnit.MILLISECONDS)?.let { data ->
                try {
                    eventBus.requestPublishDataPoint(vertx, data)
                } catch (e: Exception) {
                    logger.warning("Can't write value of [${data.topic}]: ${e.message}")
                }
            }
        }
    }

    init {
        topics = config
            .getJsonArray("Topics")
            ?.asSequence()
            ?.filterIsInstance<JsonObject>()
            ?.mapNotNull { it.getString("Topic") }
            ?.map { Topic.parseTopic(it) }
            ?.filter { it.dataFormat == Topic.Format.Json }
            ?.toList()
            ?:listOf()

        bindAddresses = config.getJsonArray("BindAddresses")?.filterIsInstance<String>()
            ?: listOf("0.0.0.0")

        logger.info("BindAddresses: ${bindAddresses.joinToString(", ")}")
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
                // we must do this in a thread because getHostnames takes some time, and we don't want to block the verticle
                endpointAddresses = config.getJsonArray("EndpointAddresses")?.filterIsInstance<String>()
                    ?: HostnameUtil.getHostnames(HostnameUtil.getHostname()).toList()
                logger.info("EndpointAddresses: ${endpointAddresses.joinToString(", ")}")

                // start the writer thread
                writeValueThread = writerThread()

                // start the server instance
                OpcUaServerInstance(this).let {
                    serverInstance = it
                    it.startup()
                    topicSubscriber = TopicSubscriber(vertx, logger, id, topics, subscribeRetry, lastValues = true, onMessage = ::valueConsumerDataPoint).also { it.start() }
                }
                startPromise.complete()
            } catch (e: Exception) {
                // Milo does not tell the address and the reason
                val noEndpoint = e.message?.contains("No endpoints bound") == true
                val address = "${bindAddresses.joinToString(", ")} port $bindPort"
                if (noEndpoint) logger.severe("Can't listen on $address, is the port in use? [${e.message}]")
                else logger.severe("Failed to start OPC UA server: ${e.message}")
                close()
                if (noEndpoint) startPromise.fail("Can't listen on $address, is the port in use?") else startPromise.fail(e)
            } catch (e: LinkageError) {
                close()
                startPromise.fail(e)
            }
        }
    }

    /** Waits until the port is closed. */
    private fun close() {
        topicSubscriber?.stop()
        writeValueStop.set(true)
        try {
            serverInstance?.shutdown()
        } catch (e: Exception) {
            logger.warning("Error while stopping the OPC UA server: $e")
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
            val topic = data.topic
            val value = data.value
            if (value.hasNoValue()) return
            logger.finest { "Got value $topic $value" }
            serverInstance?.gatewayNodes?.setDataPoint(data)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
}