package org.octopusden.octopus.vcsfacade.service

import java.net.URI

/**
 * How a push authenticates.
 */
sealed class PushAuth {
    data class Basic(
        val username: String,
        val password: String,
    ) : PushAuth() {
        override fun toString() = "Basic(username=$username)"
    }

    data class Bearer(
        val token: String,
    ) : PushAuth() {
        override fun toString() = "Bearer"
    }
}

/**
 * Where and how to push: the repository's HTTP clone URL as the provider reports it, and the credential.
 */
data class PushTarget(
    val cloneUrl: String,
    val auth: PushAuth,
)

/**
 * Whether [url] and [baseUrl] have the same scheme, host and port, the default port of the scheme (80, 443)
 * standing for no port. Anything that is not an absolute URL with a host is not the same.
 */
internal fun hasSameOrigin(
    url: String,
    baseUrl: String,
): Boolean {
    val a = originOf(url)
    return a != null && a == originOf(baseUrl)
}

private fun originOf(url: String): Triple<String, String, Int>? {
    val uri = runCatching { URI(url) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase() ?: return null
    val port = uri.port.takeIf { it != -1 } ?: when (scheme) {
        "http" -> 80
        "https" -> 443
        else -> -1
    }
    return Triple(scheme, host, port)
}
