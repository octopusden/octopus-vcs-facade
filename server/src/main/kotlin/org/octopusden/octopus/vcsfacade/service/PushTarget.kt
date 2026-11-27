package org.octopusden.octopus.vcsfacade.service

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
