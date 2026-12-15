package org.octopusden.octopus.vcsfacade.client

import feign.RequestTemplate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.Base64

class AuthorizationInterceptorTest {
    private var token: String? = null
    private var credentials: String? = null
    private val interceptor = AuthorizationInterceptor({ token }, { credentials })

    private fun authorization(template: RequestTemplate) = template.headers()["Authorization"]?.toList()

    private fun basic(value: String) = "Basic " + Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))

    @Test
    fun `the token wins over the credentials`() {
        token = "tok"
        credentials = "user:pass"
        val template = RequestTemplate()
        interceptor.apply(template)
        assertEquals(listOf("Bearer tok"), authorization(template))
    }

    @Test
    fun `the credentials are used when there is no token`() {
        credentials = "user:pass"
        val template = RequestTemplate()
        interceptor.apply(template)
        assertEquals(listOf(basic("user:pass")), authorization(template))
        assertEquals(listOf("Basic dXNlcjpwYXNz"), authorization(template))
    }

    @Test
    fun `a blank token falls back to the credentials`() {
        token = "  "
        credentials = "user:pass"
        val template = RequestTemplate()
        interceptor.apply(template)
        assertEquals(listOf(basic("user:pass")), authorization(template))
    }

    @Test
    fun `no header is sent without a token and credentials`() {
        val template = RequestTemplate()
        interceptor.apply(template)
        assertNull(authorization(template))
        credentials = " "
        interceptor.apply(template)
        assertNull(authorization(template))
    }

    @Test
    fun `a retry on the same template sends only the latest token`() {
        token = "first"
        val template = RequestTemplate()
        interceptor.apply(template)
        token = "second"
        interceptor.apply(template)
        assertEquals(listOf("Bearer second"), authorization(template))
    }

    @Test
    fun `a token that becomes null is no longer sent`() {
        token = "first"
        val template = RequestTemplate()
        interceptor.apply(template)
        token = null
        interceptor.apply(template)
        assertNull(authorization(template))
    }

    @Test
    fun `a retry that switches from the token to the credentials sends only the credentials`() {
        token = "first"
        credentials = "user:pass"
        val template = RequestTemplate()
        interceptor.apply(template)
        token = null
        interceptor.apply(template)
        assertEquals(listOf(basic("user:pass")), authorization(template))
    }

    @Test
    fun `credentials with non-ASCII characters are encoded as UTF-8`() {
        credentials = "usér:pässwörd€"
        val template = RequestTemplate()
        interceptor.apply(template)
        val header = authorization(template)!!.single()
        val decoded = String(Base64.getDecoder().decode(header.removePrefix("Basic ")), Charsets.UTF_8)
        assertEquals("usér:pässwörd€", decoded)
    }
}
