package org.octopusden.octopus.vcsfacade.config

import org.apache.catalina.connector.Connector
import org.apache.coyote.http11.AbstractHttp11Protocol
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.octopusden.octopus.vcsfacade.service.ContentValidator
import org.springframework.boot.autoconfigure.web.ServerProperties
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.springframework.test.util.ReflectionTestUtils
import org.springframework.util.unit.DataSize
import org.springframework.web.multipart.support.StandardServletMultipartResolver
import java.nio.file.Files
import java.nio.file.Path

class ProvisioningConfigTest {
    private val tomcatDefault = DataSize.ofMegabytes(2)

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
            ProvisioningConfig.maxSwallowSize(ProvisioningProperties(maxContentSize = DataSize.ofMegabytes(10)), tomcatDefault),
        )
        assertEquals(
            2 * 1024 * 1024,
            ProvisioningConfig.maxSwallowSize(ProvisioningProperties(maxContentSize = DataSize.ofKilobytes(1)), tomcatDefault),
        )
        assertEquals(
            Int.MAX_VALUE,
            ProvisioningConfig.maxSwallowSize(ProvisioningProperties(maxContentSize = DataSize.ofGigabytes(4)), tomcatDefault),
        )
    }

    @Test
    fun `a larger configured swallow size is kept, a smaller one is raised`() {
        val properties = ProvisioningProperties(maxContentSize = DataSize.ofMegabytes(10))
        assertEquals(
            DataSize.ofMegabytes(100).toBytes().toInt(),
            ProvisioningConfig.maxSwallowSize(properties, DataSize.ofMegabytes(100)),
        )
        assertEquals(
            (2 * (DataSize.ofMegabytes(10).toBytes() + 64 * 1024)).toInt(),
            ProvisioningConfig.maxSwallowSize(properties, DataSize.ofMegabytes(1)),
        )
        assertEquals(Int.MAX_VALUE, ProvisioningConfig.maxSwallowSize(properties, DataSize.ofGigabytes(8)))
    }

    @Test
    fun `an unlimited configured swallow size stays unlimited`() {
        val properties = ProvisioningProperties(maxContentSize = DataSize.ofMegabytes(10))
        assertEquals(-1, ProvisioningConfig.maxSwallowSize(properties, DataSize.ofBytes(-1)))
        assertEquals(-1, ProvisioningConfig.maxSwallowSize(properties, DataSize.ofMegabytes(-5)))
    }

    private fun connectorWith(configured: DataSize): AbstractHttp11Protocol<*> {
        val connector = Connector("org.apache.coyote.http11.Http11NioProtocol")
        val factory = TomcatServletWebServerFactory()
        val server = ServerProperties().apply { tomcat.maxSwallowSize = configured }
        ProvisioningConfig()
            .swallowLimit(ProvisioningProperties(maxContentSize = DataSize.ofMegabytes(10)), server)
            .customize(factory)
        factory.tomcatConnectorCustomizers.forEach { it.customize(connector) }
        return connector.protocolHandler as AbstractHttp11Protocol<*>
    }

    @Test
    fun `the swallow limit is set on the connector`() {
        assertEquals(2 * (DataSize.ofMegabytes(10).toBytes() + 64 * 1024), connectorWith(tomcatDefault).maxSwallowSize.toLong())
    }

    @Test
    fun `the operator's larger swallow size reaches the connector`() {
        assertEquals(DataSize.ofMegabytes(100).toBytes(), connectorWith(DataSize.ofMegabytes(100)).maxSwallowSize.toLong())
        assertEquals(-1, connectorWith(DataSize.ofBytes(-1)).maxSwallowSize)
    }

    private fun zipsFor(tempDir: Path?) =
        ProvisioningConfig().uploadedZips(ProvisioningProperties(tempDir = tempDir), ContentValidator(1024))

    @Test
    fun `the default temp directory needs no check, an existing writable one is accepted`(
        @TempDir dir: Path,
    ) {
        zipsFor(null)
        zipsFor(dir)
    }

    @Test
    fun `a temp directory that is missing, a file or not writable stops the start`(
        @TempDir dir: Path,
    ) {
        val missing = dir.resolve("missing")
        val file = Files.createFile(dir.resolve("a-file"))
        val locked = Files.createDirectory(dir.resolve("locked"))
        val failures = mutableListOf<Path>(missing, file)
        if (locked.toFile().setWritable(false) && !Files.isWritable(locked)) failures.add(locked)
        failures.forEach {
            val exception = assertThrows(IllegalStateException::class.java) { zipsFor(it) }
            assertTrue(exception.message!!.contains("vcs-facade.provisioning.temp-dir"), exception.message)
            assertTrue(exception.message!!.contains(it.toString()), exception.message)
        }
        locked.toFile().setWritable(true)
    }
}
