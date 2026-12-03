package org.octopusden.octopus.vcsfacade.client

import feign.RequestInterceptor
import feign.RequestTemplate

/**
 * Sets the `Authorization` header from the current token on every attempt. Feign reuses the template on a retry, and
 * `header` appends, so the old value is removed first: a rotated token is sent once, a dropped token is not sent.
 */
internal class BearerTokenInterceptor(
    private val tokenSupplier: () -> String?,
) : RequestInterceptor {
    override fun apply(template: RequestTemplate) {
        template.removeHeader(AUTHORIZATION)
        tokenSupplier()?.let { template.header(AUTHORIZATION, "Bearer $it") }
    }

    private companion object {
        const val AUTHORIZATION = "Authorization"
    }
}
