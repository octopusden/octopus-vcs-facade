package org.octopusden.octopus.vcsfacade.client

import feign.RequestInterceptor
import feign.RequestTemplate
import java.util.Base64

/**
 * Sets the `Authorization` header from the current credentials on every attempt: `Bearer <token>` when the token is
 * not blank, else `Basic <base64(user:password)>` when the credentials are not blank, else no header. Feign reuses the
 * template on a retry, and `header` appends, so the old value is removed first: a rotated token is sent once, a
 * dropped token is not sent, and a switch from the token to the credentials sends only the credentials.
 */
internal class AuthorizationInterceptor(
    private val tokenSupplier: () -> String?,
    private val credentialsSupplier: () -> String?,
) : RequestInterceptor {
    override fun apply(template: RequestTemplate) {
        template.removeHeader(AUTHORIZATION)
        val token = tokenSupplier()
        val credentials = credentialsSupplier()
        when {
            !token.isNullOrBlank() -> template.header(AUTHORIZATION, "Bearer $token")
            !credentials.isNullOrBlank() ->
                template.header(
                    AUTHORIZATION,
                    "Basic ${Base64.getEncoder().encodeToString(credentials.toByteArray(Charsets.UTF_8))}",
                )
        }
    }

    private companion object {
        const val AUTHORIZATION = "Authorization"
    }
}
