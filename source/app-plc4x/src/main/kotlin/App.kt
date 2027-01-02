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

        val factories = mapOf<Component.ComponentType, (JsonObject) -> Component>(
            Component.ComponentType.BacNetServer     to ::BacNetServer,
            Component.ComponentType.InfluxDBLogger   to InfluxDBLogger.Companion::create,
            Component.ComponentType.IoTDBLogger      to ::IoTDBLogger,
            Component.ComponentType.KafkaLogger      to ::KafkaLogger,
            Component.ComponentType.JdbcLogger       to ::JdbcLogger,
            Component.ComponentType.Plc4xDriver      to ::Plc4xDriver,
            Component.ComponentType.Neo4jLogger      to ::Neo4jLogger,
            Component.ComponentType.OpenSearchLogger to ::OpenSearchLogger,
            Component.ComponentType.ImplyLogger      to ::ImplyLogger
        )

        fun factory(type: Component.ComponentType, config: JsonObject): Component? {
            return Component.defaultFactory(type, config) ?: factories[type]?.invoke(config).also {
                if (it == null) logger.severe("Unknown component type [${type}]")
            }
        }

        KeyStoreLoader.init()
        Common.initLogging()
        Common.initGateway(args, vertx, Component.DEFAULT_TYPES + factories.keys, ::factory)
    }
}
