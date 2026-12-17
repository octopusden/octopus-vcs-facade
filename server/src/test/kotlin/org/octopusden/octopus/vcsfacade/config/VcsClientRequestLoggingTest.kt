package org.octopusden.octopus.vcsfacade.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketBasicCredentialProvider
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClassicClient
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClient
import org.octopusden.octopus.infrastructure.bitbucket.client.BitbucketClientParametersProvider
import org.octopusden.octopus.infrastructure.client.commons.ClientParametersProvider
import org.octopusden.octopus.infrastructure.client.commons.StandardBearerTokenCredentialProvider
import org.octopusden.octopus.infrastructure.gitea.client.GiteaClassicClient
import org.octopusden.octopus.infrastructure.gitea.client.GiteaClient
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.util.Base64

/**
 * The external-systems clients log through Feign's `Slf4jLogger` on the `GiteaClient` / `BitbucketClient` loggers.
 * Their request logging must never include the `Authorization` header or any credential.
 */
class VcsClientRequestLoggingTest {
    private val context = LoggerFactory.getILoggerFactory() as LoggerContext
    private val clientLoggers = listOf(GiteaClient::class.java, BitbucketClient::class.java).map { context.getLogger(it) }
    private val originalLevels = mutableMapOf<Logger, Level?>()
    private val appender = ListAppender<ILoggingEvent>()
    private lateinit var server: HttpServer

    @Volatile
    private var receivedAuthorization: String? = null

    @BeforeEach
    fun setUp() {
        appender.context = context
        appender.start()
        clientLoggers.forEach {
            originalLevels[it] = it.level
            it.level = Level.DEBUG
            it.addAppender(appender)
        }
        server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        server.createContext("/api/v1/repos/org/repo") { exchange ->
            receivedAuthorization = exchange.requestHeaders.getFirst("Authorization")
            respond(exchange, GITEA_REPOSITORY)
        }
        server.createContext("/rest/api/1.0/projects/ORG/repos/repo") { exchange ->
            receivedAuthorization = exchange.requestHeaders.getFirst("Authorization")
            respond(exchange, BITBUCKET_REPOSITORY)
        }
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
        clientLoggers.forEach {
            it.detachAppender(appender)
            it.level = originalLevels[it]
        }
        appender.stop()
    }

    @Test
    fun `gitea client does not log credentials`() {
        val client = GiteaClassicClient(
            object : ClientParametersProvider {
                override fun getApiUrl() = baseUrl()

                override fun getAuth() = StandardBearerTokenCredentialProvider(TOKEN)
            },
        )

        assertEquals("repo", client.getRepository("org", "repo").name)

        assertEquals("Bearer $TOKEN", receivedAuthorization)
        assertNoCredentialsLogged(TOKEN)
    }

    @Test
    fun `bitbucket client does not log credentials`() {
        val client = BitbucketClassicClient(
            object : BitbucketClientParametersProvider {
                override fun getApiUrl() = baseUrl()

                override fun getAuth() = BitbucketBasicCredentialProvider(USERNAME, PASSWORD)
            },
        )

        assertEquals("repo", client.getRepository("ORG", "repo").name)

        val basicValue = Base64.getEncoder().encodeToString("$USERNAME:$PASSWORD".toByteArray())
        assertEquals("Basic $basicValue", receivedAuthorization)
        assertNoCredentialsLogged(PASSWORD, basicValue)
    }

    private fun assertNoCredentialsLogged(vararg secrets: String) {
        val messages = appender.list.map { it.formattedMessage }
        assertTrue(messages.any { it.contains("---> GET") }, "no request line was logged: $messages")
        messages.forEach { message ->
            secrets.forEach { assertFalse(message.contains(it), "credential logged: $message") }
            assertFalse(AUTHORIZATION_HEADER.containsMatchIn(message), "Authorization header logged: $message")
            assertFalse(message.contains(RESPONSE_BODY_MARKER), "response body logged: $message")
        }
    }

    private fun baseUrl() = "http://localhost:${server.address.port}"

    private fun respond(
        exchange: HttpExchange,
        body: String,
    ) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private companion object {
        const val TOKEN = "secret-token"
        const val USERNAME = "svc-user"
        const val PASSWORD = "secret-password"
        const val RESPONSE_BODY_MARKER = "response-body-marker"
        val AUTHORIZATION_HEADER = Regex("authorization\\s*:", RegexOption.IGNORE_CASE)

        const val GITEA_REPOSITORY = """
            {"id": 1, "name": "repo", "full_name": "org/repo", "avatar_url": "https://git.example.org/$RESPONSE_BODY_MARKER.png"}
        """
        const val BITBUCKET_REPOSITORY = """
            {"id": 1, "name": "repo", "slug": "repo", "links": {"clone": [{"href": "https://git.example.org/$RESPONSE_BODY_MARKER.git", "name": "http"}]}, "project": {"id": 1, "key": "ORG"}}
        """
    }
}
