package at.rocworks.gateway.core.service

import java.util.Properties

/** The version of the gateway. The build writes it into a resource, see build.gradle of lib-core. */
object GatewayVersion {
    val version: String? by lazy {
        javaClass.getResourceAsStream("/at/rocworks/gateway/version.properties")?.use { stream ->
            Properties().also { it.load(stream) }.getProperty("version")
        }
    }
}
