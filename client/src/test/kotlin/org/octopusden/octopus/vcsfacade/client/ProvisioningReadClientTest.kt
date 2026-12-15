package org.octopusden.octopus.vcsfacade.client

import feign.FeignException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.octopusden.octopus.vcsfacade.client.common.dto.GroupExistence
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus
import org.octopusden.octopus.vcsfacade.client.common.exception.ForbiddenException
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidRequestException
import org.octopusden.octopus.vcsfacade.client.common.exception.NotFoundException
import org.octopusden.octopus.vcsfacade.client.common.exception.TargetNotAllowedException
import org.octopusden.octopus.vcsfacade.client.common.exception.UnauthorizedException
import org.octopusden.octopus.vcsfacade.client.common.exception.VcsFacadeException
import org.octopusden.octopus.vcsfacade.client.impl.ClassicVcsFacadeClient
import org.octopusden.octopus.vcsfacade.client.impl.VcsFacadeClientParametersProvider

class ProvisioningReadClientTest {
    private val server = RecordingServer()
    private var token: String? = null
    private var credentials: String? = null

    private val client = ClassicVcsFacadeClient(
        object : VcsFacadeClientParametersProvider {
            override fun getApiUrl() = server.url

            override fun getTimeRetryInMillis() = 10

            override fun getBearerToken() = token

            override fun getBasicCredentials() = credentials
        },
    )

    @AfterEach
    fun tearDown() = server.close()

    private fun lastRequest() = server.requests.last()

    @Test
    fun `group existence uses its path and query`() {
        server.responseBody = """{"exists":true}"""
        assertEquals(GroupExistence(true), client.getGroupExistence(SSH_URL))
        assertEquals("GET", lastRequest().method)
        assertEquals("/rest/api/2/groups", lastRequest().path)
        assertEquals("sshUrl=ssh%3A%2F%2Fgit%40host%2Fgroup%2Frepo.git", lastRequest().query)
    }

    @Test
    fun `repository state uses its path and decodes every field`() {
        server.responseBody =
            """{"status":"PRESENT","marker":"m","defaultBranch":"main","hasCommits":true,"rootCommitMarker":"r"}"""
        assertEquals(RepositoryState(RepositoryStatus.PRESENT, "m", "main", true, "r"), client.getRepositoryState(SSH_URL))
        assertEquals("GET", lastRequest().method)
        assertEquals("/rest/api/2/repository/state", lastRequest().path)
        assertEquals("sshUrl=ssh%3A%2F%2Fgit%40host%2Fgroup%2Frepo.git", lastRequest().query)
    }

    @Test
    fun `repository state decodes a missing repository`() {
        server.responseBody = """{"status":"MISSING","marker":null,"defaultBranch":null,"hasCommits":false,"rootCommitMarker":null}"""
        assertEquals(RepositoryState(RepositoryStatus.MISSING), client.getRepositoryState(SSH_URL))
    }

    @Test
    fun `bearer token is sent when set and re-read on every request`() {
        server.responseBody = """{"exists":false}"""
        token = "first"
        client.getGroupExistence(SSH_URL)
        assertEquals("Bearer first", lastRequest().headers["authorization"])
        token = "second"
        client.getGroupExistence(SSH_URL)
        assertEquals("Bearer second", lastRequest().headers["authorization"])
    }

    @Test
    fun `basic credentials are sent without a token and re-read on every request`() {
        server.responseBody = """{"exists":false}"""
        credentials = "user:pass"
        client.getGroupExistence(SSH_URL)
        assertEquals("Basic dXNlcjpwYXNz", lastRequest().headers["authorization"])
        credentials = "other:secret"
        client.getGroupExistence(SSH_URL)
        assertEquals("Basic b3RoZXI6c2VjcmV0", lastRequest().headers["authorization"])
    }

    @Test
    fun `the token wins over basic credentials`() {
        server.responseBody = """{"exists":false}"""
        token = "first"
        credentials = "user:pass"
        client.getGroupExistence(SSH_URL)
        assertEquals("Bearer first", lastRequest().headers["authorization"])
    }

    @Test
    fun `no authorization header without a token`() {
        server.responseBody = """{"exists":false}"""
        client.getGroupExistence(SSH_URL)
        assertNull(lastRequest().headers["authorization"])
    }

    @Test
    fun `a provider without the token member still works`() {
        val legacy = ClassicVcsFacadeClient(
            object : VcsFacadeClientParametersProvider {
                override fun getApiUrl() = server.url

                override fun getTimeRetryInMillis() = 10
            },
        )
        server.responseBody = """{"exists":false}"""
        legacy.getGroupExistence(SSH_URL)
        assertNull(lastRequest().headers["authorization"])
    }

    @ParameterizedTest(name = "{0} -> {2}")
    @CsvSource(
        "INVALID_CONTENT,400,INVALID_CONTENT",
        "INVALID_REQUEST,400,INVALID_REQUEST",
        "TARGET_NOT_ALLOWED,403,TARGET_NOT_ALLOWED",
        "NOT_FOUND,404,NOT_FOUND",
        "UNAUTHORIZED,401,UNAUTHORIZED",
        "FORBIDDEN,403,FORBIDDEN",
    )
    fun `error codes decode to their exception`(
        code: String,
        status: Int,
        expected: String,
    ) {
        server.status = status
        server.responseBody = """{"errorCode":"$code","errorMessage":"boom"}"""
        val exception = assertThrows(Exception::class.java) { client.getRepositoryState(SSH_URL) }
        val expectedType = when (expected) {
            "INVALID_CONTENT" -> InvalidContentException::class.java
            "INVALID_REQUEST" -> InvalidRequestException::class.java
            "TARGET_NOT_ALLOWED" -> TargetNotAllowedException::class.java
            "UNAUTHORIZED" -> UnauthorizedException::class.java
            "FORBIDDEN" -> ForbiddenException::class.java
            else -> NotFoundException::class.java
        }
        assertEquals(expectedType, exception.javaClass)
        assertEquals("boom", exception.message)
    }

    @Test
    fun `a 404 with error code OTHER is a plain facade error, not a missing repository`() {
        server.status = 404
        server.responseBody = """{"errorCode":"OTHER","errorMessage":"No static resource"}"""
        val exception = assertThrows(Exception::class.java) { client.getRepositoryState(SSH_URL) }
        assertEquals(VcsFacadeException::class.java, exception.javaClass)
        assertFalse(exception is NotFoundException)
        assertEquals("No static resource", exception.message)
    }

    @Test
    fun `an unknown error code still decodes as a plain feign error`() {
        server.status = 400
        server.responseBody = """{"errorCode":"SOMETHING_NEWER","errorMessage":"boom"}"""
        val exception = assertThrows(FeignException::class.java) { client.getRepositoryState(SSH_URL) }
        assertEquals(400, exception.status())
    }

    companion object {
        private const val SSH_URL = "ssh://git@host/group/repo.git"
    }
}
