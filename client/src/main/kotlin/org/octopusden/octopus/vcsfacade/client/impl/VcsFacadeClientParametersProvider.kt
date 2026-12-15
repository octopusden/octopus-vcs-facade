package org.octopusden.octopus.vcsfacade.client.impl

interface VcsFacadeClientParametersProvider {
    fun getApiUrl(): String

    fun getTimeRetryInMillis(): Int

    /**
     * The bearer token to send with every request, read again for each request; `null` sends none.
     * Only the repository provisioning endpoints need one.
     */
    fun getBearerToken(): String? = null

    /**
     * The HTTP Basic credentials as `user:password`, read again for each request like the token; `null` sends none.
     * Used only when [getBearerToken] gives no token.
     */
    fun getBasicCredentials(): String? = null

    /**
     * The read timeout of the repository create, in milliseconds: it covers a push of the largest content, which the
     * server finishes before it answers. The create is never retried.
     */
    fun getCreateTimeoutInMillis(): Int = 600_000
}
