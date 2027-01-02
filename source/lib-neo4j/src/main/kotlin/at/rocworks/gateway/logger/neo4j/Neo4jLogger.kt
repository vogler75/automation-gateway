package at.rocworks.gateway.logger.neo4j

import at.rocworks.gateway.core.data.DataPoint
import at.rocworks.gateway.core.data.Topic
import at.rocworks.gateway.core.logger.LoggerBase
import at.rocworks.gateway.core.service.ServiceHandler
import io.vertx.core.Future
import io.vertx.core.Promise
import io.vertx.core.buffer.Buffer
import io.vertx.core.eventbus.DeliveryOptions
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import io.vertx.servicediscovery.Status

import java.util.concurrent.TimeUnit

import kotlin.Any
import kotlin.Boolean
import kotlin.Exception
import kotlin.String
import kotlin.Unit

import org.neo4j.driver.*
import org.neo4j.driver.Values.parameters
import org.neo4j.driver.exceptions.ClientException
import org.neo4j.driver.exceptions.SecurityException

import java.net.URI
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

import kotlin.concurrent.thread

class Neo4jLogger(config: JsonObject) : LoggerBase(config) {
    private val url = config.getString("Url", "bolt://localhost:7687")
    private val username = config.getString("Username", "neo4j")
    private val password = config.getString("Password", "password")

    // It opens files. The constructor is also used to check a configuration, and then nobody closes it.
    private val lazyDriver = lazy { GraphDatabase.driver( url, AuthTokens.basic( username, password ) ) }
    private val driver : Driver by lazyDriver

    init {
        val scheme = URI(url).scheme
        require(scheme != null && Regex("(bolt|neo4j)(\\+.+)?", RegexOption.IGNORE_CASE).matches(scheme)) { "Url must start with neo4j:// or bolt://" }
    }

    private var session : Session? = null
    private val schemaObservers = CopyOnWriteArrayList<ServiceHandler>()

    // A node has only its current value, an older one must not replace it
    override val fillGaps get() = false

    private val writePathStop = AtomicBoolean(false)
    private val writePathIds = ConcurrentHashMap.newKeySet<Value>()
    private val writePathQueue = LinkedBlockingQueue<Pair<Value, DataPoint>>()

    private val opcWriteNodesQuery = """
            UNWIND ${"$"}records AS record
            MERGE (n:OpcUaNode {
              System : record.System,
              NodeId : record.NodeId
            }) 
            SET n += {
              Status : record.Status,
              Value : record.Value,
              DataType: record.DataType,
              ServerTime : record.ServerTime,
              SourceTime : record.SourceTime
            }  
            RETURN ID(n)
            """.trimIndent()

    private val mqttWriteValuesQuery = """
            UNWIND ${"$"}records AS record
            MERGE (n:MqttValue {
              Name: record.Name,
              System : record.System,
              NodeId : record.NodeId
            }) 
            SET n += {
              Value : record.Value,
              Status : record.Status,
              DataType: record.DataType,
              ServerTime :record.ServerTime,
              SourceTime : record.SourceTime              
            } 
            RETURN ID(n)
            """.trimIndent()

    override fun getAdditionalMetrics(): JsonObject {
        return JsonObject().put("Path Queue Size", writePathQueue.size)
    }

    private fun createSchema() {
        val session = driver.session()

        // create indexes
        session.run("""
            CREATE INDEX IF NOT EXISTS
            FOR (n:MqttNode)
            ON (n.System, n.NodeId)
            """.trimIndent())
        session.run("""
            CREATE INDEX IF NOT EXISTS
            FOR (n:MqttValue)
            ON (n.System, n.NodeId)
            """.trimIndent())
        session.run("""
            CREATE INDEX IF NOT EXISTS
            FOR (n:OpcUaNode)
            ON (n.System, n.NodeId)
            """.trimIndent())

        // create schema
        val schemas = config.getJsonArray("Schemas", JsonArray()) ?: JsonArray()
        schemas.filterIsInstance<JsonObject>().map { systemConfig ->
            val system = systemConfig.getString("System")
            val nodeIds = systemConfig.getJsonArray("RootNodes", JsonArray(listOf("i=85"))).filterIsInstance<String>()
            fetchSchema(system, nodeIds).onComplete {
                logger.info("Write Graph [${system}] [${it.result().first}]")
                //File("${system}.json").writeText(it.result().second.encodePrettily())
                if (it.result().first) {
                    thread { writeSchemaToDb(session, system, it.result().second) }
                }
            }
        }
    }

    private fun fetchSchema(system: String, nodeIds: List<String>): Future<Pair<Boolean, JsonArray>> { // TODO: copied from GraphQLServer
        val promise = Promise.promise<Pair<Boolean, JsonArray>>()
        val serviceHandler = ServiceHandler(vertx, logger).also(schemaObservers::add)
        val type = Topic.SystemType.Opc.name
        logger.info("Wait for service [${system}]...")
        var done = false
        serviceHandler.observeService(type, system) { record ->
            if (record.status == Status.UP && !done) {
                logger.info("Request schema [${system}] [${nodeIds.joinToString(",")}] ...")
                vertx.eventBus().request<JsonArray>(
                    "${type}/${system}/Schema",
                    JsonObject().put("NodeIds", nodeIds),
                    DeliveryOptions().setSendTimeout(60000L*10)) // TODO: configurable?
                .onComplete {
                    done = true
                    logger.info("Schema response [${system}] [${it.succeeded()}] [${it.cause()?.message ?: ""}]")
                    val result = (it.result()?.body()?: JsonArray())
                    promise.complete(Pair(it.succeeded(), result))
                }
            }
        }
        return promise.future()
    }

    private fun writeSchemaToDb(session: Session, system: String, schema: JsonArray) {
        try {
            logger.info("Write schema to graph database...")
            val tStart = Instant.now()

            // Create and get system
            val systemId = session.run("MERGE (s:OpcUaSystem { DisplayName: \$DisplayName }) RETURN ID(s)",
                parameters("DisplayName", system)).single()[0]

            schema.filterIsInstance<JsonObject>().forEach { rootNode ->
                session.executeWrite { tx ->
                    // Create root node
                    val rootId = tx.run(
                        """
                        MERGE (n:OpcUaRoot {System: ${"$"}System, NodeId: ${"$"}NodeId}) 
                        SET n += {
                          NodeClass: ${"$"}NodeClass,
                          BrowseName: ${"$"}BrowseName,
                          DisplayName: ${"$"}DisplayName
                        }
                        RETURN ID(n)
                        """.trimIndent(),
                        parameters(
                            "System", system,
                            "NodeId", rootNode.getValue("NodeId"),
                            "NodeClass", rootNode.getValue("NodeClass"),
                            "BrowseName", rootNode.getValue("BrowseName"),
                            "DisplayName", rootNode.getValue("DisplayName"))
                    ).single()[0]

                    // System to root node relation
                    tx.run("""
                        MATCH (n1:OpcUaSystem) WHERE ID(n1) = ${"$"}SystemId
                        MATCH (n2:OpcUaRoot) WHERE ID(n2) = ${"$"}RootId
                        MERGE (n1)-[:HAS]->(n2)
                        """.trimIndent(),
                        parameters("SystemId", systemId, "RootId", rootId))

                    fun addNodes(parent: Value, nodes: JsonArray) {
                        val rows = mutableListOf<Map<String, Any?>>()
                        val items = nodes.filterIsInstance<JsonObject>()
                        items.forEach {
                            val node = HashMap<String, Any>()
                            node["NodeId"] = it.getString("NodeId")
                            node["NodeClass"] = it.getString("NodeClass")
                            node["BrowseName"] = it.getString("BrowseName")
                            node["BrowsePath"] = it.getString("BrowsePath")
                            node["DisplayName"] = it.getString("DisplayName")
                            node["ReferenceType"] = it.getString("ReferenceType")
                            rows.add(node)
                        }
                        val res = tx.run(
                            """
                            UNWIND ${"$"}rows AS node
                            MATCH (n1) WHERE ID(n1) = ${"$"}Parent
                            MERGE (n2:OpcUaNode {System: ${"$"}System, NodeId: node.NodeId})
                            SET n2 += {
                              NodeClass : node.NodeClass,
                              BrowseName : node.BrowseName,
                              BrowsePath : node.BrowsePath,
                              DisplayName : node.DisplayName
                            }
                            MERGE (n1)-[:HAS {ReferenceType: node.ReferenceType}]->(n2)
                            RETURN ID(n2)
                            """.trimIndent(),
                            parameters(
                                "Parent", parent,
                                "System", system,
                                "rows", rows
                            )
                        )
                        //logger.info("Wrote ${rows.size} nodes.")
                        items.zip(res.list()).forEach {
                            val nextNodes = it.first.getJsonArray("Nodes")
                            if (nextNodes != null && !nextNodes.isEmpty) {
                                addNodes(it.second[0], nextNodes)
                            }
                        }
                    }
                    addNodes(rootId, rootNode.getJsonArray("Nodes", JsonArray()))
                }
            }
            val duration = Duration.between(tStart, Instant.now())
            val seconds = duration.seconds + duration.nano/1_000_000_000.0
            logger.warning("Writing schema to graph database took [${seconds}]s")

        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun open(): Future<Unit> {
        logger.info("Open $username")
        val promise = Promise.promise<Unit>()
        try {
            createSchema()
            session = driver.session()
            writePathStop.set(false)
            thread(start = true, block = ::writeMqttNodesThread)
            promise.complete()
        } catch (e: Exception) {
            promise.fail(e.message)
        }
        return promise.future()
    }

    override fun close(): Future<Unit> {
        val promise = Promise.promise<Unit>()
        writePathStop.set(true)
        schemaObservers.forEach { it.close() }
        session?.close()
        session = null
        if (lazyDriver.isInitialized()) driver.close()
        promise.complete()
        return promise.future()
    }

    override fun isEnabled(): Boolean {
        return session != null
    }

    override fun writeExecutor() {
        val opcNodes = mutableListOf<DataPoint>()
        val mqttNodes = mutableListOf<DataPoint>()
        val size = pollDatapointBlock { point ->
            logger.finest { "Write topic ${point.topic}" }
            when (val systemType = point.topic.systemType) {
                Topic.SystemType.Opc -> {
                    opcNodes.add(point)
                }
                Topic.SystemType.Mqtt -> {
                    mqttNodes.add(point)
                }
                else -> {
                    logger.warning("$systemType not supported!")
                }
            }
        }
        try {
            if (opcNodes.isNotEmpty()) writeOpcNodes(opcNodes)
            if (mqttNodes.isNotEmpty()) writeMqttNodes(mqttNodes)
            commitDatapointBlock()
            val written = opcNodes.size + mqttNodes.size
            valuesWritten(written)
            valuesLost(size - written)
            if (written > 0) connectionStatus.connected()
        } catch (e: Exception) {
            logger.severe("Error writing batch [${e.message}]")
            writeFailed()
            // The server has refused the values, but not the user
            if (e is ClientException && e !is SecurityException) connectionStatus.error(e) else connectionStatus.disconnected(e)
        }
    }

    override fun checkConnection(): Boolean {
        driver.verifyConnectivity()
        return true
    }

    private fun writeOpcNodes(dataPoints: List<DataPoint>) {
        val records = dataPoints.map { point ->
            mapOf("System" to point.topic.systemName,
                "NodeId" to point.topic.topicNode,
                "Status" to point.value.statusAsString(),
                "Value" to point.value.valueAsString(), // TODO: convert types to native ones
                "DataType" to point.value.dataTypeName(),
                "ServerTime" to point.value.serverTimeAsISO(),
                "SourceTime" to point.value.sourceTimeAsISO()
            )
        }
        session?.executeWrite { tx ->
            val result = tx.run(opcWriteNodesQuery, parameters("records", records))
            result.list() // we have to call this, otherwise an error will happen
        }
    }


    private fun writeMqttNodesThread() {
        logger.info("Path writer thread started with queue size [${writePathQueue.remainingCapacity()}]")
        val session = driver.session()
        while (!writePathStop.get()) {
            var data = writePathQueue.poll(10, TimeUnit.MILLISECONDS)
            data?.let { (value, point) ->
                session.executeWrite { tx ->
                    writePathIds.remove(value)
                    writeMqttValuePath(tx, value, point)
                }
            }
        }
    }

    /** Properties can only be simple values or lists of one simple type, everything else is stored as text. */
    internal fun propertyOf(value: Any?): Any? = when (value) {
        is Buffer -> value.toString()
        is JsonObject -> value.toString()
        is Map<*, *> -> JsonObject(value.entries.associate { it.key.toString() to it.value }).toString()
        is JsonArray -> if (isSimpleList(value.list)) value.list else value.toString()
        is List<*> -> if (isSimpleList(value)) value else JsonArray(value).toString()
        is UUID -> value.toString() // not every server version has a type for it
        is Array<*> -> propertyOf(value.toList())
        else -> try {
            Values.value(value)
        } catch (e: ClientException) {
            value.toString()
        }
    }

    private fun isSimpleList(list: List<*>) =
        list.all { it is String } || list.all { it is Boolean } || list.all { it is Int || it is Long } || list.all { it is Float || it is Double }

    private fun writeMqttNodes(dataPoints: List<DataPoint>) {
        val records = dataPoints.map { point ->
            val name = point.topic.getMetricName()
            mapOf("Name" to name,
                "System" to point.topic.systemName,
                "NodeId" to point.topic.getBrowsePathOrNode().toString(),
                "Status" to point.value.statusAsString(),
                "Value" to propertyOf(point.value.value),
                "DataType" to point.value.dataTypeName(),
                "ServerTime" to point.value.serverTimeAsISO(),
                "SourceTime" to point.value.sourceTimeAsISO())
        }
        session?.executeWrite { tx ->
            val result = tx.run(mqttWriteValuesQuery, parameters("records", records))
            val results = result.list()
            val isNewValue = result.consume().counters().nodesCreated() > 0
            if (isNewValue) {
                results.zip(dataPoints).forEach {
                    val id = it.first[0]
                    if (!writePathIds.contains(id)) {
                        writePathIds.add(id)
                        writePathQueue.add(Pair(it.first[0], it.second))
                    }
                }
            }
        }
    }

    private fun writeMqttValuePath(
        tx: TransactionContext,
        mqttValueId: Value,
        point: DataPoint
    ) {
        val browsePath = point.topic.getBrowsePathOrNode().toList()
        val connectQuery =
            "MATCH (n1) WHERE ID(n1) = \$parentId \n" +
            "MATCH (n2) WHERE ID(n2) = \$folderId \n" +
            "MERGE (n1)-[:HAS]->(n2)"

        val (parentId, _) = (listOf(point.topic.systemType.toString(), point.topic.systemName) + browsePath)
            .dropLast(1) // remove the value node
            .fold(Pair(Values.NULL, "")) { pair, name ->
                val path = if (pair.second.isNotEmpty()) pair.second + "/" + name else name
                val folderId = tx.run(
                    "MERGE (n:MqttNode { System: \$System, Path: \$Path, Name: \$Name }) RETURN ID(n)",
                    parameters("System", point.topic.systemName, "Path", path, "Name", name)
                ).single()[0]

                if (!pair.first.isNull) {
                    val parentId = pair.first
                    tx.run(
                        connectQuery,
                        parameters("parentId", parentId, "folderId", folderId)
                    )
                }
                Pair(folderId, path)
            }
        tx.run(
            connectQuery,
            parameters("parentId", parentId, "folderId", mqttValueId)
        )
    }
}