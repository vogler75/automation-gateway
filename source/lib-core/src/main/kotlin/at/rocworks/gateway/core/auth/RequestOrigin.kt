package at.rocworks.gateway.core.auth

import io.vertx.core.http.HttpServerRequest

/**
 * True if a browser sends the request for the page of another site. Other clients have no Origin, and desktop clients one
 * that is no web address, for example electron://altair. Hidden frames of web pages have the origin "null".
 */
fun HttpServerRequest.isFromOtherSite(): Boolean {
    val origin = getHeader("Origin") ?: return getHeader("Sec-Fetch-Site") in setOf("cross-site", "same-site")
    val scheme = origin.substringBefore("://", "").lowercase()
    if (scheme.isEmpty()) return true
    return scheme in setOf("http", "https") && !origin.substringAfter("://").equals(getHeader("Host") ?: authority()?.toString(), ignoreCase = true)
}
