package org.octopusden.octopus.vcsfacade.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.LoggerContextListener
import ch.qos.logback.core.read.ListAppender
import ch.qos.logback.core.spi.FilterReply
import feign.Request
import feign.slf4j.Slf4jLogger
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClient
import org.octopusden.octopus.infrastructure.gitea.client.GiteaClient
import java.nio.charset.StandardCharsets

class VcsClientAuthorizationLogFilterTest {
    private val context = LoggerContext()
    private val filter = VcsClientAuthorizationLogFilter()
    private val clientLoggerNames = listOf(GiteaClient::class.java.name, BitbucketClient::class.java.name)

    private fun decide(
        loggerName: String,
        message: String,
        vararg params: Any?,
    ) = filter.decide(null, context.getLogger(loggerName), Level.DEBUG, message, arrayOf(*params), null)

    @Test
    fun `denies Authorization header lines of client loggers`() {
        clientLoggerNames.forEach { name ->
            listOf(
                "[GiteaClassicClient#getRepository(String)] Authorization: Bearer secret-token",
                "[BitbucketClassicClient#getRepository(String)] Authorization: Basic c2VjcmV0",
                "[Client#call(String[])] authorization: bearer secret-token",
                "[Client#call()] AUTHORIZATION: Basic c2VjcmV0",
                "Authorization: Bearer secret-token",
            ).forEach { assertEquals(FilterReply.DENY, decide(name, it), "$name: $it") }
        }
    }

    @Test
    fun `denies parameterized Authorization header lines`() {
        clientLoggerNames.forEach {
            assertEquals(FilterReply.DENY, decide(it, "[Client#call()] {}: {}", "Authorization", "Bearer secret-token"))
        }
    }

    @Test
    fun `passes other lines of client loggers`() {
        clientLoggerNames.forEach { name ->
            listOf(
                "[Client#call()] Accept: application/json",
                "[Client#call()] ---> GET https://git.example.org/api/v1/repos/a/b HTTP/1.1",
                "[Client#call()] {\"note\":\"see Authorization: header\"}",
                "[Client#call()] X-Authorization: Bearer other",
                "",
            ).forEach { assertEquals(FilterReply.NEUTRAL, decide(name, it), "$name: $it") }
        }
    }

    @Test
    fun `passes Authorization lines of unrelated loggers`() {
        assertEquals(
            FilterReply.NEUTRAL,
            decide("org.example.Other", "[Client#call()] Authorization: Bearer secret-token"),
        )
        assertEquals(FilterReply.NEUTRAL, decide(feign.Logger::class.java.name, "Authorization: Bearer secret-token"))
    }

    @Test
    fun `passes events without a message`() {
        assertEquals(FilterReply.NEUTRAL, decide(GiteaClient::class.java.name, "x"))
        assertEquals(
            FilterReply.NEUTRAL,
            filter.decide(null, context.getLogger(GiteaClient::class.java.name), Level.DEBUG, null, null, null),
        )
    }

    @Test
    fun `the registrar adds the filter once`() {
        VcsClientLogRedaction.register(context)
        VcsClientLogRedaction.register(context)
        assertEquals(1, context.turboFilterList.count { it is VcsClientAuthorizationLogFilter })
    }

    @Test
    fun `the filter survives a context reset`() {
        VcsClientLogRedaction.register(context)
        context.reset()
        assertEquals(1, context.turboFilterList.count { it is VcsClientAuthorizationLogFilter })
        val reply =
            context.turboFilterList.first().decide(
                null,
                context.getLogger(GiteaClient::class.java.name),
                Level.DEBUG,
                "[Client#call()] Authorization: Bearer secret-token",
                null,
                null,
            )
        assertEquals(FilterReply.DENY, reply)
    }

    @Test
    fun `registering twice and resetting leaves one filter and one listener`() {
        VcsClientLogRedaction.register(context)
        VcsClientLogRedaction.register(context)
        context.reset()
        context.reset()
        assertEquals(1, context.turboFilterList.count { it is VcsClientAuthorizationLogFilter })
        assertEquals(1, context.copyOfListenerList.size)
    }

    private class NamedListener(
        val name: String,
        private val onResetAction: (LoggerContext) -> Unit = {},
    ) : LoggerContextListener {
        override fun isResetResistant() = true

        override fun onStart(context: LoggerContext) = Unit

        override fun onReset(context: LoggerContext) = onResetAction(context)

        override fun onStop(context: LoggerContext) = Unit

        override fun onLevelChange(
            logger: ch.qos.logback.classic.Logger,
            level: Level,
        ) = Unit
    }

    @Test
    fun `an earlier reset listener cannot log an Authorization line before the filter is back`() {
        val appender = ListAppender<ILoggingEvent>()
        val logger = context.getLogger(GiteaClient::class.java.name)
        context.addListener(
            NamedListener("early") {
                appender.context = it
                appender.start()
                logger.addAppender(appender)
                logger.level = Level.DEBUG
                logger.debug("[GiteaClient#x] Authorization: Bearer secret")
                logger.debug("[GiteaClient#x] Accept: application/json")
            },
        )
        VcsClientLogRedaction.register(context)

        context.reset()

        val messages = appender.list.map { it.formattedMessage }
        assertTrue(messages.any { it.contains("Accept: application/json") }, messages.toString())
        assertFalse(messages.any { it.contains("Authorization") }, messages.toString())
    }

    @Test
    fun `the listener is first and the others keep their order, also when registering twice`() {
        val a = NamedListener("a")
        val b = NamedListener("b")
        context.addListener(a)
        VcsClientLogRedaction.register(context)
        context.addListener(b)
        VcsClientLogRedaction.register(context)
        VcsClientLogRedaction.register(context)

        val listeners = context.copyOfListenerList
        assertEquals(3, listeners.size)
        assertFalse(listeners[0] is NamedListener, listeners.toString())
        assertEquals(listOf("a", "b"), listeners.filterIsInstance<NamedListener>().map { it.name })
    }

    private class RacingContext(
        private val resetOnFirstRemoval: Boolean,
    ) : LoggerContext() {
        var removals = 0
        private var raced = false

        override fun removeListener(listener: LoggerContextListener) {
            removals++
            super.removeListener(listener)
            if (resetOnFirstRemoval && !raced) {
                raced = true
                reset()
            }
        }
    }

    @Test
    fun `a reset racing with a repeated register does not leave the filter missing`() {
        val racing = RacingContext(true)
        racing.addListener(NamedListener("other"))
        VcsClientLogRedaction.register(racing)

        assertEquals(1, racing.turboFilterList.count { it is VcsClientAuthorizationLogFilter })
        assertFalse(racing.copyOfListenerList[0] is NamedListener, racing.copyOfListenerList.toString())
        val reply =
            racing.turboFilterList.first().decide(
                null,
                racing.getLogger(GiteaClient::class.java.name),
                Level.DEBUG,
                "[Client#call()] Authorization: Bearer secret-token",
                null,
                null,
            )
        assertEquals(FilterReply.DENY, reply)
    }

    @Test
    fun `registering when the listener is already first does not touch the listeners`() {
        val racing = RacingContext(false)
        racing.addListener(NamedListener("other"))
        VcsClientLogRedaction.register(racing)
        val removalsAfterFirst = racing.removals
        VcsClientLogRedaction.register(racing)
        assertEquals(removalsAfterFirst, racing.removals)
    }

    @Nested
    inner class FeignLogging {
        private val appender = ListAppender<ILoggingEvent>()
        private val logger = context.getLogger(GiteaClient::class.java.name)

        @BeforeEach
        fun setUp() {
            context.addTurboFilter(filter)
            filter.start()
            logger.level = Level.DEBUG
            appender.context = context
            appender.start()
            logger.addAppender(appender)
        }

        @AfterEach
        fun tearDown() {
            appender.stop()
            context.stop()
        }

        @Test
        fun `Feign request logging does not leak the Authorization header`() {
            // Slf4jLogger resolves its logger through the global factory, so wrap the context's logger explicitly
            val feignLogger = Slf4jLogger(logger)
            val request =
                Request.create(
                    Request.HttpMethod.POST,
                    "https://git.example.org/api/v1/repos",
                    mapOf(
                        "Authorization" to listOf("Bearer secret-token"),
                        "Accept" to listOf("application/json"),
                    ),
                    "{}".toByteArray(StandardCharsets.UTF_8),
                    StandardCharsets.UTF_8,
                    null,
                )
            val logRequest =
                feign.Logger::class.java.getDeclaredMethod(
                    "logRequest",
                    String::class.java,
                    feign.Logger.Level::class.java,
                    Request::class.java,
                )
            logRequest.isAccessible = true
            logRequest.invoke(feignLogger, "GiteaClassicClient#create()", feign.Logger.Level.FULL, request)

            val messages = appender.list.map { it.formattedMessage }
            assertFalse(messages.any { it.contains("secret-token") }, messages.toString())
            assertTrue(messages.any { it.contains("Accept: application/json") }, messages.toString())
            assertTrue(messages.any { it.contains("---> POST https://git.example.org/api/v1/repos") }, messages.toString())
        }
    }
}
