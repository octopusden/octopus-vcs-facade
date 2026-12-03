package org.octopusden.octopus.vcsfacade.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.springframework.context.annotation.ConditionContext
import org.springframework.core.type.AnnotatedTypeMetadata
import org.springframework.mock.env.MockEnvironment
import java.util.stream.Stream

class IndexingEnabledConditionTest {
    private val condition = IndexingEnabledCondition()
    private val context = mock(ConditionContext::class.java)
    private val metadata = mock(AnnotatedTypeMetadata::class.java)
    private val environment = MockEnvironment()

    init {
        doReturn(environment).`when`(context).environment
    }

    @ParameterizedTest
    @MethodSource("cases")
    fun `matches only when opensearch and valkey are enabled`(
        opensearch: String?,
        valkey: String?,
        expected: Boolean,
    ) {
        opensearch?.let { environment.setProperty("vcs-facade.opensearch.enabled", it) }
        valkey?.let { environment.setProperty("valkey.enabled", it) }

        assertEquals(expected, condition.matches(context, metadata))
    }

    companion object {
        @JvmStatic
        fun cases(): Stream<Arguments> =
            Stream.of(
                Arguments.of(null, null, false),
                Arguments.of(null, "true", true),
                Arguments.of("false", "true", false),
                Arguments.of("TRUE", "true", true),
                Arguments.of("true", "TRUE", true),
                Arguments.of("FALSE", "true", false),
                Arguments.of("true", "false", false),
                Arguments.of("true", null, false),
            )
    }
}
