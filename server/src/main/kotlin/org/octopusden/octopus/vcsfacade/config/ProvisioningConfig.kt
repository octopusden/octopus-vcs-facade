package org.octopusden.octopus.vcsfacade.config

import jakarta.servlet.MultipartConfigElement
import org.apache.coyote.http11.AbstractHttp11Protocol
import org.octopusden.octopus.vcsfacade.security.ConditionalOnProvisioningEnabled
import org.octopusden.octopus.vcsfacade.service.ContentPusher
import org.octopusden.octopus.vcsfacade.service.ContentValidator
import org.octopusden.octopus.vcsfacade.service.JGitContentPusher
import org.octopusden.octopus.vcsfacade.service.RepositoryCreator
import org.octopusden.octopus.vcsfacade.service.UploadedZips
import org.springframework.boot.web.embedded.tomcat.TomcatConnectorCustomizer
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.boot.web.servlet.MultipartConfigFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.util.unit.DataSize
import org.springframework.web.multipart.MultipartResolver
import org.springframework.web.multipart.support.StandardServletMultipartResolver
import java.nio.file.Path

/**
 * Upload handling of the provisioning endpoint, only while provisioning is on; with it off, Spring Boot's
 * `spring.servlet.multipart.*` settings and its resolver stay as they were.
 */
@Configuration
@ConditionalOnProvisioningEnabled
class ProvisioningConfig {
    /**
     * The upload limits follow `vcs-facade.provisioning.max-content-size`: the file part may be that large, the
     * whole request that plus room for the other parts and the multipart framing. This replaces Spring Boot's
     * `spring.servlet.multipart.*` limits.
     */
    @Bean
    fun multipartConfigElement(properties: ProvisioningProperties): MultipartConfigElement =
        MultipartConfigFactory()
            .apply {
                setMaxFileSize(properties.maxContentSize)
                setMaxRequestSize(DataSize.ofBytes(properties.maxContentSize.toBytes() + REQUEST_OVERHEAD_BYTES))
            }.createMultipartConfig()

    /**
     * Parses the upload when a handler argument asks for it, not in the `DispatcherServlet` before a handler is chosen.
     * An upload over the limit then fails inside the handler call, where `ProvisioningExceptionHandler` answers 413;
     * parsed up front it would fail before any handler is known, and the catch-all would answer 500.
     * Spring Boot's own resolver backs off when this bean exists; it is the same class, only lazy.
     */
    @Bean
    fun multipartResolver(): MultipartResolver = StandardServletMultipartResolver().apply { setResolveLazily(true) }

    /**
     * Tomcat reads and throws away up to `maxSwallowSize` bytes of a request body it did not read before it answers,
     * and drops the connection beyond that; a client that is still writing then sees a broken pipe instead of the
     * 401, 403, 400 or 413. The limit is twice the request limit, so an upload up to twice too large still gets its
     * answer, and never less than Tomcat's own default. Left as it is while provisioning is off.
     */
    @Bean
    fun swallowLimit(properties: ProvisioningProperties): WebServerFactoryCustomizer<TomcatServletWebServerFactory> =
        WebServerFactoryCustomizer { factory ->
            factory.addConnectorCustomizers(
                TomcatConnectorCustomizer { connector ->
                    (connector.protocolHandler as? AbstractHttp11Protocol<*>)?.maxSwallowSize = maxSwallowSize(properties)
                },
            )
        }

    @Bean
    fun contentValidator(properties: ProvisioningProperties): ContentValidator = ContentValidator(properties.maxContentSize.toBytes())

    @Bean
    fun uploadedZips(
        properties: ProvisioningProperties,
        validator: ContentValidator,
    ): UploadedZips = UploadedZips(properties.tempDir ?: Path.of(System.getProperty("java.io.tmpdir")), validator)

    // The properties check that both are set when provisioning is enabled.
    @Bean
    fun contentPusher(properties: ProvisioningProperties): ContentPusher =
        JGitContentPusher(
            checkNotNull(properties.commitAuthor.name) { "The commit author name is not set" },
            checkNotNull(properties.commitAuthor.email) { "The commit author email is not set" },
        )

    @Bean
    fun repositoryCreator(pusher: ContentPusher): RepositoryCreator = RepositoryCreator(pusher)

    companion object {
        private const val REQUEST_OVERHEAD_BYTES = 64L * 1024
        private const val TOMCAT_DEFAULT_SWALLOW_BYTES = 2L * 1024 * 1024

        /** The `maxSwallowSize` for [properties]. */
        internal fun maxSwallowSize(properties: ProvisioningProperties): Int =
            maxOf(TOMCAT_DEFAULT_SWALLOW_BYTES, 2 * (properties.maxContentSize.toBytes() + REQUEST_OVERHEAD_BYTES))
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
    }
}
