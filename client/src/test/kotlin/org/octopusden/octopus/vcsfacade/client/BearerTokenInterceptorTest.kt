package org.octopusden.octopus.vcsfacade.client

import feign.RequestTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BearerTokenInterceptorTest {
    private var token: String? = "first"
    private val interceptor = BearerTokenInterceptor { token }

    @Test
    fun `a retry on the same template sends only the latest token`() {
        val template = RequestTemplate()
        interceptor.apply(template)
        token = "second"
        interceptor.apply(template)
        assertEquals(listOf("Bearer second"), template.headers()["Authorization"]?.toList())
    }

    @Test
    fun `a token that becomes null is no longer sent`() {
        val template = RequestTemplate()
        interceptor.apply(template)
        token = null
        interceptor.apply(template)
        assertNull(template.headers()["Authorization"])
    }
}
