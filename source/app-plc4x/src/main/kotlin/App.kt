import at.rocworks.gateway.core.bacnet.BacNetServer
import at.rocworks.gateway.core.opcua.KeyStoreLoader
import at.rocworks.gateway.core.service.Common
import at.rocworks.gateway.core.service.Component
import at.rocworks.gateway.core.service.GatewayLogManager
import at.rocworks.gateway.logger.ImplyLogger
import at.rocworks.gateway.logger.influx.InfluxDBLogger
import at.rocworks.gateway.logger.iotdb.IoTDBLogger
import at.rocworks.gateway.logger.JdbcLogger
import at.rocworks.gateway.logger.KafkaLogger
import at.rocworks.gateway.logger.neo4j.Neo4jLogger
import at.rocworks.gateway.logger.opensearch.OpenSearchLogger

import kotlin.Throws
import kotlin.jvm.JvmStatic

import io.vertx.core.json.JsonObject

import java.lang.Exception
import java.util.logging.Logger

object App {
    @Throws(Exception::class)
    @JvmStatic
    fun main(args: Array<String>) {
        System.setProperty("java.util.logging.manager", GatewayLogManager.CLASS_NAME)
        System.setProperty("io.netty.util.HashedWheelTimer.maxInstances", "0") // suppress warning for many PLC connections
        val vertx = Common.createVertx()
        val logger = Logger.getLogger(javaClass.simpleName)

        fun factory(type: Component.ComponentType, config: JsonObject): Component? {
            return Component.defaultFactory(type, config) ?: when (type) {
                Component.ComponentType.BacNetServer     -> BacNetServer(config)
                Component.ComponentType.InfluxDBLogger   -> InfluxDBLogger.create(config)
                Component.ComponentType.IoTDBLogger      -> IoTDBLogger(config)
                Component.ComponentType.KafkaLogger      -> KafkaLogger(config)
                Component.ComponentType.JdbcLogger       -> JdbcLogger(config)
                Component.ComponentType.Plc4xDriver      -> Plc4xDriver(config)
                Component.ComponentType.Neo4jLogger      -> Neo4jLogger(config)
                Component.ComponentType.OpenSearchLogger -> OpenSearchLogger(config)
                Component.ComponentType.ImplyLogger      -> ImplyLogger(config)
                else -> {
                    logger.severe("Unknown component type [${type}]")
                    null
                }
            }
        }

        KeyStoreLoader.init()
        Common.initLogging()
        Common.initGateway(args, vertx, ::factory)
    }
}
