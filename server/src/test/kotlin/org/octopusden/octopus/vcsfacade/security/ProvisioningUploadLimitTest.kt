package org.octopusden.octopus.vcsfacade.security

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.`when`
import org.octopusden.octopus.vcsfacade.client.common.dto.CreateRepositoryResult
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryState
import org.octopusden.octopus.vcsfacade.client.common.dto.RepositoryStatus
import org.octopusden.octopus.vcsfacade.service.TestZips
import org.springframework.boot.test.context.SpringBootTest
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * The upload limit is 1 KB here.
 */
@SpringBootTest(
    classes = [ExistingEndpointsTest.WebTestConfig::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "vcs-facade.provisioning.enabled=true",
        "vcs-facade.provisioning.commit-author.name=Provisioner",
        "vcs-facade.provisioning.commit-author.email=provisioner@example.org",
        "vcs-facade.provisioning.max-content-size=1KB",
        "auth-server.url=http://localhost:0",
        "auth-server.realm=test",
        "octopus-security.roles.ROLE_PROVISIONER=CREATE_REPOSITORIES",
    ],
)
class ProvisioningUploadLimitTest : RealTomcatProvisioningTest() {
    private fun upload(
        fileSize: Int,
        token: String? = "provisioner",
        content: ByteArray = ByteArray(fileSize) { 'a'.code.toByte() },
        filename: String? = "content.zip",
        sshUrl: String? = CREDENTIAL_URL,
        resetService: Boolean = true,
    ): HttpResponse<String> {
        stubAuthAndService(resetService)
        val body = multipartBody(content, filename)
        val request = HttpRequest
            .newBuilder(
                URI(
                    "http://localhost:$port/rest/api/2/repository" +
                        sshUrl?.let { "?sshUrl=" + URLEncoder.encode(it, Charsets.UTF_8) }.orEmpty(),
                ),
            ).header("Content-Type", "multipart/form-data; boundary=$BOUNDARY")
            .header("Accept", "application/json")
            .apply { token?.let { header("Authorization", "Bearer $it") } }
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    }

    @Test
    fun `an upload over the limit answers 413 INVALID_CONTENT as JSON, not 500`() {
        val response = upload(fileSize = 4 * 1024)
        assertEquals(413, response.statusCode(), response.body())
        val contentType = response.headers().firstValue("Content-Type").orElse("")
        assertTrue(contentType.startsWith("application/json"), contentType)
        assertTrue(response.body().contains("\"errorCode\":\"INVALID_CONTENT\""), response.body())
    }

    private fun assertAnswer(
        response: HttpResponse<String>,
        status: Int,
        errorCode: String? = null,
    ) {
        assertEquals(status, response.statusCode(), response.body())
        assertTrue(
            response
                .headers()
                .firstValue("Content-Type")
                .orElse("")
                .startsWith("application/json"),
            response.headers().toString(),
        )
        errorCode?.let { assertTrue(response.body().contains("\"errorCode\":\"$it\""), response.body()) }
    }

    @Test
    fun `an over-limit upload without the permission answers 403, not 413`() {
        assertAnswer(upload(fileSize = TOO_LARGE, token = "stranger"), 403, "FORBIDDEN")
    }

    @Test
    fun `an over-limit upload to a service without a provisioning credential answers 403 TARGET_NOT_ALLOWED, not 413`() {
        assertAnswer(upload(fileSize = TOO_LARGE, sshUrl = NO_CREDENTIAL_URL), 403, "TARGET_NOT_ALLOWED")
    }

    @Test
    fun `an over-limit upload without an sshUrl answers 403 without the permission and 400 with it`() {
        assertAnswer(upload(fileSize = TOO_LARGE, token = "stranger", sshUrl = null), 403, "FORBIDDEN")
        assertAnswer(upload(fileSize = TOO_LARGE, sshUrl = null), 400, "INVALID_REQUEST")
    }

    @Test
    fun `an upload to an unsupported VCS answers 400 INVALID_REQUEST before its body is read`() {
        `when`(vcsManager.getVcsServiceForSshUrl(anyString())).thenThrow(IllegalStateException("no such service"))
        val response = upload(fileSize = TOO_LARGE, sshUrl = "ssh://git@elsewhere/team-a/repo.git", resetService = false)
        assertAnswer(response, 400, "INVALID_REQUEST")
    }

    @Test
    fun `an upload within the limit reaches the creator`() {
        val state = RepositoryState(RepositoryStatus.PRESENT, "m-1", "main", hasCommits = true)
        `when`(creator.create(anyValue(), anyString(), anyString(), anyValue())).thenReturn(CreateRepositoryResult(true, state))
        val response = upload(fileSize = 0, content = TestZips.zip { file("a.txt", "x") })
        assertEquals(201, response.statusCode(), response.body())
    }

    @Test
    fun `a content part without a filename is a form field and answers 400 INVALID_CONTENT`() {
        val response = upload(fileSize = 0, content = TestZips.zip { file("a.txt", "x") }, filename = null)
        assertEquals(400, response.statusCode(), response.body())
        assertTrue(response.body().contains("\"errorCode\":\"INVALID_CONTENT\""), response.body())
    }

    @Test
    fun `an upload over the limit without a token is still 401`() {
        assertAnswer(upload(fileSize = 4 * 1024, token = null), 401, "UNAUTHORIZED")
    }

    private companion object {
        const val TOO_LARGE = 4 * 1024
    }
}
