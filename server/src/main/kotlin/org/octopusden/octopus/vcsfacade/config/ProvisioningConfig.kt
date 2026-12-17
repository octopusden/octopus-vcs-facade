package org.octopusden.octopus.vcsfacade.config

import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import jakarta.servlet.MultipartConfigElement
import org.apache.coyote.http11.AbstractHttp11Protocol
import org.octopusden.octopus.vcsfacade.controller.ProvisioningController
import org.octopusden.octopus.vcsfacade.security.ConditionalOnProvisioningEnabled
import org.octopusden.octopus.vcsfacade.service.ContentPusher
import org.octopusden.octopus.vcsfacade.service.ContentValidator
import org.octopusden.octopus.vcsfacade.service.JGitContentPusher
import org.octopusden.octopus.vcsfacade.service.RepositoryCreator
import org.octopusden.octopus.vcsfacade.service.UploadedZips
import org.springdoc.core.customizers.OperationCustomizer
import org.springframework.boot.autoconfigure.web.ServerProperties
import org.springframework.boot.web.embedded.tomcat.TomcatConnectorCustomizer
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.boot.web.servlet.MultipartConfigFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.util.unit.DataSize
import org.springframework.web.multipart.MultipartResolver
import org.springframework.web.multipart.support.StandardServletMultipartResolver
import java.lang.reflect.AnnotatedElement
import java.nio.file.Files
import java.nio.file.Path

/**
 * Upload handling and API description of the provisioning endpoint, only while provisioning is on; with it off, Spring Boot's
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
     * answer, and never less than Tomcat's own default. An operator's `server.tomcat.max-swallow-size` is raised to
     * that when it is lower, and kept when it is higher or negative (unlimited). Left as it is while provisioning is off.
     */
    @Bean
    fun swallowLimit(
        properties: ProvisioningProperties,
        serverProperties: ServerProperties,
    ): WebServerFactoryCustomizer<TomcatServletWebServerFactory> =
        WebServerFactoryCustomizer { factory ->
            factory.addConnectorCustomizers(
                TomcatConnectorCustomizer { connector ->
                    (connector.protocolHandler as? AbstractHttp11Protocol<*>)?.maxSwallowSize =
                        maxSwallowSize(properties, serverProperties.tomcat.maxSwallowSize)
                },
            )
        }

    @Bean
    fun contentValidator(properties: ProvisioningProperties): ContentValidator = ContentValidator(properties.maxContentSize.toBytes())

    /**
     * A configured `vcs-facade.provisioning.temp-dir` must be an existing, writable directory: checked here so a wrong
     * setting stops the start, instead of failing every create with a 500. The default, `java.io.tmpdir`, is not checked.
     *
     * @throws IllegalStateException when the configured directory is missing, not a directory or not writable
     */
    @Bean
    fun uploadedZips(
        properties: ProvisioningProperties,
        validator: ContentValidator,
    ): UploadedZips {
        val tempDir = properties.tempDir
        if (tempDir == null) return UploadedZips(Path.of(System.getProperty("java.io.tmpdir")), validator)
        check(Files.isDirectory(tempDir) && Files.isWritable(tempDir)) {
            "vcs-facade.provisioning.temp-dir '$tempDir' must be an existing directory that the server can write to"
        }
        return UploadedZips(tempDir, validator)
    }

    // The properties check that both are set when provisioning is enabled.
    @Bean
    fun contentPusher(properties: ProvisioningProperties): ContentPusher =
        JGitContentPusher(
            checkNotNull(properties.commitAuthor.name) { "The commit author name is not set" },
            checkNotNull(properties.commitAuthor.email) { "The commit author email is not set" },
        )

    /**
     * springdoc copies the `@ResponseStatus` of every `@ControllerAdvice` method that applies to a controller into each
     * of its operations, so the provisioning operations would list statuses they never answer (and 202, the status of
     * a deferred result, which they never use). This keeps only the statuses the controller declares with
     * `@ApiResponse`, on the method or the class. Other controllers' operations are left as they are.
     */
    @Bean
    fun provisioningDeclaredResponses(): OperationCustomizer =
        OperationCustomizer { operation, handlerMethod ->
            if (handlerMethod.beanType == ProvisioningController::class.java) {
                val declared = mutableSetOf<String>()
                listOf<AnnotatedElement>(handlerMethod.method, handlerMethod.beanType).forEach { element ->
                    AnnotatedElementUtils
                        .findMergedRepeatableAnnotations(element, ApiResponse::class.java, ApiResponses::class.java)
                        .mapTo(declared) { it.responseCode }
                }
                operation.responses?.keys?.retainAll(declared)
            }
            operation
        }

    @Bean
    fun repositoryCreator(pusher: ContentPusher): RepositoryCreator = RepositoryCreator(pusher)

    companion object {
        private const val REQUEST_OVERHEAD_BYTES = 64L * 1024
        private const val TOMCAT_DEFAULT_SWALLOW_BYTES = 2L * 1024 * 1024

        /**
         * The `maxSwallowSize` for [properties]: what they need, or [configured] (`server.tomcat.max-swallow-size`)
         * when that is larger. A negative [configured] means unlimited and is kept as `-1`.
         */
        internal fun maxSwallowSize(
            properties: ProvisioningProperties,
            configured: DataSize,
        ): Int {
            if (configured.isNegative) return -1
            val needed = maxOf(TOMCAT_DEFAULT_SWALLOW_BYTES, 2 * (properties.maxContentSize.toBytes() + REQUEST_OVERHEAD_BYTES))
            return maxOf(needed, configured.toBytes()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}
