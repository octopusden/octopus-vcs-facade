package org.octopusden.octopus.vcsfacade.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.octopusden.cloud.commons.security.config.AuthServerProperties

class AuthServerUrlNormalizerTest {
    private fun normalized(url: String?): String? =
        AuthServerProperties(url, "my-realm")
            .also { AuthServerUrlNormalizer().postProcessAfterInitialization(it, "authServerProperties") }
            .url

    @Test
    fun `a trailing slash is removed`() = assertEquals("https://auth.example.com", normalized("https://auth.example.com/"))

    @Test
    fun `several trailing slashes are removed`() = assertEquals("https://auth.example.com", normalized("https://auth.example.com//"))

    @Test
    fun `a url without a trailing slash is unchanged`() = assertEquals("https://auth.example.com", normalized("https://auth.example.com"))

    @Test
    fun `a path inside the url is kept`() = assertEquals("https://host/auth", normalized("https://host/auth/"))

    @Test
    fun `a missing url stays missing`() = assertNull(normalized(null))

    @Test
    fun `a blank url is unchanged`() = assertEquals(" ", normalized(" "))

    @Test
    fun `the issuer has a single slash before realms`() {
        val properties = AuthServerProperties("https://auth.example.com/", "my-realm")
        AuthServerUrlNormalizer().postProcessAfterInitialization(properties, "authServerProperties")
        assertEquals("https://auth.example.com/realms/my-realm", properties.issuerUrl)
    }

    @Test
    fun `other beans are returned untouched`() {
        val bean = Any()
        assertSame(bean, AuthServerUrlNormalizer().postProcessAfterInitialization(bean, "other"))
    }
}
