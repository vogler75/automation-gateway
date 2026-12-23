package at.rocworks.gateway.core.opcua.server

import at.rocworks.gateway.core.opcua.KeyStoreLoader
import at.rocworks.gateway.core.opcua.OpcUaServer
import at.rocworks.gateway.core.service.ComponentLogger
import org.bouncycastle.jce.provider.BouncyCastleProvider

import org.eclipse.milo.opcua.sdk.server.AbstractLifecycle
import org.eclipse.milo.opcua.sdk.server.OpcUaServer as MiloOpcUaServer
import org.eclipse.milo.opcua.sdk.server.OpcUaServerConfig
import org.eclipse.milo.opcua.sdk.server.EndpointConfig
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator
import org.eclipse.milo.opcua.sdk.server.identity.CompositeValidator
import org.eclipse.milo.opcua.sdk.server.identity.UsernameIdentityValidator
import org.eclipse.milo.opcua.stack.core.Stack
import org.eclipse.milo.opcua.stack.core.NodeIds
import org.eclipse.milo.opcua.stack.core.security.*
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile
import org.eclipse.milo.opcua.stack.core.types.builtin.DateTime
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode
import org.eclipse.milo.opcua.stack.core.types.structured.*
import org.eclipse.milo.opcua.stack.core.util.validation.ValidationCheck
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig
import java.security.cert.X509Certificate
import java.security.Security

import java.text.SimpleDateFormat
import java.util.*

class OpcUaServerInstance(val config: OpcUaServer) : AbstractLifecycle() {

    private val logger = ComponentLogger.getLogger(this::class.java.simpleName, config.getComponentId())

    private val identityValidator = UsernameIdentityValidator { authChallenge ->
        val username = authChallenge.username
        val password = authChallenge.password

        val adminValid = "admin" == username && "password" == password
        val user1Valid = "user1" == username && "password" == password
        val user2Valid = "user2" == username && "password" == password

        adminValid || user1Valid || user2Valid
    }

    private val gatewayServer: MiloOpcUaServer
    private val trustListManager: FileBasedTrustListManager
    val gatewayNodes: OpcUaGatewayNodes

    companion object {
        init {
            // Required for SecurityPolicy.Aes256_Sha256_RsaPss
            Security.addProvider(BouncyCastleProvider())
        }
    }

    init {
        val keyStore = KeyStoreLoader.keyStoreLoader
        val pkiDir = KeyStoreLoader.getPkiDir()
        trustListManager = FileBasedTrustListManager.createAndInitialize(pkiDir)
        val quarantine = FileBasedCertificateQuarantine.create(pkiDir.resolve("rejected/certs"))
        val certificateStore = MemoryCertificateStore().apply {
            set(
                NodeIds.RsaSha256ApplicationCertificateType,
                CertificateStore.Entry(keyStore.clientKeyPair.private, keyStore.clientCertificateChain)
            )
        }
        val validator = DefaultServerCertificateValidator(
            trustListManager, ValidationCheck.ALL_OPTIONAL_CHECKS, quarantine
        )
        val certificateManager = DefaultCertificateManager(
            DefaultCertificateGroup(trustListManager, certificateStore, quarantine, validator)
        )
        val endpoints = createEndpointConfigurations(keyStore.clientCertificate)

        val serverConfig = OpcUaServerConfig.builder()
            .setProductUri(config.productUri)
            .setApplicationUri(KeyStoreLoader.APPLICATION_URI)
            .setApplicationName(LocalizedText.english(config.productName))
            .setBuildInfo(buildInfo())
            .setCertificateManager(certificateManager)
            .setIdentityValidator(CompositeValidator(AnonymousIdentityValidator.INSTANCE, identityValidator))
            .setEndpoints(endpoints)
            .setLimits(OpcUaServerLimits)
            .build()

        gatewayServer = MiloOpcUaServer(serverConfig) {
            OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build())
        }
        gatewayNodes = OpcUaGatewayNodes(config, gatewayServer)
        gatewayNodes.startup()
    }

    override fun onStartup() {
        Stack.ConnectionLimits.RATE_LIMIT_ENABLED = true
        gatewayServer.startup().get()
    }

    override fun onShutdown() {
        try {
            gatewayNodes.shutdown()
            gatewayServer.shutdown().get()
        } finally {
            trustListManager.close()
        }
    }

    private fun buildInfo(): BuildInfo {
        val dateFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'").apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val buildDate = config.buildDate.let { date ->
            try {
                DateTime(dateFormat.parse(date))
            } catch (t: Throwable) {
                DateTime.NULL_VALUE
            }
        }

        return BuildInfo(
            config.productUri,
            config.manufacturerName,
            config.productName,
            config.softwareVersion,
            config.buildNumber,
            buildDate
        )
    }

    private fun createEndpointConfigurations(certificate: X509Certificate): Set<EndpointConfig> {
        val endpointConfigurations = LinkedHashSet<EndpointConfig>()

        val userTokenPolicies = mutableListOf<UserTokenPolicy>().apply {
            add(OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS)
            add(OpcUaServerConfig.USER_TOKEN_POLICY_USERNAME)
        }

        val bindAddresses: List<String> = config.bindAddresses

        val endpointAddresses: List<String> = config.endpointAddresses

        for (bindAddress in bindAddresses) {
            for (hostname in endpointAddresses) {
                val builder = EndpointConfig.newBuilder()
                    .setTransportProfile(TransportProfile.TCP_UASC_UABINARY)
                    .setBindAddress(bindAddress)
                    .setBindPort(config.bindPort)
                    .setHostname(hostname)
                    .setPath(config.bindPath)
                    .setCertificate(certificate)
                    .addTokenPolicies(*userTokenPolicies.toTypedArray())

                val securityPolicies = config.securityPolicies.mapNotNull {
                    try {
                        SecurityPolicy.valueOf(it)
                    } catch (t: Throwable) {
                        logger.severe(t.message)
                        null
                    }
                }

                if (securityPolicies.isEmpty()) {
                    throw RuntimeException("no security policies configured")
                }

                for (securityPolicy in securityPolicies) {
                    if (securityPolicy == SecurityPolicy.None) {
                        endpointConfigurations.add(
                            builder.copy()
                                .setSecurityPolicy(SecurityPolicy.None)
                                .setSecurityMode(MessageSecurityMode.None)
                                .build()
                        )
                    } else {
                        endpointConfigurations.add(
                            builder.copy()
                                .setSecurityPolicy(securityPolicy)
                                .setSecurityMode(MessageSecurityMode.Sign)
                                .build()
                        )
                        endpointConfigurations.add(
                            builder.copy()
                                .setSecurityPolicy(securityPolicy)
                                .setSecurityMode(MessageSecurityMode.SignAndEncrypt)
                                .build()
                        )
                    }
                }
            }
        }
        return endpointConfigurations
    }
}

