package org.octopusden.octopus.vcsfacade.config

import org.apache.catalina.connector.Connector
import org.apache.coyote.http11.AbstractHttp11Protocol
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.util.unit.DataSize
import org.springframework.web.multipart.support.StandardServletMultipartResolver

class ProvisioningConfigTest {
    @Test
    fun `the multipart limits follow max-content-size`() {
        val limits = ProvisioningConfig().multipartConfigElement(ProvisioningProperties(maxContentSize = DataSize.ofMegabytes(10)))
        assertEquals(DataSize.ofMegabytes(10).toBytes(), limits.maxFileSize)
        // room for the text parts and the multipart framing, nothing more
        assertEquals(DataSize.ofMegabytes(10).toBytes() + 64 * 1024, limits.maxRequestSize)
    }

    @Test
    fun `the default limit is 50 MB`() {
        val limits = ProvisioningConfig().multipartConfigElement(ProvisioningProperties())
        assertEquals(DataSize.ofMegabytes(50).toBytes(), limits.maxFileSize)
    }

    @Test
    fun `the multipart resolver parses lazily`() {
        val resolver = ProvisioningConfig().multipartResolver()
        assertEquals(StandardServletMultipartResolver::class.java, resolver.javaClass)
        assertTrue(ReflectionTestUtils.getField(resolver, "resolveLazily") as Boolean)
    }

    @Test
    fun `the swallow limit is twice the request limit, never below Tomcat's default`() {
        val tenMegabytes = DataSize.ofMegabytes(10).toBytes()
        assertEquals(
            (2 * (tenMegabytes + 64 * 1024)).toInt(),
            ProvisioningConfig.maxSwallowSize(ProvisioningProperties(maxContentSize = DataSize.ofMegabytes(10))),
        )
        assertEquals(2 * 1024 * 1024, ProvisioningConfig.maxSwallowSize(ProvisioningProperties(maxContentSize = DataSize.ofKilobytes(1))))
        assertEquals(Int.MAX_VALUE, ProvisioningConfig.maxSwallowSize(ProvisioningProperties(maxContentSize = DataSize.ofGigabytes(4))))
    }

    @Test
    fun `the swallow limit is set on the connector`() {
        val connector = Connector("org.apache.coyote.http11.Http11NioProtocol")
        val factory = TomcatServletWebServerFactory()
        ProvisioningConfig().swallowLimit(ProvisioningProperties(maxContentSize = DataSize.ofMegabytes(10))).customize(factory)
        factory.tomcatConnectorCustomizers.forEach { it.customize(connector) }
        assertEquals(
            2 * (DataSize.ofMegabytes(10).toBytes() + 64 * 1024),
            (connector.protocolHandler as AbstractHttp11Protocol<*>).maxSwallowSize.toLong(),
        )
    }
}
