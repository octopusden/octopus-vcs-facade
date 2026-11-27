package org.octopusden.octopus.vcsfacade.client

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryConflictException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryEmptyException
import org.octopusden.octopus.vcsfacade.client.common.exception.RepositoryExistsException
import org.octopusden.octopus.vcsfacade.client.impl.ClassicVcsFacadeClient
import org.octopusden.octopus.vcsfacade.client.impl.VcsFacadeClientParametersProvider

class VcsFacadeErrorDecoderTest {
    private val server = RecordingServer()

    private val client = ClassicVcsFacadeClient(
        object : VcsFacadeClientParametersProvider {
            override fun getApiUrl() = server.url

            override fun getTimeRetryInMillis() = 10
        },
    )

    private val stateJson = """{"status":"PRESENT","marker":"m","defaultBranch":"main","hasCommits":true,"rootCommitMarker":"other"}"""

    private val state = RepositoryState(RepositoryStatus.PRESENT, "m", "main", true, "other")

    @AfterEach
    fun tearDown() = server.close()

    private fun failWith(
        status: Int,
        body: String,
    ): Throwable {
        server.status = status
        server.responseBody = body
        return assertThrows(Throwable::class.java) { client.getRepositoryState(SSH_URL) }
    }

    @Test
    fun `a conflict answer decodes to the exception carrying the state`() {
        val exception = failWith(
            409,
            """{"errorCode":"REPOSITORY_CONFLICT","errorMessage":"conflict","repositoryState":$stateJson}""",
        )
        assertInstanceOf(RepositoryConflictException::class.java, exception)
        assertEquals("conflict", exception.message)
        assertEquals(state, (exception as RepositoryConflictException).state)
    }

    @Test
    fun `an exists answer decodes to the exception carrying the state`() {
        val exception = failWith(
            409,
            """{"errorCode":"REPOSITORY_EXISTS","errorMessage":"exists","repositoryState":$stateJson}""",
        )
        assertInstanceOf(RepositoryExistsException::class.java, exception)
        assertEquals(state, (exception as RepositoryExistsException).state)
    }

    @Test
    fun `an answer without a state yields a null state`() {
        val conflict = failWith(409, """{"errorCode":"REPOSITORY_CONFLICT","errorMessage":"conflict"}""")
        assertNull((conflict as RepositoryConflictException).state)
        val exists = failWith(409, """{"errorCode":"REPOSITORY_EXISTS","errorMessage":"exists"}""")
        assertNull((exists as RepositoryExistsException).state)
    }

    @Test
    fun `an empty answer decodes to its exception`() {
        assertInstanceOf(
            RepositoryEmptyException::class.java,
            failWith(409, """{"errorCode":"REPOSITORY_EMPTY","errorMessage":"empty"}"""),
        )
    }

    private companion object {
        const val SSH_URL = "ssh://git@host/group/repo.git"
    }
}
