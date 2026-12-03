package org.octopusden.octopus.vcsfacade.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.context.properties.bind.BindException
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The switch is read as a boolean, so every spelling Spring accepts picks the same side everywhere.
 * The stand-in configs carry the same annotations as the real ones, which the last test checks.
 */
class ProvisioningConditionTest {
    private val runner = ApplicationContextRunner().withUserConfiguration(EnabledConfig::class.java, DisabledConfig::class.java)

    private fun chosen(vararg properties: String): List<String> {
        var names = emptyList<String>()
        runner.withPropertyValues(*properties).run { context ->
            assertNull(context.startupFailure)
            names = context.getBeansOfType(Marker::class.java).values.map { it.name }
        }
        return names
    }

    @Test
    fun `missing property means disabled`() = assertEquals(listOf("disabled"), chosen())

    @ParameterizedTest
    @ValueSource(strings = ["false", "off", "no", "0", "FALSE"])
    fun `false spellings mean disabled`(value: String) = assertEquals(listOf("disabled"), chosen("vcs-facade.provisioning.enabled=$value"))

    @ParameterizedTest
    @ValueSource(strings = ["true", "on", "yes", "1", "TRUE"])
    fun `true spellings mean enabled`(value: String) = assertEquals(listOf("enabled"), chosen("vcs-facade.provisioning.enabled=$value"))

    @Test
    fun `a value that is no boolean fails startup`() {
        runner.withPropertyValues("vcs-facade.provisioning.enabled=maybe").run { context ->
            val failure = generateSequence(context.startupFailure) { it.cause }.filterIsInstance<BindException>().firstOrNull()
            assertNotNull(failure)
        }
    }

    @Test
    fun `real configs use the conditions`() {
        assertNotNull(WebSecurityConfig::class.java.getAnnotation(ConditionalOnProvisioningEnabled::class.java))
        assertNotNull(AnonymousSecurityConfig::class.java.getAnnotation(ConditionalOnProvisioningDisabled::class.java))
    }

    class Marker(
        val name: String,
    )

    @Configuration
    @ConditionalOnProvisioningEnabled
    class EnabledConfig {
        @Bean
        fun enabledMarker() = Marker("enabled")
    }

    @Configuration
    @ConditionalOnProvisioningDisabled
    class DisabledConfig {
        @Bean
        fun disabledMarker() = Marker("disabled")
    }
}
