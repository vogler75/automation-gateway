package at.rocworks.gateway.core.mqtt

import io.vertx.mqtt.MqttClientOptions
import javax.net.ssl.SSLException

/** Without [trustAll] the certificate must be known to the trust store of the JVM, and issued for the host name */
fun MqttClientOptions.setTls(ssl: Boolean, trustAll: Boolean): MqttClientOptions {
    setSsl(ssl)
    setTrustAll(trustAll)
    // Vert.x refuses TLS connections when this is not set, an empty text turns the check of the host name off
    setHostnameVerificationAlgorithm(if (trustAll) "" else "HTTPS")
    return this
}

/** Vert.x reports every failed TLS handshake with the same text, the reason is only in the cause */
fun connectErrorText(error: Throwable?): String = when {
    error == null -> ""
    error is SSLException && error.cause != null -> "$error: ${error.cause}"
    else -> error.toString()
}
