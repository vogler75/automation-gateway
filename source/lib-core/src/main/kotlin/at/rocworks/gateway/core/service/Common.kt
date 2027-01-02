package at.rocworks.gateway.core.service

import at.rocworks.gateway.core.config.ConfigFile
import at.rocworks.gateway.core.config.ConfigLogin
import at.rocworks.gateway.core.config.ConfigService
import at.rocworks.gateway.core.data.*
import at.rocworks.gateway.core.graphql.ConfigServer
import io.vertx.config.ConfigRetriever
import io.vertx.config.ConfigRetrieverOptions
import io.vertx.config.ConfigStoreOptions
import io.vertx.core.Vertx
import io.vertx.core.VertxOptions
import io.vertx.core.json.JsonObject
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.file.Path
import java.security.Security
import java.util.concurrent.Callable
import java.util.concurrent.TimeUnit
import java.util.logging.LogManager
import java.util.logging.Logger

object Common {
    const val BUS_ROOT_URI_LOG = "Log"
    const val BUS_ROOT_URI_RAW = "Raw"

    private val logger = Logger.getLogger(javaClass.simpleName)

    private lateinit var configFileName : String

    fun createVertx(options: VertxOptions = VertxOptions()): Vertx {
        // On Windows Native Image the Vert.x DNS resolver can stall the first GC.
        // Select the JDK resolver before Vert.x starts, respecting explicit overrides.
        if (System.getProperty("org.graalvm.nativeimage.imagecode") == "runtime" &&
            System.getProperty("os.name").startsWith("Windows") &&
            System.getProperty("vertx.disableDnsResolver") == null
        ) {
            System.setProperty("vertx.disableDnsResolver", "true")
        }
        return Vertx.vertx(options)
    }

    //private var configFileName : String = "config"
    //private var configFileAvailable : Boolean = false

    fun initLogging() {
        try {
            println("Loading logging.properties...")
            val initialFile = File("logging.properties")
            val targetStream: InputStream = FileInputStream(initialFile)
            LogManager.getLogManager().readConfiguration(targetStream)
        } catch (e: Exception) {
            try {
                println("Using default logging.properties...")
                val stream = this::class.java.classLoader.getResourceAsStream("logging.properties")
                LogManager.getLogManager().readConfiguration(stream)
            } catch (e: Exception) {
                println("Unable to read default logging.properties!")
            }
        }
    }

    private fun getConfigFileName(configFileName: String): Pair<Boolean, String> {
        var configFileAvailable: Boolean
        var effectiveConfigFileName: String?

        try {
            getConfigFileFormat(configFileName) // This may throw an exception and its handling is required
            effectiveConfigFileName = configFileName.takeIf { File(it).exists() }

            if (effectiveConfigFileName != null) {
                configFileAvailable = true
            } else {
                logger.warning("Config file $configFileName does not exist.")
                configFileAvailable = false
                effectiveConfigFileName = null
            }
        } catch (e: Exception) {
            effectiveConfigFileName = when {
                File("$configFileName.json").exists() -> "$configFileName.json"
                File("$configFileName.yaml").exists() -> "$configFileName.yaml"
                else -> {
                    logger.warning("No config file $configFileName.[json|yaml] found.")
                    null
                }
            }
            configFileAvailable = effectiveConfigFileName != null
        }

        return Pair(configFileAvailable, effectiveConfigFileName ?: "")
    }

    /** An uploaded file replaces the one that is loaded at the next start. */
    private fun getUploadFile(configFileName: String): ConfigFile {
        val (isAvailable, effectiveConfigFileName) = getConfigFileName(configFileName)
        val hasFormat = configFileName.endsWith(".yaml") || configFileName.endsWith(".json")
        return ConfigFile(Path.of(if (isAvailable) effectiveConfigFileName else if (hasFormat) configFileName else "$configFileName.yaml"))
    }

    private fun env(name: String): String? = System.getenv(name)?.trim()?.ifEmpty { null }

    /** Null if the listener is not wanted or can't be used. The gateway works without it. */
    private fun getConfigPort(name: String): Int? {
        val value = env(name) ?: return null
        val port = value.toIntOrNull()
        if (port == null || port !in 0..65535) logger.severe("$name=$value is no port, this listener is not started!")
        return port?.takeIf { it in 1..65535 }
    }

    fun initGateway(args: Array<String>,
                    vertx: Vertx,
                    types: Set<Component.ComponentType> = Component.DEFAULT_TYPES, // of the factory
                    factory: (Component.ComponentType, JsonObject) -> Component?) {
        try {
            // Required for SecurityPolicy.Aes256_Sha256_RsaPss
            Security.addProvider(BouncyCastleProvider())

            // Register Message Types
            vertx.eventBus().registerDefaultCodec(Topic::class.java, CodecTopic())
            vertx.eventBus().registerDefaultCodec(TopicValue::class.java,CodecTopicValue())
            vertx.eventBus().registerDefaultCodec(DataPoint::class.java,CodecDataPoint())

            val shutdown = GatewayShutdown(vertx).also { it.register() }

            // Config Filename
            configFileName = if (args.isNotEmpty()) args[0] else System.getenv("GATEWAY_CONFIG") ?: "config"

            // Optional listeners to change the configuration
            val httpPort = getConfigPort("GATEWAY_CONFIG_HTTP")
            val apiPort = getConfigPort("GATEWAY_CONFIG_PORT")
            val configHost = env("GATEWAY_CONFIG_HOST") ?: "127.0.0.1"
            val login = if (httpPort == null && apiPort == null) null else try {
                ConfigLogin(vertx, System.getenv("ADMIN_PASSWORD"), env("JWT_SECRET"))
            } catch (e: IllegalArgumentException) {
                logger.severe("The configuration API and the upload page are not started: ${e.message}!")
                null
            }

            // Http Server
            if (httpPort != null && login != null) try {
                // Waits, so that no component can take the port before
                vertx.deployVerticle(WebConfig(login, httpPort, configHost) { getUploadFile(configFileName) })
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
            } catch (e: Exception) {
                logger.warning("The gateway continues without the upload page")
            }

            // Config file
            val retry = (System.getenv("GATEWAY_CONFIG_RETRY") ?: "0").toIntOrNull() ?: 0
            var result = getConfigFileName(configFileName)
            while (!result.first && retry > 0) {
                Thread.sleep(retry * 1000L)
                result = getConfigFileName(configFileName)
            }

            if (!result.first) {
                logger.info("Stopping Gateway.")
                vertx.close()
            } else {
                // Retrieve Config
                retrieveConfig(vertx, result.second)?.let { config ->
                    // Go through the configuration file
                    config.getConfig().onComplete { cfg ->
                        if (shutdown.isRunning) return@onComplete
                        logger.info("Loading Configuration...")
                        if (cfg.succeeded()) {
                            // The constructors of the components can take long
                            vertx.executeBlocking(Callable { ComponentHandler(vertx, ConfigFile.plain(cfg.result()), shutdown, factory) }, false).map { it!! }.onSuccess { componentHandler ->
                                if (shutdown.isRunning) return@onSuccess
                                val service = ConfigService(vertx, componentHandler, ConfigFile(Path.of(result.second)), types)
                                componentHandler.configService = service
                                if (apiPort != null && login != null) {
                                    vertx.deployVerticle(ConfigServer(service, login, apiPort, configHost))
                                        .onFailure { logger.warning("The gateway continues without the configuration API") }
                                } else {
                                    logger.info("Config GraphQL Server not started.")
                                }
                            }.onFailure { if (!shutdown.isRunning) logger.severe("The components can't be started: $it") }
                        } else {
                            println("Missing or invalid $configFileName file! ${cfg.cause().message}")
                            config.close()
                            vertx.close()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun getConfigFileFormat(configFileName: String) : String {
        return if (configFileName.endsWith(".yaml")) "yaml"
        else if (configFileName.endsWith(".json")) "json"
        else {
            throw Exception("Unknown config file format ${configFileName}!")
        }
    }

    private fun retrieveConfig(vertx: Vertx, configFileName: String): ConfigRetriever? {
        logger.info("Gateway config file: $configFileName")
        val format = getConfigFileFormat(configFileName)

        return ConfigRetriever.create(
            vertx,
            ConfigRetrieverOptions().addStore(
                ConfigStoreOptions()
                    .setType("file")
                    .setFormat(format)
                    .setConfig(JsonObject().put("path", configFileName))
            )
        )
    }
}
