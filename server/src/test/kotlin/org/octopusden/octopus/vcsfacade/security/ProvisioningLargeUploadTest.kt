package org.octopusden.octopus.vcsfacade.security

import org.apache.http.client.methods.HttpPost
import org.apache.http.entity.ByteArrayEntity
import org.apache.http.entity.ContentType
import org.apache.http.impl.client.HttpClients
import org.apache.http.util.EntityUtils
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.octopusden.octopus.vcsfacade.client.common.exception.ForbiddenException
import org.octopusden.octopus.vcsfacade.client.common.exception.InvalidContentException
import org.octopusden.octopus.vcsfacade.client.common.exception.TargetNotAllowedException
import org.octopusden.octopus.vcsfacade.client.impl.ClassicVcsFacadeClient
import org.octopusden.octopus.vcsfacade.client.impl.VcsFacadeClientParametersProvider
import org.springframework.boot.test.context.SpringBootTest
import java.net.URLEncoder
import java.time.Duration

/**
 * Bodies larger than Tomcat's default `maxSwallowSize` (2 MB), through Apache HttpClient as the real client uses it:
 * the answers (403, 413) are sent without the body being read, and a connection Tomcat drops mid-upload would show
 * as a broken pipe. The limit is 3 MB, so the 5 MB bodies are over it and the server may swallow up to about 6 MB.
 */
@SpringBootTest(
    classes = [ExistingEndpointsTest.WebTestConfig::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "vcs-facade.provisioning.enabled=true",
        "vcs-facade.provisioning.commit-author.name=Provisioner",
        "vcs-facade.provisioning.commit-author.email=provisioner@example.org",
        "vcs-facade.provisioning.max-content-size=3MB",
        "auth-server.url=http://localhost:0",
        "auth-server.realm=test",
        "octopus-security.roles.ROLE_PROVISIONER=CREATE_REPOSITORIES",
    ],
)
class ProvisioningLargeUploadTest : RealTomcatProvisioningTest() {
    private val content = ByteArray(LARGE) { 'a'.code.toByte() }

    private fun post(
        token: String,
        sshUrl: String,
    ): Pair<Int, String> {
        stubAuthAndService()
        val request = HttpPost("http://localhost:$port/rest/api/2/repository?sshUrl=" + URLEncoder.encode(sshUrl, Charsets.UTF_8))
        request.setHeader("Authorization", "Bearer $token")
        request.setHeader("Accept", "application/json")
        request.entity = ByteArrayEntity(multipartBody(content), ContentType.parse("multipart/form-data; boundary=$BOUNDARY"))
        return HttpClients.createDefault().use { client ->
            client.execute(request).use { it.statusLine.statusCode to EntityUtils.toString(it.entity) }
        }
    }

    private fun client(token: String) =
        ClassicVcsFacadeClient(
            object : VcsFacadeClientParametersProvider {
                override fun getApiUrl() = "http://localhost:$port"

                // A dropped connection is retried until this runs out; the tests give it far less than that.
                override fun getTimeRetryInMillis() = 60_000

                override fun getBearerToken() = token
            },
        )

    private fun <T> promptly(block: () -> T): T = assertTimeoutPreemptively(Duration.ofSeconds(15), block)

    @Test
    fun `a large upload without the permission is answered 403 FORBIDDEN`() {
        val (status, body) = promptly { post("stranger", CREDENTIAL_URL) }
        assertEquals(403, status, body)
        assertTrue(body.contains("\"errorCode\":\"FORBIDDEN\""), body)
    }

    @Test
    fun `a large upload to a service without a provisioning credential is answered 403 TARGET_NOT_ALLOWED`() {
        val (status, body) = promptly { post("provisioner", NO_CREDENTIAL_URL) }
        assertEquals(403, status, body)
        assertTrue(body.contains("\"errorCode\":\"TARGET_NOT_ALLOWED\""), body)
    }

    @Test
    fun `a large upload over the limit is answered 413 INVALID_CONTENT`() {
        val (status, body) = promptly { post("provisioner", CREDENTIAL_URL) }
        assertEquals(413, status, body)
        assertTrue(body.contains("\"errorCode\":\"INVALID_CONTENT\""), body)
    }

    @Test
    fun `the client gets the typed exception for each of them, without retrying`() {
        stubAuthAndService()
        promptly {
            assertThrows<ForbiddenException> { client("stranger").createRepository(CREDENTIAL_URL, "m-1", "main", null, content) }
            assertThrows<TargetNotAllowedException> {
                client("provisioner").createRepository(NO_CREDENTIAL_URL, "m-1", "main", null, content)
            }
            assertThrows<InvalidContentException> { client("provisioner").createRepository(CREDENTIAL_URL, "m-1", "main", null, content) }
        }
    }

    private inline fun <reified T : Throwable> assertThrows(noinline block: () -> Unit) =
        org.junit.jupiter.api.Assertions
            .assertThrows(T::class.java, block)

    private companion object {
        const val LARGE = 5 * 1024 * 1024
    }
}
